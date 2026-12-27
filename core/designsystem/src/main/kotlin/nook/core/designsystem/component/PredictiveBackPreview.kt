package nook.core.designsystem.component

/**
 * How a page looks while a predictive back gesture is held (ADR-122), as a pure function of the gesture's progress
 * so it is tested on the JVM (the app draws it, `NookPredictiveBackPage`): the page shrinks to at most [MIN_SCALE],
 * moves away from the edge the swipe started at by at most [MAX_SHIFT] of its width, and rounds its corners. O(1).
 */
object PredictiveBackPreview {
    const val MIN_SCALE = 0.9f
    const val MAX_SHIFT = 0.06f

    private fun clamp(progress: Float): Float = if (progress.isNaN()) 0f else progress.coerceIn(0f, 1f)

    /** The page's scale at [progress] (0 at rest, 1 at the commit point). */
    fun scale(progress: Float): Float = 1f - (1f - MIN_SCALE) * clamp(progress)

    /** The page's horizontal shift as a fraction of its width: positive (rightwards) for a swipe from the left edge. */
    fun shift(progress: Float, fromLeft: Boolean): Float = (if (fromLeft) 1f else -1f) * MAX_SHIFT * clamp(progress)

    /** How much of the full corner radius the page has, 0 to 1. */
    fun corner(progress: Float): Float = clamp(progress)
}
