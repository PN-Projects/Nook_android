package nook.core.rtc.quality

/**
 * What a film streamed during a call may use, in bits per second (ADR-076, rule 16: audio first).
 *
 * The film is a background ("scavenger") flow in the manner of LEDBAT (RFC 6817): it takes spare capacity and yields
 * as soon as the call's packets start to queue. The library's congestion estimate cannot steer it, because that
 * estimate sees only the call's own media, never data channel bytes (protocol re-review H-A); the round trip does
 * show the queue both flows share. Each second's statistics:
 * - any measure missing, or the statistics older than [STALE_MILLIS]: the floor (security re-review M2);
 * - this phone's packets being lost (over [LOSS_LIMIT]) or a round trip over [RTT_LIMIT_MS] (about twice ITU-T
 *   G.114's 150 ms one-way delay for conversation): the floor;
 * - a round trip more than [QUEUE_TARGET_MS] above the lowest of the last [BASE_WINDOW] samples (queuing delay):
 *   halved;
 * - otherwise it grows by [RAMP_PERCENT] percent, up to [MAX_BPS].
 *
 * The SCTP transport underneath runs its own congestion control too; this only keeps the film from filling the
 * shared queue ahead of the voice. Single-threaded (the session's dispatcher); O([BASE_WINDOW]) per sample.
 */
class BulkBudget {
    private var bps = MIN_BPS
    private var atMillis: Long? = null
    private val roundTrips = IntArray(BASE_WINDOW) { Int.MAX_VALUE }
    private var next = 0

    /** One second's statistics at [nowMillis]; nulls are measures the library did not report. */
    fun onSample(nowMillis: Long, loss: Double?, roundTripMs: Int?) {
        atMillis = nowMillis
        if (loss == null || roundTripMs == null || roundTripMs < 0) {
            bps = MIN_BPS
            return
        }
        roundTrips[next] = roundTripMs
        next = (next + 1) % BASE_WINDOW
        val base = roundTrips.min()
        bps = when {
            loss > LOSS_LIMIT || roundTripMs > RTT_LIMIT_MS -> MIN_BPS
            roundTripMs - base > QUEUE_TARGET_MS -> maxOf(MIN_BPS, bps / 2)
            else -> minOf(MAX_BPS, bps * RAMP_PERCENT / PERCENT)
        }
    }

    /** The budget at [nowMillis]: the floor when the statistics stopped. */
    fun bps(nowMillis: Long): Long {
        val at = atMillis ?: return MIN_BPS
        return if (nowMillis - at > STALE_MILLIS || nowMillis < at) MIN_BPS else bps
    }

    companion object {
        const val MIN_BPS = 256_000L
        const val MAX_BPS = 12_000_000L
        const val STALE_MILLIS = 2_500L
        const val LOSS_LIMIT = 0.05
        const val RTT_LIMIT_MS = 300
        const val QUEUE_TARGET_MS = 50
        const val RAMP_PERCENT = 125L
        const val BASE_WINDOW = 30
        private const val PERCENT = 100L
    }
}
