package nook.core.media.watch

/**
 * The partner's monotonic clock against ours (ARCHITECTURE.md section 6.3, ADR-075), from ping and pong exchanges
 * with four timestamps: [t0] our send, [t1] the partner's receipt, [t2] the partner's send, [t3] our receipt.
 *
 * offset = ((t1 - t0) + (t2 - t3)) / 2, so partner instant = local instant + offset; the error is at most half the
 * round trip's asymmetry, so the sample with the lowest round trip among the last [window] is trusted. Samples older
 * than [maxAgeNanos] are dropped (clocks drift slowly, but they do drift). O(window) per call, O(window) memory.
 */
class ClockSync(private val window: Int = WINDOW, private val maxAgeNanos: Long = MAX_AGE_NANOS) {
    /** One exchange: the offset it measured, its round trip and when (our clock) it completed. */
    data class Sample(val offsetNanos: Long, val roundTripNanos: Long, val atNanos: Long)

    private val samples = ArrayDeque<Sample>(window)

    init {
        require(window > 0 && maxAgeNanos > 0) { "Invariant: a positive window" }
    }

    /**
     * Adds one exchange; null (and nothing kept) when it cannot be right: a negative round trip, or one longer than
     * [MAX_ROUND_TRIP_NANOS] (a stalled channel measures nothing useful), or partner values whose arithmetic would
     * overflow (the partner's [t1] and [t2] are untrusted wire values).
     */
    fun add(t0: Long, t1: Long, t2: Long, t3: Long): Sample? {
        val ordered = t3 >= t0 && t2 >= t1
        if (!ordered) return null
        val sample = try {
            val roundTrip = Math.subtractExact(t3 - t0, Math.subtractExact(t2, t1))
            if (roundTrip !in 0..MAX_ROUND_TRIP_NANOS) return null
            // Halved before adding, so the sum of two in-range halves cannot overflow.
            val offset = Math.subtractExact(t1, t0) / 2 + Math.subtractExact(t2, t3) / 2
            Sample(offset, roundTrip, t3)
        } catch (_: ArithmeticException) {
            return null
        }
        if (samples.size == window) samples.removeFirst()
        samples.addLast(sample)
        return sample
    }

    /** The trusted sample at [nowNanos]: the lowest round trip among those still fresh; null when none is. */
    fun best(nowNanos: Long): Sample? {
        while (samples.isNotEmpty() && nowNanos - samples.first().atNanos > maxAgeNanos) samples.removeFirst()
        return samples.minByOrNull { it.roundTripNanos }
    }

    /** The partner's instant [partnerNanos] on our clock; null while no fresh sample exists. */
    fun toLocal(partnerNanos: Long, nowNanos: Long): Long? =
        best(nowNanos)?.let { saturate(partnerNanos, -it.offsetNanos) }

    /** Our instant [localNanos] on the partner's clock; null while no fresh sample exists. */
    fun toPartner(
        localNanos: Long,
        nowNanos: Long
    ): Long? = best(nowNanos)?.let { saturate(localNanos, it.offsetNanos) }

    /** [a] + [b], pinned to the Long range: an absurd partner instant maps to an absurd (not wrapped) local one. */
    private fun saturate(a: Long, b: Long): Long {
        val sum = a + b
        // Overflow happened exactly when both operands share a sign the sum does not.
        val overflow = (a xor sum) and (b xor sum) < 0
        return if (!overflow) sum else if (a < 0) Long.MIN_VALUE else Long.MAX_VALUE
    }

    fun clear() = samples.clear()

    companion object {
        const val WINDOW = 8
        const val MAX_AGE_NANOS = 120_000_000_000L
        const val MAX_ROUND_TRIP_NANOS = 3_000_000_000L
    }
}
