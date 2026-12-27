package nook.app.perf

/**
 * Counts frames for the debug-only jank log (ADR-111): how many, how many were janky, and the slowest, summarised
 * once every [window] frames. Only numbers: no screen, state or content is ever recorded. O(1) time and memory per
 * frame. Confined to one thread (JankStats reports frames on a single thread).
 */
internal class FrameTally(private val window: Int = DEFAULT_WINDOW) {
    init {
        require(window > 0) { "Invariant: window must be positive" }
    }

    /** One window's numbers. */
    data class Summary(val frames: Int, val janky: Int, val worstMillis: Long)

    private var frames = 0
    private var janky = 0
    private var worstNanos = 0L

    /** Records one frame; returns the summary when this frame completes a window, and starts the next. O(1). */
    fun record(durationNanos: Long, jank: Boolean): Summary? {
        frames++
        if (jank) janky++
        if (durationNanos > worstNanos) worstNanos = durationNanos
        if (frames < window) return null
        val summary = Summary(frames, janky, worstNanos / NANOS_PER_MILLI)
        frames = 0
        janky = 0
        worstNanos = 0
        return summary
    }

    private companion object {
        /** About ten seconds of continuous drawing at 60 Hz. */
        const val DEFAULT_WINDOW = 600
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
