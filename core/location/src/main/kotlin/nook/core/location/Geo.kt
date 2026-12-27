package nook.core.location

import kotlin.math.PI
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A point in units of 10^-7 degree (about 1 cm at the equator). Coordinates are among the most sensitive data Nook
 * handles (CLAUDE.md rule 15): the string form is redacted, so a point can never reach a log line, an error or a
 * notification through string conversion.
 */
class GeoPoint(val latitudeE7: Int, val longitudeE7: Int) {
    val latitude: Double get() = latitudeE7 / E7
    val longitude: Double get() = longitudeE7 / E7

    override fun equals(other: Any?): Boolean =
        other is GeoPoint && other.latitudeE7 == latitudeE7 && other.longitudeE7 == longitudeE7

    override fun hashCode(): Int = 31 * latitudeE7 + longitudeE7

    override fun toString(): String = "GeoPoint(redacted)"

    companion object {
        const val E7 = 10_000_000.0
        const val MAX_LATITUDE_E7 = 900_000_000
        const val MAX_LONGITUDE_E7 = 1_800_000_000

        /**
         * Degrees to a point, clamped to the valid ranges (longitude wrapped into [-180, 180)). Total: a non-finite
         * value counts as 0 (the platform never reports one; the source drops such fixes before this). O(1).
         */
        fun of(latitude: Double, longitude: Double): GeoPoint {
            if (!latitude.isFinite() || !longitude.isFinite()) return of(finite(latitude), finite(longitude))
            val lat = (latitude * E7).roundToLong().coerceIn(-MAX_LATITUDE_E7.toLong(), MAX_LATITUDE_E7.toLong())
            return GeoPoint(lat.toInt(), wrapLongitudeE7((longitude * E7).roundToLong()))
        }

        private fun finite(value: Double): Double = if (value.isFinite()) value else 0.0

        private fun wrapLongitudeE7(value: Long): Int {
            val span = 2L * MAX_LONGITUDE_E7
            return (Math.floorMod(value + MAX_LONGITUDE_E7, span) - MAX_LONGITUDE_E7).toInt()
        }
    }
}

/**
 * One position from the platform: where, how sure the platform is ([accuracyMeters], never improved upon by Nook), and
 * when ([elapsedMillis], the boot-elapsed clock, which keeps counting in deep sleep). Redacted string form.
 */
class LocationFix(
    val point: GeoPoint,
    val accuracyMeters: Int,
    val elapsedMillis: Long,
    /** Ground speed in m/s when the platform reported one. */
    val speedMetersPerSecond: Float? = null,
) {
    override fun toString(): String = "LocationFix(accuracy=$accuracyMeters, redacted)"

    companion object {
        /** Accuracy values outside this range are clamped (a platform reporting 0 m is treated as 1 m). */
        const val MIN_ACCURACY_METERS = 1
        const val MAX_ACCURACY_METERS = 50_000
    }
}

/** Great-circle helpers on a spherical Earth (error under 0.5 percent, far below any fix's accuracy). All O(1). */
object GeoMath {
    const val EARTH_RADIUS_METERS = 6_371_008.8
    private const val HALF_TURN_DEGREES = 180.0
    private const val FULL_TURN_DEGREES = 360.0

    /** Haversine distance in meters. */
    fun distanceMeters(from: GeoPoint, to: GeoPoint): Double {
        val lat1 = radians(from.latitude)
        val lat2 = radians(to.latitude)
        val dLat = lat2 - lat1
        val dLon = radians(to.longitude - from.longitude)
        val h = sin(dLat / 2) * sin(dLat / 2) + cos(lat1) * cos(lat2) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * EARTH_RADIUS_METERS * asin(min(1.0, sqrt(h)))
    }

    /** Initial bearing from [from] to [to], degrees clockwise from true north in [0, 360). */
    fun bearingDegrees(from: GeoPoint, to: GeoPoint): Double {
        val lat1 = radians(from.latitude)
        val lat2 = radians(to.latitude)
        val dLon = radians(to.longitude - from.longitude)
        val y = sin(dLon) * cos(lat2)
        val x = cos(lat1) * sin(lat2) - sin(lat1) * cos(lat2) * cos(dLon)
        val degrees = atan2(y, x) * HALF_TURN_DEGREES / PI
        return (degrees + FULL_TURN_DEGREES) % FULL_TURN_DEGREES
    }

    internal fun radians(degrees: Double): Double = degrees * PI / HALF_TURN_DEGREES
}
