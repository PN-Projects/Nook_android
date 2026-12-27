package nook.feature.location

import nook.core.location.GeoMath
import nook.core.location.GeoPoint
import kotlin.math.roundToInt

/** How fresh the partner's newest update is, for "Updated 12 seconds ago". */
sealed interface Freshness {
    data object JustNow : Freshness

    data class Seconds(val count: Int) : Freshness

    data class Minutes(val count: Int) : Freshness

    data class Hours(val count: Int) : Freshness
}

/** Where the partner is from this phone: distance and straight-line bearing (never shown as coordinates). */
data class RadarFix(val distanceMeters: Double, val bearingDegrees: Double)

/** Pure display helpers for the Location screen. O(1) each. */
object LocationDisplay {
    fun freshness(ageMillis: Long): Freshness {
        val seconds = (ageMillis.coerceAtLeast(0L) / MILLIS_PER_SECOND).toInt()
        return when {
            seconds < JUST_NOW_SECONDS -> Freshness.JustNow
            seconds < SECONDS_PER_MINUTE -> Freshness.Seconds(seconds)
            seconds < SECONDS_PER_HOUR -> Freshness.Minutes(seconds / SECONDS_PER_MINUTE)
            else -> Freshness.Hours(seconds / SECONDS_PER_HOUR)
        }
    }

    /** Distance and bearing from [me] to [partner]; null without this phone's own position. */
    fun radar(me: GeoPoint?, partner: GeoPoint): RadarFix? =
        me?.let { RadarFix(GeoMath.distanceMeters(it, partner), GeoMath.bearingDegrees(it, partner)) }

    /** One of eight compass points for [bearingDegrees]: 0 north, 1 north-east, ... 7 north-west. */
    fun compassPoint(bearingDegrees: Double): Int {
        val normal = ((bearingDegrees % FULL_TURN) + FULL_TURN) % FULL_TURN
        return ((normal / COMPASS_STEP).roundToInt()) % COMPASS_POINTS
    }

    /**
     * The radar's outer ring in metres: the smallest step of [SCALE_STEPS] that holds [distanceMeters] and the
     * partner's accuracy circle, so the dot always sits inside the ring.
     */
    fun scaleMeters(distanceMeters: Double, accuracyMeters: Int): Double {
        val needed = distanceMeters + accuracyMeters
        return SCALE_STEPS.firstOrNull { it >= needed } ?: SCALE_STEPS.last()
    }

    /** Whole metres below a kilometre, else kilometres with one decimal (below 100 km) or none. */
    fun distanceParts(meters: Double): Pair<Boolean, String> = when {
        meters < METERS_PER_KM -> false to meters.roundToInt().toString()
        meters < TENTHS_LIMIT_METERS -> true to "%.1f".format(meters / METERS_PER_KM)
        else -> true to (meters / METERS_PER_KM).roundToInt().toString()
    }

    private const val MILLIS_PER_SECOND = 1_000L
    private const val JUST_NOW_SECONDS = 5
    private const val SECONDS_PER_MINUTE = 60
    private const val SECONDS_PER_HOUR = 3_600
    private const val FULL_TURN = 360.0
    private const val COMPASS_POINTS = 8
    private const val COMPASS_STEP = FULL_TURN / COMPASS_POINTS
    private const val METERS_PER_KM = 1_000.0
    private const val TENTHS_LIMIT_METERS = 100_000.0
    private val SCALE_STEPS = listOf(100.0, 500.0, 2_000.0, 10_000.0, 50_000.0, 250_000.0, 1_000_000.0, 20_100_000.0)
}
