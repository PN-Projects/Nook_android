package nook.core.location

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.enum
import io.kotest.property.arbitrary.float
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.orNull
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Adaptive sampling (LOCATION_SHARING.md section 4, acceptance test 8), smoothing and the geometry helpers. */
class SamplingTest {
    private val full = BatteryState(percent = 80, charging = false)

    private fun plan(
        speed: Float? = null,
        stationary: Long = 0,
        battery: BatteryState = full,
        precision: SamplingPrecision = SamplingPrecision.Exact,
    ) = SamplingPolicy.plan(SamplingInput(speed, stationary, battery, precision))

    @Test
    fun `moving on the live path samples every 1 to 5 seconds by speed`() {
        assertEquals(1_000L, plan(speed = 20f).intervalMillis)
        assertEquals(2_000L, plan(speed = 1.6f).intervalMillis)
        assertEquals(5_000L, plan(speed = 0.4f).intervalMillis)
        assertEquals("unknown speed is slow, never fast", 5_000L, plan(speed = null).intervalMillis)
    }

    @Test
    fun `standing still backs off and moving again returns at once`() {
        assertEquals(5_000L, plan(stationary = 60_000).intervalMillis)
        assertEquals(15_000L, plan(stationary = SamplingPolicy.STATIONARY_SHORT_MILLIS).intervalMillis)
        assertEquals(60_000L, plan(stationary = SamplingPolicy.STATIONARY_LONG_MILLIS).intervalMillis)
        assertEquals(1_000L, plan(speed = 10f, stationary = 0).intervalMillis)
    }

    @Test
    fun `battery below 15 percent slows sampling and says so, charging restores it`() {
        val low = BatteryState(percent = 14, charging = false)
        val lowPlan = plan(speed = 20f, battery = low)
        assertTrue(lowPlan.lowBattery)
        assertEquals(SamplingPolicy.LOW_BATTERY_FLOOR_MILLIS, lowPlan.intervalMillis)
        assertEquals(240_000L, plan(stationary = SamplingPolicy.STATIONARY_LONG_MILLIS, battery = low).intervalMillis)
        val charging = plan(speed = 20f, battery = low.copy(charging = true))
        assertFalse(charging.lowBattery)
        assertEquals(1_000L, charging.intervalMillis)
        assertFalse("15 percent is not low", plan(battery = BatteryState(15, false)).lowBattery)
        assertFalse("an unknown level is not low", plan(battery = BatteryState(null, false)).lowBattery)
    }

    @Test
    fun `coarse precision needs far fewer samples`() {
        assertEquals(30_000L, plan(speed = 20f, precision = SamplingPrecision.Approximate).intervalMillis)
        assertEquals(300_000L, plan(speed = 20f, precision = SamplingPrecision.City).intervalMillis)
        // One fixed interval for coarse shares: standing still or moving looks the same (security re-review L-D).
        for (precision in listOf(SamplingPrecision.Approximate, SamplingPrecision.City)) {
            val moving = plan(speed = 20f, precision = precision).intervalMillis
            val still = SamplingPolicy.plan(
                SamplingInput(null, SamplingPolicy.STATIONARY_LONG_MILLIS, BatteryState(80, false), precision),
            ).intervalMillis
            assertEquals(moving, still)
        }
    }

    @Test
    fun `every plan is bounded and low battery is never faster than normal`() = runTest {
        checkAll(
            PropTestConfig(iterations = 2_000),
            Arb.float(0f, 100f).orNull(),
            Arb.long(0L..3_600_000L),
            Arb.int(0..100).orNull(),
            Arb.boolean(),
            Arb.enum<SamplingPrecision>(),
        ) { speed, stationary, percent, charging, precision ->
            val battery = BatteryState(percent, charging)
            val planned = SamplingPolicy.plan(SamplingInput(speed, stationary, battery, precision))
            assertTrue(planned.intervalMillis in 1_000L..SamplingPolicy.MAX_INTERVAL_MILLIS)
            val normal = SamplingPolicy.plan(SamplingInput(speed, stationary, battery.copy(charging = true), precision))
            assertTrue(planned.intervalMillis >= normal.intervalMillis)
            assertEquals(SamplingPolicy.isLow(battery), planned.lowBattery)
        }
    }

    @Test
    fun `the stationary tracker counts time near one anchor and resets on a move`() {
        val tracker = StationaryTracker()
        assertEquals(0L, tracker.update(fix(52.0, 13.0, at = 0)))
        assertEquals(60_000L, tracker.update(fix(52.0001, 13.0, at = 60_000)))
        assertEquals("100 m away is a move", 0L, tracker.update(fix(52.001, 13.0, at = 70_000)))
        assertEquals(5_000L, tracker.update(fix(52.001, 13.0, at = 75_000)))
    }

    @Test
    fun `smoothing damps jitter and never claims better accuracy than the platform`() {
        val filter = JitterFilter()
        val random = java.util.Random(1)
        var last: LocationFix? = null
        repeat(100) { second ->
            val noisy = fix(52.0 + random.nextGaussian() * 0.0001, 13.0, at = second * 1_000L, accuracy = 15)
            last = filter.accept(noisy)
            assertTrue("never better than the platform", last.accuracyMeters >= noisy.accuracyMeters)
        }
        val error = GeoMath.distanceMeters(GeoPoint.of(52.0, 13.0), last!!.point)
        assertTrue("the smoothed dot stays near the truth ($error m)", error < 10.0)
    }

    @Test
    fun `a real jump restarts the filter at the new fix`() {
        val filter = JitterFilter()
        filter.accept(fix(52.0, 13.0, at = 0))
        val jumped = filter.accept(fix(52.1, 13.0, at = 1_000))
        assertEquals(GeoPoint.of(52.1, 13.0), jumped.point)
    }

    @Test
    fun `distance and bearing match known values`() {
        val paris = GeoPoint.of(48.8566, 2.3522)
        val london = GeoPoint.of(51.5074, -0.1278)
        assertEquals(343_500.0, GeoMath.distanceMeters(paris, london), 1_500.0)
        assertEquals(330.0, GeoMath.bearingDegrees(paris, london), 2.0)
        assertEquals(0.0, GeoMath.bearingDegrees(GeoPoint.of(0.0, 0.0), GeoPoint.of(1.0, 0.0)), 0.001)
        assertEquals(90.0, GeoMath.bearingDegrees(GeoPoint.of(0.0, 0.0), GeoPoint.of(0.0, 1.0)), 0.001)
        assertEquals("LocationFix(accuracy=5, redacted)", fix(1.0, 2.0, at = 0, accuracy = 5).toString())
    }

    private fun fix(lat: Double, lon: Double, at: Long, accuracy: Int = 5) =
        LocationFix(GeoPoint.of(lat, lon), accuracy, at)
}
