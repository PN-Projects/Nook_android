package nook.core.location

import kotlin.math.max

/** How fine the shared point is, as far as sampling cares: a coarse point needs far fewer samples. */
enum class SamplingPrecision { Exact, Approximate, City }

/**
 * Which path the next update takes (ADR-117): the session's location channel, the mailbox while the phones have no
 * session, or Find each other (live path only, high rate).
 */
enum class SamplingPath { Live, Mailbox, Find }

/** The battery as the policy needs it; null fields mean the platform did not say. */
data class BatteryState(val percent: Int?, val charging: Boolean)

/** What the policy decides from. All durations in milliseconds. */
data class SamplingInput(
    /** Ground speed from the platform or from the last two fixes; null when unknown. */
    val speedMetersPerSecond: Float?,
    /** How long the person has stayed within [SamplingPolicy.STATIONARY_RADIUS_METERS]; 0 when moving. */
    val stationaryMillis: Long,
    val battery: BatteryState,
    val precision: SamplingPrecision,
    val path: SamplingPath = SamplingPath.Live,
    /** Mailbox updates this share sent in the current UTC day ([SamplingPolicy.MAILBOX_DAILY_FAST]). */
    val mailboxSentToday: Int = 0,
)

/**
 * The next sampling plan: sample and send every [intervalMillis]. [lowBattery] is reported to both partners
 * (LOCATION_SHARING.md section 4, acceptance test 8).
 */
data class SamplingPlan(val intervalMillis: Long, val lowBattery: Boolean)

/**
 * Adaptive sampling for the live path, the mailbox path and Find each other (LOCATION_SHARING.md section 4), a pure
 * function so every rule is unit-tested:
 *
 * 1. **Moving:** 1 s above [FAST_METERS_PER_SECOND] (a vehicle), 2 s above [WALK_METERS_PER_SECOND], else 5 s (slow
 *    or unknown speed): always within the live path's 1 to 5 seconds.
 * 2. **Stationary backs off:** 15 s after [STATIONARY_SHORT_MILLIS] within the radius, 60 s after
 *    [STATIONARY_LONG_MILLIS]; the first movement returns to rule 1.
 * 3. **Coarse precision:** one fixed interval, whatever the motion: every 30 s for Approximate and every 5 minutes for
 *    City. Rules 1 and 2 do not apply, so the announced window and the rate of updates never tell the partner whether
 *    the person is still or moving (security re-review L-D, CLAUDE.md rule 11).
 * 4. **Low battery:** below [LOW_BATTERY_PERCENT] and not charging the interval is four times longer, at least 10 s,
 *    and the plan says so; charging restores the normal rate.
 * 5. **Mailbox path (ADR-117):** while the phones have no session, Exact sends every 30 s in a vehicle and 60 s
 *    otherwise while moving, 3 minutes after [STATIONARY_SHORT_MILLIS] still and 5 minutes after
 *    [STATIONARY_LONG_MILLIS]; Approximate every 3 minutes and City every 5 minutes, fixed whatever the motion (rule
 *    3's reason). After [MAILBOX_DAILY_FAST] mailbox updates in one UTC day, Exact sends every 5 minutes for the rest
 *    of it, so location never uses up the mailbox chain's gap budget that call invitations need (ADR-067: 1,024).
 *    Low battery applies as in rule 4.
 * 6. **Find each other (ADR-117):** every second whatever the motion; low battery makes it every 2 seconds (the mode
 *    lasts at most 15 minutes, and slower would not guide anyone), and the plan says so.
 *
 * O(1) time and space; no state (the caller keeps the stationary timer).
 */
object SamplingPolicy {
    const val FAST_METERS_PER_SECOND = 8f
    const val WALK_METERS_PER_SECOND = 1.5f
    const val STATIONARY_RADIUS_METERS = 25.0
    const val STATIONARY_SHORT_MILLIS = 2 * 60_000L
    const val STATIONARY_LONG_MILLIS = 10 * 60_000L
    const val LOW_BATTERY_PERCENT = 15

    const val FAST_INTERVAL_MILLIS = 1_000L
    const val WALK_INTERVAL_MILLIS = 2_000L
    const val SLOW_INTERVAL_MILLIS = 5_000L
    const val STATIONARY_SHORT_INTERVAL_MILLIS = 15_000L
    const val STATIONARY_LONG_INTERVAL_MILLIS = 60_000L
    const val APPROXIMATE_FLOOR_MILLIS = 30_000L
    const val CITY_FLOOR_MILLIS = 5 * 60_000L
    const val LOW_BATTERY_FACTOR = 4L
    const val LOW_BATTERY_FLOOR_MILLIS = 10_000L

    const val MAILBOX_FAST_MILLIS = 30_000L
    const val MAILBOX_MOVING_MILLIS = 60_000L
    const val MAILBOX_STILL_MILLIS = 3 * 60_000L
    const val MAILBOX_STILL_LONG_MILLIS = 5 * 60_000L
    const val MAILBOX_APPROXIMATE_MILLIS = 3 * 60_000L
    const val MAILBOX_CITY_MILLIS = 5 * 60_000L
    const val MAILBOX_DAILY_FAST = 512
    const val FIND_INTERVAL_MILLIS = 1_000L
    const val FIND_LOW_BATTERY_MILLIS = 2_000L

    /** The longest interval any plan can have: City (or a still mailbox share) under low battery. */
    const val MAX_INTERVAL_MILLIS = CITY_FLOOR_MILLIS * LOW_BATTERY_FACTOR

    fun plan(input: SamplingInput): SamplingPlan = when (input.path) {
        SamplingPath.Live -> slowedIfLow(livePlan(input), input.battery)
        SamplingPath.Mailbox -> slowedIfLow(mailboxPlan(input), input.battery)
        SamplingPath.Find -> isLow(input.battery).let { low ->
            SamplingPlan(if (low) FIND_LOW_BATTERY_MILLIS else FIND_INTERVAL_MILLIS, lowBattery = low)
        }
    }

    private fun mailboxPlan(input: SamplingInput): Long {
        val speed = input.speedMetersPerSecond ?: 0f
        val exact = when {
            input.mailboxSentToday >= MAILBOX_DAILY_FAST -> MAILBOX_STILL_LONG_MILLIS
            input.stationaryMillis >= STATIONARY_LONG_MILLIS -> MAILBOX_STILL_LONG_MILLIS
            input.stationaryMillis >= STATIONARY_SHORT_MILLIS -> MAILBOX_STILL_MILLIS
            speed >= FAST_METERS_PER_SECOND -> MAILBOX_FAST_MILLIS
            else -> MAILBOX_MOVING_MILLIS
        }
        return when (input.precision) {
            SamplingPrecision.Exact -> exact
            SamplingPrecision.Approximate -> MAILBOX_APPROXIMATE_MILLIS
            SamplingPrecision.City -> MAILBOX_CITY_MILLIS
        }
    }

    private fun slowedIfLow(interval: Long, battery: BatteryState): SamplingPlan =
        if (isLow(battery)) {
            SamplingPlan(max(interval * LOW_BATTERY_FACTOR, LOW_BATTERY_FLOOR_MILLIS), lowBattery = true)
        } else {
            SamplingPlan(interval, lowBattery = false)
        }

    private fun livePlan(input: SamplingInput): Long {
        val motion = when {
            input.stationaryMillis >= STATIONARY_LONG_MILLIS -> STATIONARY_LONG_INTERVAL_MILLIS
            input.stationaryMillis >= STATIONARY_SHORT_MILLIS -> STATIONARY_SHORT_INTERVAL_MILLIS
            (input.speedMetersPerSecond ?: 0f) >= FAST_METERS_PER_SECOND -> FAST_INTERVAL_MILLIS
            (input.speedMetersPerSecond ?: 0f) >= WALK_METERS_PER_SECOND -> WALK_INTERVAL_MILLIS
            else -> SLOW_INTERVAL_MILLIS
        }
        return when (input.precision) {
            SamplingPrecision.Exact -> motion
            SamplingPrecision.Approximate -> APPROXIMATE_FLOOR_MILLIS
            SamplingPrecision.City -> CITY_FLOOR_MILLIS
        }
    }

    /** Below 15 percent and not charging; an unknown level never counts as low. */
    fun isLow(battery: BatteryState): Boolean =
        !battery.charging && battery.percent != null && battery.percent < LOW_BATTERY_PERCENT
}

/**
 * Tracks how long the person has stayed put, for [SamplingInput.stationaryMillis]: an anchor point, replaced whenever a
 * fix lands more than [SamplingPolicy.STATIONARY_RADIUS_METERS] (or its own accuracy, whichever is larger) away. O(1)
 * state: one anchor. Owned by one sampling loop; not thread-safe.
 */
class StationaryTracker {
    private var anchor: GeoPoint? = null
    private var since = 0L

    /** The time spent near the anchor as of [fix]. */
    fun update(fix: LocationFix): Long {
        val current = anchor
        val radius = max(SamplingPolicy.STATIONARY_RADIUS_METERS, fix.accuracyMeters.toDouble())
        if (current == null || GeoMath.distanceMeters(current, fix.point) > radius) {
            anchor = fix.point
            since = fix.elapsedMillis
            return 0L
        }
        return (fix.elapsedMillis - since).coerceAtLeast(0L)
    }

    fun reset() {
        anchor = null
        since = 0L
    }
}
