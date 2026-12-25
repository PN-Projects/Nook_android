package nook.feature.watch.resume

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.media.watch.WatchPhase

/** Where this phone's player is in a film, for remembering it. */
internal class FilmPosition(val film: FilmIdentity, val positionMillis: Long, val durationMillis: Long)

/**
 * The coordinator's side of "resume where you left off" (ADR-105), on the main thread. A film's position is
 * remembered only once it has played in this session (a session that never started, or failed while preparing,
 * leaves the remembered position alone), then every [REMEMBER_EVERY_NANOS] while it plays and once more as the
 * session closes. Writes go through [WatchResume] off the main thread, each bounded by [WRITE_TIMEOUT_MILLIS]; at
 * most one is in flight, and a newer position simply replaces one still waiting. Each write carries the
 * [WatchResume.generation] seen when the film started, so after "Forget watch positions" nothing from a session that
 * started before it is written again. O(1) per call.
 */
internal class ResumeKeeper(
    private val resume: WatchResume,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher,
) {
    private var started = false
    private var rememberedAt = 0L

    /** [WatchResume.generation] when this session's film started playing. */
    private var since = 0L

    /** The latest position waiting to be written (with its [since]), and whether a writer runs. Main thread only. */
    private var waiting: Pair<FilmPosition, Long>? = null
    private var writing = false

    /** The position to offer for [film], or null (none, too early or late in the film, storage locked, too slow). */
    suspend fun offerFor(film: FilmIdentity): Long? = withTimeoutOrNull(OFFER_TIMEOUT_MILLIS) { resume.offerFor(film) }

    /** After every batch of session effects and every tick: notes the start and remembers on schedule. */
    fun observe(phase: WatchPhase, nowNanos: Long, position: () -> FilmPosition?) {
        if (phase != WatchPhase.Playing) return
        if (!started) {
            // The first remembered position comes a while into playback: a start that fails at once, or "Start over"
            // left within seconds, keeps what was remembered before.
            started = true
            rememberedAt = nowNanos
            since = resume.generation
            return
        }
        if (nowNanos - rememberedAt < REMEMBER_EVERY_NANOS) return
        rememberedAt = nowNanos
        position()?.let(::write)
    }

    /** The session closes: remember where it stopped if the film played, then forget this session. */
    fun closing(position: FilmPosition?) {
        if (started && position != null) write(position)
        started = false
        rememberedAt = 0
    }

    private fun write(position: FilmPosition) {
        waiting = position to since
        if (writing) return
        writing = true
        scope.launch {
            try {
                while (true) {
                    val (next, generation) = waiting ?: break
                    waiting = null
                    withContext(io) {
                        withTimeoutOrNull(WRITE_TIMEOUT_MILLIS) {
                            resume.remember(next.film, next.positionMillis, next.durationMillis, generation)
                        }
                    }
                }
            } finally {
                writing = false
            }
        }
    }

    companion object {
        const val REMEMBER_EVERY_NANOS = 30_000_000_000L
        const val OFFER_TIMEOUT_MILLIS = 2_000L
        const val WRITE_TIMEOUT_MILLIS = 5_000L
    }
}
