package nook.core.signaling

import java.util.TreeSet
import kotlin.math.abs

/**
 * Replay protection for one sender (PROTOCOL.md section 2.6): the most recent [capacity] accepted counters. A
 * counter is fresh when it is not among them and, once the window is full, above its minimum, which gives strict
 * monotonicity with a small reorder window for multi-broker arrival. O(log capacity) per check, bounded memory.
 * Thread-safe.
 */
class ReplayWindow(private val capacity: Int = DEFAULT_CAPACITY) {
    init {
        require(capacity > 0) { "Invariant: replay window capacity" }
    }

    private val accepted = TreeSet<Long>()

    /** Accepts and records [counter] if fresh; false for a replay or a counter older than the window. */
    @Synchronized
    fun tryAccept(counter: Long): Boolean {
        if (counter in accepted) return false
        if (accepted.size >= capacity && counter < accepted.first()) return false
        accepted += counter
        if (accepted.size > capacity) accepted.pollFirst()
        return true
    }

    companion object {
        const val DEFAULT_CAPACITY = 128
    }
}

/**
 * Timestamp window with a learned skew (PROTOCOL.md section 2.6): accept |timestamp - now - skew| <= [windowMillis],
 * where skew is a moving average (weight 1/4) of accepted messages' offsets, clamped to ±[maxSkewMillis]. Learning
 * only from accepted messages means a replayed old frame can never drag the window. O(1). Thread-safe.
 */
class ClockSkew(
    private val windowMillis: Long = DEFAULT_WINDOW_MILLIS,
    private val maxSkewMillis: Long = DEFAULT_MAX_SKEW_MILLIS,
) {
    init {
        require(windowMillis > 0 && maxSkewMillis >= 0) { "Invariant: freshness window bounds" }
    }

    @Volatile
    var skewMillis: Long = 0
        private set

    fun isFresh(timestampMillis: Long, nowMillis: Long): Boolean =
        abs(timestampMillis - nowMillis - skewMillis) <= windowMillis

    /**
     * Stateless pre-check: could [timestampMillis] be fresh for any learnable skew? Lets a receiver drop frames that
     * can never be accepted before doing keyed work for them (PROTOCOL.md section 2.6). Implied by [isFresh]. O(1).
     */
    fun isPlausible(timestampMillis: Long, nowMillis: Long): Boolean =
        abs(timestampMillis - nowMillis) <= windowMillis + maxSkewMillis

    @Synchronized
    fun observe(timestampMillis: Long, nowMillis: Long) {
        val offset = (timestampMillis - nowMillis).coerceIn(-maxSkewMillis, maxSkewMillis)
        skewMillis = (skewMillis * (SMOOTHING - 1) + offset) / SMOOTHING
    }

    companion object {
        const val DEFAULT_WINDOW_MILLIS = 120_000L
        const val DEFAULT_MAX_SKEW_MILLIS = 60_000L
        private const val SMOOTHING = 4
    }
}
