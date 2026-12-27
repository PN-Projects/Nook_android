package nook.core.location

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Jitter smoothing (LOCATION_SHARING.md section 4): a one-state Kalman filter on latitude and longitude with a shared
 * variance in square meters, so a noisy fix moves the dot by less than its own error and the partner never sees a
 * dot that teleports back and forth.
 *
 * - **Process noise** grows with the time since the last fix at the larger of [MIN_SPEED_METERS_PER_SECOND] and the
 *   platform's speed, so a moving phone is followed closely.
 * - **Real jumps** (a fix further than [JUMP_SIGMAS] combined errors away, as after a tunnel) restart the filter at
 *   the fix rather than dragging the dot across the map.
 * - **Never better than the platform:** the accuracy reported for a smoothed fix is the larger of the filter's own
 *   error and the platform's accuracy for the newest fix, so smoothing never claims a precision the phone does not
 *   have.
 *
 * O(1) time per fix, O(1) state. Owned by one sampling loop; not thread-safe.
 */
class JitterFilter {
    private var latitude = 0.0
    private var longitude = 0.0
    private var variance = -1.0
    private var lastMillis = 0L

    fun accept(fix: LocationFix): LocationFix {
        val measurement = fix.accuracyMeters.toDouble().let { it * it }
        val elapsed = ((fix.elapsedMillis - lastMillis).coerceAtLeast(0L)) / MILLIS_PER_SECOND
        val speed = max(MIN_SPEED_METERS_PER_SECOND, fix.speedMetersPerSecond?.toDouble() ?: 0.0)
        val predicted = if (variance < 0) -1.0 else variance + elapsed * elapsed * speed * speed
        if (predicted < 0 || jumped(fix, predicted)) return restart(fix, measurement)
        val gain = predicted / (predicted + measurement)
        latitude += gain * (fix.point.latitude - latitude)
        longitude += gain * wrapDegrees(fix.point.longitude - longitude)
        longitude = wrapDegrees(longitude)
        variance = (1 - gain) * predicted
        lastMillis = fix.elapsedMillis
        val accuracy = max(ceil(sqrt(variance)).toInt(), fix.accuracyMeters)
            .coerceIn(LocationFix.MIN_ACCURACY_METERS, LocationFix.MAX_ACCURACY_METERS)
        return LocationFix(GeoPoint.of(latitude, longitude), accuracy, fix.elapsedMillis, fix.speedMetersPerSecond)
    }

    /** Forgets everything; the next fix starts afresh. */
    fun reset() {
        variance = -1.0
    }

    private fun jumped(fix: LocationFix, predicted: Double): Boolean {
        val distance = GeoMath.distanceMeters(GeoPoint.of(latitude, longitude), fix.point)
        return distance > JUMP_SIGMAS * (sqrt(predicted) + fix.accuracyMeters)
    }

    private fun restart(fix: LocationFix, measurement: Double): LocationFix {
        latitude = fix.point.latitude
        longitude = fix.point.longitude
        variance = measurement
        lastMillis = fix.elapsedMillis
        return fix
    }

    private fun wrapDegrees(degrees: Double): Double =
        ((degrees + HALF_TURN) % FULL_TURN + FULL_TURN) % FULL_TURN - HALF_TURN

    private companion object {
        const val MIN_SPEED_METERS_PER_SECOND = 1.5
        const val JUMP_SIGMAS = 4.0
        const val MILLIS_PER_SECOND = 1_000.0
        const val HALF_TURN = 180.0
        const val FULL_TURN = 360.0
    }
}
