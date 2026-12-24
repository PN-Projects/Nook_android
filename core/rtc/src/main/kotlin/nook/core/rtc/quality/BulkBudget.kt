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
 * - otherwise, on a fresh round-trip measurement, it grows by the profile's ramp, up to [MAX_BPS];
 * - no fresh round trip for [FRESH_LIMIT_MILLIS] (consent answers stuck behind a queue, or lost): halved each sample,
 *   because a missing answer is itself the congestion signal (protocol review 1, security review M2).
 * Once at the floor, [STARVE_RUNS] more signals to back off drop it to the profile's starved rate, for an uplink
 * slower than the floor (protocol review 5). A new path ([newPath]) forgets the base round trip (protocol review 3).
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
        val starvedBps: Long,
        val rampPercent: Long,
        val queueTargetMs: Int,
        val roundTripLimitMs: Int?,
        val lossRequired: Boolean,
    ) {
        Call(MIN_BPS, MIN_BPS, MIN_BPS, RAMP_PERCENT, QUEUE_TARGET_MS, RTT_LIMIT_MS, lossRequired = true),
        Quiet(
            QUIET_START_BPS,
            QUIET_FLOOR_BPS,
            QUIET_STARVED_BPS,
            QUIET_RAMP_PERCENT,
            QUIET_QUEUE_TARGET_MS,
            null,
            lossRequired = false,
        ),
    }

    private var bps = profile.startBps
    private var atMillis: Long? = null
    private var freshAtMillis: Long? = null
    private var floorRuns = 0
    private val roundTrips = IntArray(BASE_WINDOW) { Int.MAX_VALUE }
    private var next = 0

    /**
     * One sample's statistics at [nowMillis]; nulls are measures the library did not report. [fresh] is false when the
     * round trip is the same measurement as before (no consent check answered since): a stale figure never ramps
     * the budget, and none for [FRESH_LIMIT_MILLIS] backs it off.
     */
    fun onSample(nowMillis: Long, loss: Double?, roundTripMs: Int?, fresh: Boolean = true) {
        atMillis = nowMillis
        val lossMissing = loss == null && profile.lossRequired
        if (lossMissing || roundTripMs == null || roundTripMs < 0) {
            // Missing data never means sending more: a starved budget stays starved (re-review N2).
            bps = minOf(bps, profile.floorBps)
            return
        }
        if (!fresh) {
            val since = freshAtMillis ?: nowMillis.also { freshAtMillis = it }
            if (nowMillis - since > FRESH_LIMIT_MILLIS) backOff()
            return
        }
        freshAtMillis = nowMillis
        roundTrips[next] = roundTripMs
        next = (next + 1) % BASE_WINDOW
        val base = roundTrips.min()
        val limit = profile.roundTripLimitMs
        when {
            (loss ?: 0.0) > LOSS_LIMIT || (limit != null && roundTripMs > limit) -> bps = profile.floorBps
            roundTripMs - base > profile.queueTargetMs -> backOff()
            else -> {
                floorRuns = 0
                bps = minOf(MAX_BPS, bps * profile.rampPercent / PERCENT)
            }
        }
    }

    /** The path changed (an ICE restart or a new candidate pair): its base round trip is learned afresh. */
    fun newPath() {
        roundTrips.fill(Int.MAX_VALUE)
        next = 0
    }

    /**
     * The path is back after an outage: the backing off during it measured the outage, not the path, so the budget
     * leaves the starved rate for the floor and grows from there (protocol re-review 4). Not the start rate: a path
     * flapped on purpose must not undo the starved rate each time (security re-review P2).
     */
    fun recovered() {
        newPath()
        bps = maxOf(bps, profile.floorBps)
        floorRuns = 0
        freshAtMillis = null
    }

    /** Halved down to the floor; held there by [STARVE_RUNS] more signals, then the starved rate. */
    private fun backOff() {
        if (bps > profile.floorBps) {
            bps = maxOf(profile.floorBps, bps / 2)
            return
        }
        floorRuns = (floorRuns + 1).coerceAtMost(STARVE_RUNS)
        if (floorRuns >= STARVE_RUNS) bps = profile.starvedBps
    }

    /** The budget at [nowMillis]: the floor when the statistics stopped. */
    fun bps(nowMillis: Long): Long {
        val at = atMillis ?: return profile.floorBps
        return if (nowMillis - at > STALE_MILLIS || nowMillis < at) minOf(bps, profile.floorBps) else bps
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

        /** Below a 512 kbit/s uplink: the film waits so the consent checks and watch messages get through. */
        const val QUIET_STARVED_BPS = 128_000L

        /** About two ICE consent intervals on a stable path (libwebrtc's, not measured on phones). */
        const val FRESH_LIMIT_MILLIS = 6_000L
        const val STARVE_RUNS = 3
        private const val PERCENT = 100L
    }
}
