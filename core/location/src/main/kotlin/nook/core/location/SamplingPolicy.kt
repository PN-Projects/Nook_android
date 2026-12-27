package nook.core.location

import kotlin.math.max

/** How fine the shared point is, as far as sampling cares: a coarse point needs far fewer samples. */
enum class SamplingPrecision { Exact, Approximate, City }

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
)

/**
 * The next sampling plan: sample and send every [intervalMillis]. [lowBattery] is reported to both partners
 * (LOCATION_SHARING.md section 4, acceptance test 8).
 */
data class SamplingPlan(val intervalMillis: Long, val lowBattery: Boolean)

/**
 * Adaptive sampling for the live path (LOCATION_SHARING.md section 4), a pure function so every rule is unit-tested:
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

    /** The longest interval any plan can have: City under low battery. */
    const val MAX_INTERVAL_MILLIS = CITY_FLOOR_MILLIS * LOW_BATTERY_FACTOR

    fun plan(input: SamplingInput): SamplingPlan {
        val motion = when {
            input.stationaryMillis >= STATIONARY_LONG_MILLIS -> STATIONARY_LONG_INTERVAL_MILLIS
            input.stationaryMillis >= STATIONARY_SHORT_MILLIS -> STATIONARY_SHORT_INTERVAL_MILLIS
            (input.speedMetersPerSecond ?: 0f) >= FAST_METERS_PER_SECOND -> FAST_INTERVAL_MILLIS
            (input.speedMetersPerSecond ?: 0f) >= WALK_METERS_PER_SECOND -> WALK_INTERVAL_MILLIS
            else -> SLOW_INTERVAL_MILLIS
        }
        val interval = when (input.precision) {
            SamplingPrecision.Exact -> motion
            SamplingPrecision.Approximate -> APPROXIMATE_FLOOR_MILLIS
            SamplingPrecision.City -> CITY_FLOOR_MILLIS
        }
        val low = isLow(input.battery)
        return if (low) {
            SamplingPlan(max(interval * LOW_BATTERY_FACTOR, LOW_BATTERY_FLOOR_MILLIS), lowBattery = true)
        } else {
            SamplingPlan(interval, lowBattery = false)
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
