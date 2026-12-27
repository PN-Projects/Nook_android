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
import org.junit.Assert.assertTrue
import org.junit.Test

/** The mailbox path's adaptive low rate and Find each other's high rate (ADR-117, LOCATION_SHARING.md section 3). */
class SamplingPathsTest {
    private val full = BatteryState(percent = 80, charging = false)
    private val low = BatteryState(percent = 10, charging = false)

    private fun plan(
        path: SamplingPath,
        speed: Float? = null,
        stationary: Long = 0,
        battery: BatteryState = full,
        precision: SamplingPrecision = SamplingPrecision.Exact,
        sentToday: Int = 0,
    ) = SamplingPolicy.plan(SamplingInput(speed, stationary, battery, precision, path, sentToday))

    @Test
    fun `the mailbox path sends every 30 to 60 seconds while moving and 3 to 5 minutes when still`() {
        assertEquals(30_000L, plan(SamplingPath.Mailbox, speed = 20f).intervalMillis)
        assertEquals(60_000L, plan(SamplingPath.Mailbox, speed = 1.6f).intervalMillis)
        assertEquals("unknown speed is the slower moving rate", 60_000L, plan(SamplingPath.Mailbox).intervalMillis)
        val still = plan(SamplingPath.Mailbox, stationary = SamplingPolicy.STATIONARY_SHORT_MILLIS)
        assertEquals(180_000L, still.intervalMillis)
        val longer = plan(SamplingPath.Mailbox, stationary = SamplingPolicy.STATIONARY_LONG_MILLIS)
        assertEquals(300_000L, longer.intervalMillis)
    }

    @Test
    fun `approximate and city use one fixed mailbox rate whatever the motion`() = runTest {
        checkAll(
            PropTestConfig(iterations = 300),
            Arb.float(0f, 60f).orNull(),
            Arb.long(0L, 3_600_000L),
        ) { speed, stationary ->
            assertEquals(
                180_000L,
                plan(SamplingPath.Mailbox, speed, stationary, precision = SamplingPrecision.Approximate).intervalMillis,
            )
            assertEquals(
                300_000L,
                plan(SamplingPath.Mailbox, speed, stationary, precision = SamplingPrecision.City).intervalMillis,
            )
        }
    }

    @Test
    fun `after the daily allowance exact mailbox updates slow to every 5 minutes`() {
        val fast = plan(SamplingPath.Mailbox, speed = 20f, sentToday = SamplingPolicy.MAILBOX_DAILY_FAST - 1)
        assertEquals(30_000L, fast.intervalMillis)
        val slowed = plan(SamplingPath.Mailbox, speed = 20f, sentToday = SamplingPolicy.MAILBOX_DAILY_FAST)
        assertEquals(300_000L, slowed.intervalMillis)
        // Worst case for one UTC day: the allowance at 30 s, then 5 minutes for the rest of the day.
        val worst = SamplingPolicy.MAILBOX_DAILY_FAST + (DAY_MILLIS / SamplingPolicy.MAILBOX_STILL_LONG_MILLIS)
        assertTrue("location stays well inside the 1,024 gap budget: $worst", worst < GAP_BUDGET - 200)
    }

    @Test
    fun `low battery slows the mailbox path four times and says so`() {
        val plan = plan(SamplingPath.Mailbox, speed = 20f, battery = low)
        assertTrue(plan.lowBattery)
        assertEquals(120_000L, plan.intervalMillis)
        val city = plan(SamplingPath.Mailbox, battery = low, precision = SamplingPrecision.City)
        assertEquals(SamplingPolicy.MAX_INTERVAL_MILLIS, city.intervalMillis)
    }

    @Test
    fun `find each other samples every second, every two on low battery`() = runTest {
        checkAll(
            PropTestConfig(iterations = 200),
            Arb.float(0f, 60f).orNull(),
            Arb.long(0L, 3_600_000L),
            Arb.int(0, 100),
            Arb.boolean(),
        ) { speed, stationary, percent, charging ->
            val battery = BatteryState(percent, charging)
            val plan = plan(SamplingPath.Find, speed, stationary, battery)
            val expected = if (SamplingPolicy.isLow(battery)) 2_000L else 1_000L
            assertEquals(expected, plan.intervalMillis)
            assertEquals(SamplingPolicy.isLow(battery), plan.lowBattery)
        }
    }

    @Test
    fun `every plan on every path stays within the wire's window`() = runTest {
        checkAll(
            PropTestConfig(iterations = 500),
            Arb.enum<SamplingPath>(),
            Arb.enum<SamplingPrecision>(),
            Arb.float(0f, 60f).orNull(),
            Arb.long(0L, 3_600_000L),
            Arb.int(0, 100),
        ) { path, precision, speed, stationary, percent ->
            val interval = plan(path, speed, stationary, BatteryState(percent, false), precision).intervalMillis
            assertTrue(interval in SamplingPolicy.FAST_INTERVAL_MILLIS..SamplingPolicy.MAX_INTERVAL_MILLIS)
            assertTrue("fits the update's u16 window", interval / 1_000 <= WINDOW_LIMIT_SECONDS)
        }
    }

    private companion object {
        const val DAY_MILLIS = 24L * 60 * 60 * 1_000
        const val GAP_BUDGET = 1_024
        const val WINDOW_LIMIT_SECONDS = 3_600
    }
}
