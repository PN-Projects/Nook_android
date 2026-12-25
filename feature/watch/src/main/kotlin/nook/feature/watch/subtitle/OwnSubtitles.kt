package nook.feature.watch.subtitle

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What the player shows of the person's own subtitle file (ADR-105). */
data class SubtitleUi(
    /** The loaded file's cues; null until one is loaded. */
    val track: SubtitleTrack? = null,
    /** The own file's subtitles show (the film's embedded ones are then off). */
    val shown: Boolean = false,
    /** -5 000 to +5 000 ms in 100 ms steps; positive shows subtitles later. */
    val delayMillis: Long = 0,
    val loading: Boolean = false,
    /** The last file could not be used, and why; cleared by the next attempt. */
    val problem: SubtitleProblem? = null,
) {
    override fun toString(): String = "SubtitleUi(loaded=${track != null}, shown=$shown, delay=$delayMillis)"
}

/**
 * The person's own subtitle file for one watch session (ADR-105): read on [io] through the reader the coordinator
 * gives, kept in memory only, never sent to the partner and never written anywhere. [clear] at the session's end drops
 * it and any read still running. A read is bounded by [READ_TIMEOUT_MILLIS] and always ends the loading state, with
 * the file's track or a typed problem: a provider that stalls or throws never leaves "Add a subtitle file" disabled.
 * Main thread; O(1) per call besides the read itself.
 */
internal class OwnSubtitles(private val scope: CoroutineScope, private val io: CoroutineDispatcher) {
    private val state = MutableStateFlow(SubtitleUi())
    val ui: StateFlow<SubtitleUi> = state.asStateFlow()

    /** Bumped by [clear], so a read that finishes after its session ended is dropped. */
    private var generation = 0
    private var job: Job? = null
    private var reading: Deferred<SubtitleResult>? = null

    /** Reads a file with [read] (blocking, run on [io]); [onShown] runs once its subtitles show. One read at a time. */
    fun load(read: () -> SubtitleResult, onShown: () -> Unit) {
        if (state.value.loading) return
        val mine = generation
        state.update { it.copy(loading = true, problem = null) }
        // Not a child of the waiter below: a blocking read cannot be interrupted, so the bound releases the waiter (and
        // the screen) while a stalled provider keeps only its IO thread until it answers or Nook stops.
        val pending = scope.async(io) { readTotal(read) }
        reading = pending
        job = scope.launch {
            var result: SubtitleResult = SubtitleResult.Refused(SubtitleProblem.Unreadable)
            try {
                withTimeoutOrNull(READ_TIMEOUT_MILLIS) { pending.await() }?.let { result = it }
            } finally {
                pending.cancel()
                if (generation == mine) settle(result, onShown)
            }
        }
    }

    /** [read]'s answer, or Unreadable when it throws: the read never fails its scope. Cancellation passes through. */
    @Suppress("TooGenericExceptionCaught", "SwallowedException")
    private fun readTotal(read: () -> SubtitleResult): SubtitleResult = try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: RuntimeException) {
        SubtitleResult.Refused(SubtitleProblem.Unreadable)
    }

    private fun settle(result: SubtitleResult, onShown: () -> Unit) {
        when (result) {
            // A new file starts with no delay: the last file's offset says nothing about this one.
            is SubtitleResult.Parsed -> {
                state.value = SubtitleUi(track = result.track, shown = true)
                onShown()
            }
            is SubtitleResult.Refused -> state.update { it.copy(loading = false, problem = result.problem) }
        }
    }

    /** Shows the own file's subtitles ([on]) or hides them; nothing to show without a loaded file. */
    fun show(on: Boolean) = state.update { it.copy(shown = on && it.track != null) }

    /** One 100 ms step later ([later]) or earlier, within -5 s to +5 s. */
    fun shift(later: Boolean) = state.update { it.copy(delayMillis = SubtitleDelay.step(it.delayMillis, later)) }

    fun clearProblem() = state.update { it.copy(problem = null) }

    /** The session ended: the file's cues leave memory, and a read still running is cancelled and ignored. */
    fun clear() {
        generation++
        job?.cancel()
        job = null
        reading?.cancel()
        reading = null
        state.value = SubtitleUi()
    }

    companion object {
        /** A local file is read in well under this; a provider still silent by then is treated as unreadable. */
        const val READ_TIMEOUT_MILLIS = 10_000L
    }
}
