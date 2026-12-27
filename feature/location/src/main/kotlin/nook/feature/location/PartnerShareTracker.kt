package nook.feature.location

import nook.core.common.ratelimit.TokenBucket
import nook.core.location.GeoPoint
import nook.core.protocol.location.LocationId
import nook.core.protocol.location.LocationMessage
import nook.core.protocol.location.ShareMode
import nook.core.protocol.location.SharePrecision

/**
 * The partner's share as this phone holds it: in memory only, never written to disk (LOCATION_SHARING.md principle
 * 5). Times are this phone's boot clock: [endsAtMillis] is the arrival of the latest update plus the time it said
 * was left, so the two phones' wall clocks never matter. [trail] holds at most [PartnerShareTracker.TRAIL_CAPACITY]
 * points, oldest first. Redacted string form.
 */
@Suppress("LongParameterList") // One plain value: every field is one of the update's, as received.
class PartnerShare(
    val id: LocationId,
    val mode: ShareMode,
    val precision: SharePrecision,
    val sequence: Long,
    val point: GeoPoint,
    val accuracyMeters: Int,
    val fixAtMillis: Long,
    val receivedAtMillis: Long,
    val endsAtMillis: Long,
    val windowMillis: Long,
    val lowBattery: Boolean,
    val trail: List<GeoPoint>,
    /** The newest update came through the mailbox (ADR-117): the screen says "Last seen", from its send time. */
    val viaMailbox: Boolean = false,
) {
    override fun toString(): String = "PartnerShare($mode, $precision, seq=$sequence, redacted)"
}

/** Why an update was not taken (acceptance test 5). */
enum class Refusal { NotActive, OldSequence, RateLimited }

/** What the tracker did with an update. */
sealed interface Verdict {
    /** Taken; [started] when it began a share this phone had not seen (a new share replaces the previous one). */
    data class Accepted(val started: Boolean) : Verdict

    data class Refused(val reason: Refusal) : Verdict
}

/**
 * The receiver's rules (LOCATION_SHARING.md section 3, PROTOCOL.md section 15.1), pure apart from the clock values it
 * is given, so acceptance test 5 is a unit test:
 *
 * - **Latest wins.** An update whose sequence is not above the share's last one is dropped (a replay or an older
 *   update overtaken by a newer one).
 * - **Ended means ended.** The ids of the last [ENDED_CAPACITY] shares that stopped or expired here are kept; any later
 *   update for one of them is refused, so a share is never revived, whether by replay or by the partner's phone.
 * - **One share at a time.** A new share id from the partner replaces the current share, whose id joins the ended
 *   ones: the partner started a new share by their own action.
 * - **Expiry here.** [expire] ends the share at this phone's own deadline, whatever the partner's phone does.
 * - **Rate.** At most [RATE_PER_SECOND] updates a second, burst [BURST], above the sender's fastest plan.
 *
 * O(1) per update apart from the ended-id check, O(e) with e at most [ENDED_CAPACITY]; memory O(trail + e). Not
 * thread-safe: owned by the engine, which calls it under its lock.
 */
class PartnerShareTracker(startNanos: Long) {
    private val ended = ArrayDeque<LocationId>()
    private val bucket = TokenBucket(RATE_PER_SECOND, BURST, startNanos)
    private var share: PartnerShare? = null

    val current: PartnerShare? get() = share

    /**
     * [viaMailbox]: the update came through the mailbox (ADR-117), sent [delayMillis] ago; its times (fix, arrival,
     * end) are then measured from its send time, so a retained update minutes old shows as minutes old and ends no
     * later than the sharer said. The live path passes neither.
     */
    fun onUpdate(
        update: LocationMessage.Update,
        nowMillis: Long,
        nowNanos: Long,
        delayMillis: Long = 0L,
        viaMailbox: Boolean = false,
    ): Verdict {
        val existing = share
        val refusal = when {
            update.share in ended -> Refusal.NotActive
            existing != null && existing.id == update.share && update.sequence <= existing.sequence ->
                Refusal.OldSequence
            !bucket.tryAcquire(nowNanos) -> Refusal.RateLimited
            else -> null
        }
        if (refusal != null) return Verdict.Refused(refusal)
        val same = existing?.id == update.share
        if (existing != null && !same) markEnded(existing.id)
        val point = GeoPoint(update.latitudeE7, update.longitudeE7)
        val trail = existing?.takeIf { same }?.let { (it.trail + point).takeLast(TRAIL_CAPACITY) } ?: listOf(point)
        val sentAt = nowMillis - delayMillis.coerceAtLeast(0L)
        share = PartnerShare(
            id = update.share,
            mode = update.mode,
            precision = update.precision,
            sequence = update.sequence,
            point = point,
            accuracyMeters = update.accuracyMeters,
            fixAtMillis = sentAt - update.ageMillis,
            receivedAtMillis = sentAt,
            endsAtMillis = sentAt + update.remainingMillis,
            windowMillis = update.windowSeconds * MILLIS_PER_SECOND,
            lowBattery = update.lowBattery,
            trail = trail,
            viaMailbox = viaMailbox,
        )
        return Verdict.Accepted(started = !same)
    }

    /** The partner (or this phone) ended [id]: wiped if current, remembered either way. True if it was current. */
    fun stop(id: LocationId): Boolean {
        val wasCurrent = share?.id == id
        if (wasCurrent) share = null
        markEnded(id)
        return wasCurrent
    }

    /** Ends the current share if its deadline passed at [nowMillis]; true if it did. */
    fun expire(nowMillis: Long): Boolean {
        val current = share ?: return false
        if (nowMillis < current.endsAtMillis) return false
        return stop(current.id)
    }

    /**
     * Whether the partner's phone went quiet: no update for one full window plus [GRACE_MILLIS] for delivery. Never
     * for a one-time snapshot, which sends no more.
     */
    fun silent(nowMillis: Long): Boolean {
        val current = share ?: return false
        val quiet = nowMillis - current.receivedAtMillis
        return current.mode != ShareMode.Once && quiet > current.windowMillis + GRACE_MILLIS
    }

    /** Forgets the current share and every remembered id (the pairing ended). */
    fun wipe() {
        share = null
        ended.clear()
    }

    private fun markEnded(id: LocationId) {
        if (id in ended) return
        if (ended.size == ENDED_CAPACITY) ended.removeFirst()
        ended.addLast(id)
    }

    companion object {
        const val TRAIL_CAPACITY = 64
        const val ENDED_CAPACITY = 32
        const val RATE_PER_SECOND = 2.0
        const val BURST = 6
        const val GRACE_MILLIS = 10_000L
        private const val MILLIS_PER_SECOND = 1_000L
    }
}
