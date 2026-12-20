package nook.core.common.ratelimit

/**
 * Token-bucket rate limiter, O(1) per call, driven by an injected monotonic time so it is deterministic in tests.
 * Used for overlay events (PROTOCOL.md section 9: 8 per second sustained, burst 20), mailbox frames and poison input
 * accounting. Not thread-safe; owned by one consumer.
 */
class TokenBucket(
    private val ratePerSecond: Double,
    private val burst: Int,
    startNanos: Long,
) {
    init {
        require(ratePerSecond > 0 && burst > 0) { "Invariant: rate and burst must be positive" }
    }

    private var tokens = burst.toDouble()
    private var lastNanos = startNanos

    /** Takes one token if available at [nowNanos]. Time that moves backwards is treated as no elapsed time. */
    fun tryAcquire(nowNanos: Long): Boolean {
        val elapsed = (nowNanos - lastNanos).coerceAtLeast(0)
        lastNanos = maxOf(lastNanos, nowNanos)
        tokens = minOf(burst.toDouble(), tokens + elapsed * ratePerSecond / NANOS_PER_SECOND)
        if (tokens < 1.0) return false
        tokens -= 1.0
        return true
    }

    private companion object {
        const val NANOS_PER_SECOND = 1_000_000_000.0
    }
}

/**
 * Counts malformed inputs in a sliding window (ENGINEERING_STANDARDS.md section 2 rule 9): after [threshold] strikes
 * within [windowNanos] the session must be closed with a protocol error. O(1) per strike.
 */
class PoisonCounter(private val threshold: Int, private val windowNanos: Long) {
    init {
        require(threshold > 0 && windowNanos > 0) { "Invariant: threshold and window must be positive" }
    }

    private var windowStart = Long.MIN_VALUE
    private var strikes = 0

    /** Records one malformed input; returns true when the threshold is reached. */
    fun strike(nowNanos: Long): Boolean {
        if (windowStart == Long.MIN_VALUE || nowNanos - windowStart > windowNanos) {
            windowStart = nowNanos
            strikes = 0
        }
        strikes++
        return strikes >= threshold
    }
}
