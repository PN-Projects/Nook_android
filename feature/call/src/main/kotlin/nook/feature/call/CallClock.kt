package nook.feature.call

/**
 * The call duration clock (ADR-111). The pill shows whole seconds since the call connected; waking exactly when the
 * next whole second begins makes the shown time turn over on time and costs one recomposition per second, where a
 * fixed one-second timer started at an arbitrary phase shows each second up to a second late. All O(1).
 */
internal object CallClock {
    private const val MILLIS_PER_SECOND = 1_000L

    /** Whole seconds in [elapsedMillis]; never negative (a clock that stepped back shows 0:00). */
    fun elapsedSeconds(elapsedMillis: Long): Long = (elapsedMillis / MILLIS_PER_SECOND).coerceAtLeast(0)

    /** Milliseconds until the next whole second of [elapsedMillis], in 1..1000. Before the start it waits to 0. */
    fun untilNextSecond(elapsedMillis: Long): Long = if (elapsedMillis < 0) {
        (-elapsedMillis).coerceAtMost(MILLIS_PER_SECOND).coerceAtLeast(1)
    } else {
        MILLIS_PER_SECOND - elapsedMillis % MILLIS_PER_SECOND
    }
}
