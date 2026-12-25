package nook.feature.watch.subtitle

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
 * it and any read still running. Main thread; O(1) per call besides the read itself.
 */
internal class OwnSubtitles(private val scope: CoroutineScope, private val io: CoroutineDispatcher) {
    private val state = MutableStateFlow(SubtitleUi())
    val ui: StateFlow<SubtitleUi> = state.asStateFlow()

    /** Bumped by [clear], so a read that finishes after its session ended is dropped. */
    private var generation = 0
    private var job: Job? = null

    /** Reads a file with [read] (blocking, run on [io]); [onShown] runs once its subtitles show. One read at a time. */
    fun load(read: () -> SubtitleResult, onShown: () -> Unit) {
        if (state.value.loading) return
        val mine = generation
        state.update { it.copy(loading = true, problem = null) }
        job = scope.launch {
            val result = withContext(io) { read() }
            if (generation != mine) return@launch
            when (result) {
                // A new file starts with no delay: the last file's offset says nothing about this one.
                is SubtitleResult.Parsed -> {
                    state.value = SubtitleUi(track = result.track, shown = true)
                    onShown()
                }
                is SubtitleResult.Refused -> state.update { it.copy(loading = false, problem = result.problem) }
            }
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
        state.value = SubtitleUi()
    }
}
