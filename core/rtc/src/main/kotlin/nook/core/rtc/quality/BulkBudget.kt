package nook.core.rtc.quality

/**
 * What a film streamed in Stream mode may use, in bits per second (ADR-076, ADR-080; rule 16: audio first).
 *
 * The film is a background ("scavenger") flow in the manner of LEDBAT (RFC 6817): it takes spare capacity and yields
 * as soon as packets start to queue. The library's congestion estimate cannot steer it, because that estimate sees
 * only the call's own media, never data channel bytes (protocol re-review H-A); the round trip does show the queue
 * every flow on the path shares. Each statistics sample, under the [Profile]:
 * - any required measure missing, or the statistics older than [STALE_MILLIS]: the floor (security re-review M2);
 * - this phone's packets being lost (over [LOSS_LIMIT]) or a round trip over the profile's limit: the floor;
 * - a round trip more than the profile's queue target above the lowest of the last [BASE_WINDOW] samples (queuing
 *   delay): halved;
 * - otherwise, on a fresh round-trip measurement, it grows by the profile's ramp, up to [MAX_BPS].
 *
 * The SCTP transport underneath runs its own congestion control too, but it is loss-based and fills a deep queue
 * before it slows; this keeps the film from filling the queue ahead of the voice, the watch messages and the ICE
 * consent checks (ADR-080). Single-threaded (the session's dispatcher); O([BASE_WINDOW]) per sample.
 */
class BulkBudget(private val profile: Profile = Profile.Call) {
    /**
     * How the budget behaves. [Call]: alongside a call's media, which reports loss; the voice is protected first.
     * [Quiet]: a quiet session (ADR-065) has no media and so no loss figure; the round trip is measured by ICE consent
     * checks a few seconds apart, so the budget starts higher, grows only on a fresh measurement and more gently, and
     * aims at LEDBAT's 100 ms of queuing delay; it has no absolute round-trip limit, which would hold a film between
     * distant continents at the floor.
     */
    enum class Profile(
        val startBps: Long,
        val floorBps: Long,
        val rampPercent: Long,
        val queueTargetMs: Int,
        val roundTripLimitMs: Int?,
        val lossRequired: Boolean,
    ) {
        Call(MIN_BPS, MIN_BPS, RAMP_PERCENT, QUEUE_TARGET_MS, RTT_LIMIT_MS, lossRequired = true),
        Quiet(QUIET_START_BPS, QUIET_FLOOR_BPS, QUIET_RAMP_PERCENT, QUIET_QUEUE_TARGET_MS, null, lossRequired = false),
    }

    private var bps = profile.startBps
    private var atMillis: Long? = null
    private val roundTrips = IntArray(BASE_WINDOW) { Int.MAX_VALUE }
    private var next = 0

    /**
     * One sample's statistics at [nowMillis]; nulls are measures the library did not report. [fresh] is false when the
     * round trip is the same measurement as before (no consent check answered since): the budget then only stays
     * current, so a stale figure never ramps it.
     */
    fun onSample(nowMillis: Long, loss: Double?, roundTripMs: Int?, fresh: Boolean = true) {
        atMillis = nowMillis
        val lossMissing = loss == null && profile.lossRequired
        if (lossMissing || roundTripMs == null || roundTripMs < 0) {
            bps = profile.floorBps
            return
        }
        if (!fresh) return
        roundTrips[next] = roundTripMs
        next = (next + 1) % BASE_WINDOW
        val base = roundTrips.min()
        val limit = profile.roundTripLimitMs
        bps = when {
            (loss ?: 0.0) > LOSS_LIMIT || (limit != null && roundTripMs > limit) -> profile.floorBps
            roundTripMs - base > profile.queueTargetMs -> maxOf(profile.floorBps, bps / 2)
            else -> minOf(MAX_BPS, bps * profile.rampPercent / PERCENT)
        }
    }

    /** The budget at [nowMillis]: the floor when the statistics stopped. */
    fun bps(nowMillis: Long): Long {
        val at = atMillis ?: return profile.floorBps
        return if (nowMillis - at > STALE_MILLIS || nowMillis < at) profile.floorBps else bps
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

        /** A quiet session's start: about a 1 Mbit/s film with room to build its cushion. */
        const val QUIET_START_BPS = 1_000_000L

        /** Low enough to stay under a weak mobile uplink, high enough that a light film still plays. */
        const val QUIET_FLOOR_BPS = 512_000L
        const val QUIET_RAMP_PERCENT = 115L

        /** RFC 6817's target queuing delay. */
        const val QUIET_QUEUE_TARGET_MS = 100
        private const val PERCENT = 100L
    }
}
