package nook.feature.chat.voice

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.result.Outcome
import nook.core.media.VaultRef
import nook.core.media.voice.VoiceTrack
import nook.core.media.voice.VoiceTrackEvents
import nook.core.media.voice.VoiceTrackOpener

/** Playback speeds a voice note cycles through with one chip: 1x, 1.5x, 2x, then 1x again. */
enum class VoiceSpeed(val factor: Float) {
    Normal(1f),
    Faster(1.5f),
    Double(2f),
    ;

    fun next(): VoiceSpeed = entries[(ordinal + 1) % entries.size]
}

/** "0:07", "12:34" or "1:02:03" for a length in milliseconds; negative counts as zero. O(1). */
fun voiceTime(millis: Long): String {
    val seconds = millis.coerceAtLeast(0) / MILLIS_PER_SECOND
    val hours = seconds / SECONDS_PER_HOUR
    val minutes = seconds % SECONDS_PER_HOUR / SECONDS_PER_MINUTE
    val rest = seconds % SECONDS_PER_MINUTE
    return if (hours > 0) "%d:%02d:%02d".format(hours, minutes, rest) else "%d:%02d".format(minutes, rest)
}

private const val MILLIS_PER_SECOND = 1000L
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3600L

/** Where the one voice note player is. */
enum class VoicePhase { Idle, Loading, Playing, Paused, Failed }

/** What the bubbles show: which note ([id]) is loaded and how far it is. Everything else draws as not playing. */
data class VoicePlaybackState(
    val id: String? = null,
    val phase: VoicePhase = VoicePhase.Idle,
    val positionMillis: Long = 0,
    val durationMillis: Long = 0,
    val speed: VoiceSpeed = VoiceSpeed.Normal,
) {
    /** 0..1 progress of [id]; 0 for any other note. */
    fun progressOf(noteId: String): Float =
        if (noteId != id || durationMillis <= 0) 0f else (positionMillis.toFloat() / durationMillis).coerceIn(0f, 1f)

    fun isPlaying(noteId: String): Boolean = id == noteId && phase == VoicePhase.Playing
}

/**
 * The single voice note player of the conversation (ADR-091): at most one note is loaded at a time, so starting
 * another releases the first. A state machine over a [VoiceTrackOpener]:
 *
 * - Idle → [toggle] → Loading → Playing (or Failed);
 * - Playing ⇄ Paused by [toggle], and Playing → Paused by [pause] (the screen left, the lock, a call);
 * - the end of the note → Idle at the start; a failure → Failed (a tap tries again);
 * - [release] (the screen gone, content hidden) → Idle with no track held;
 * - [releaseIf] (the note was deleted, disappeared or shredded) → the same, only when that note is the one loaded.
 *
 * All calls come from [scope]'s single thread (main); track events are re-posted onto it. Positions are polled
 * every [tickMillis] while playing only. Opening a track is bounded by [openTimeoutMillis]. Every operation is O(1).
 */
class VoicePlaybackCoordinator(
    private val opener: VoiceTrackOpener,
    private val scope: CoroutineScope,
    private val tickMillis: Long = TICK_MILLIS,
    private val openTimeoutMillis: Long = OPEN_TIMEOUT_MILLIS,
) {
    private val stateFlow = MutableStateFlow(VoicePlaybackState())
    private var track: VoiceTrack? = null
    private var ticker: Job? = null

    /** Bumped whenever the loaded note changes, so a late event or open from an older one is ignored. */
    private var generation = 0

    val state: StateFlow<VoicePlaybackState> = stateFlow.asStateFlow()

    /**
     * Play or pause note [id]. Another note playing is released first. [startFraction] (0..1) starts a note that is
     * not loaded at that point, as a seek on its waveform does.
     */
    fun toggle(id: String, ref: VaultRef, startFraction: Float = 0f) {
        val current = stateFlow.value
        if (current.id != id) {
            load(id, ref, startFraction)
            return
        }
        when (current.phase) {
            VoicePhase.Playing -> pause()
            VoicePhase.Paused -> resume()
            VoicePhase.Loading -> release()
            VoicePhase.Idle, VoicePhase.Failed -> load(id, ref, startFraction)
        }
    }

    /** Moves note [id] to [fraction] of its length; a note not loaded starts playing there. */
    fun seek(id: String, ref: VaultRef, fraction: Float) {
        val current = stateFlow.value
        val loaded = track
        val clamped = fraction.coerceIn(0f, 1f)
        if (current.id != id || loaded == null) {
            if (current.id != id || current.phase != VoicePhase.Loading) load(id, ref, clamped)
            return
        }
        val target = (current.durationMillis * clamped).toLong()
        loaded.seekTo(target)
        stateFlow.value = current.copy(positionMillis = target)
    }

    /** 1x → 1.5x → 2x → 1x; kept for the next notes too. */
    fun cycleSpeed() {
        val next = stateFlow.value.speed.next()
        track?.setSpeed(next.factor)
        stateFlow.value = stateFlow.value.copy(speed = next)
    }

    /** Pauses whatever plays (the screen left, a call started); a loading note is dropped. */
    fun pause() {
        val current = stateFlow.value
        when (current.phase) {
            VoicePhase.Playing -> {
                track?.pause()
                stopTicker()
                stateFlow.value = current.copy(phase = VoicePhase.Paused, positionMillis = position(current))
            }
            VoicePhase.Loading -> release()
            else -> Unit
        }
    }

    /**
     * Frees the track only when note [id] is the one loaded (playing, paused, loading or failed): the note left the
     * conversation, so its decrypting channel and file key must not outlive its row. True when something was
     * released. O(1).
     */
    fun releaseIf(id: String): Boolean {
        if (stateFlow.value.id != id) return false
        release()
        return true
    }

    /** Frees the track and forgets the note (content hidden, the screen gone). The speed stays. */
    fun release() {
        generation++
        stopTicker()
        track?.release()
        track = null
        stateFlow.value = VoicePlaybackState(speed = stateFlow.value.speed)
    }

    private fun resume() {
        val loaded = track ?: return
        val current = stateFlow.value
        if (loaded.play(current.speed.factor)) {
            stateFlow.value = current.copy(phase = VoicePhase.Playing)
            startTicker()
        } else {
            fail()
        }
    }

    private fun load(id: String, ref: VaultRef, startFraction: Float) {
        release()
        val mine = generation
        stateFlow.value = VoicePlaybackState(id = id, phase = VoicePhase.Loading, speed = stateFlow.value.speed)
        // An open is not cancelled when another note is chosen: it ends (within the timeout) and what it opened
        // is released here, so a player never leaks whichever way the race goes.
        scope.launch {
            val opened = withTimeoutOrNull(openTimeoutMillis) { opener.open(ref, events(mine)) }
            if (mine != generation) {
                (opened as? Outcome.Success)?.value?.release()
                return@launch
            }
            when (opened) {
                is Outcome.Success -> started(opened.value, startFraction)
                else -> fail()
            }
        }
    }

    private fun started(loaded: VoiceTrack, startFraction: Float) {
        track = loaded
        val duration = loaded.durationMillis
        val start = (duration * startFraction.coerceIn(0f, 1f)).toLong()
        if (start > 0) loaded.seekTo(start)
        stateFlow.value = stateFlow.value.copy(
            phase = VoicePhase.Paused,
            positionMillis = start,
            durationMillis = duration,
        )
        resume()
    }

    private fun events(mine: Int) = object : VoiceTrackEvents {
        override fun onEnded() = onLoop(mine) { ended() }

        override fun onInterrupted() = onLoop(mine) { pause() }

        override fun onFailed() = onLoop(mine) { fail() }
    }

    private fun onLoop(mine: Int, block: () -> Unit) {
        scope.launch { if (mine == generation) block() }
    }

    /** The note played to its end: back to the start, the player freed (Idle). */
    private fun ended() = release()

    private fun fail() {
        val id = stateFlow.value.id
        val speed = stateFlow.value.speed
        release()
        stateFlow.value = VoicePlaybackState(id = id, phase = VoicePhase.Failed, speed = speed)
    }

    private fun position(current: VoicePlaybackState): Long =
        track?.positionMillis?.coerceIn(0, current.durationMillis.coerceAtLeast(0)) ?: current.positionMillis

    private fun startTicker() {
        stopTicker()
        ticker = scope.launch {
            while (isActive) {
                delay(tickMillis)
                val current = stateFlow.value
                if (current.phase != VoicePhase.Playing) break
                stateFlow.value = current.copy(positionMillis = position(current))
            }
        }
    }

    private fun stopTicker() {
        ticker?.cancel()
        ticker = null
    }

    companion object {
        const val TICK_MILLIS = 100L
        const val OPEN_TIMEOUT_MILLIS = 10_000L
    }
}
