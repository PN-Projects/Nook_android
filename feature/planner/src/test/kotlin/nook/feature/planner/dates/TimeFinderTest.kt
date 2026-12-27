package nook.feature.planner.dates

import nook.core.protocol.skies.SleepWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneId
import kotlin.random.Random

/** "Find a time" (ADR-110 item 5): hand-computed windows, DST nights, none, and a property over random inputs. */
class TimeFinderTest {
    private fun at(text: String): Long = Instant.parse(text).toEpochMilli()

    private fun minutes(hour: Int, minute: Int = 0) = hour * 60 + minute

    @Test
    fun `London and Kolkata overlap in the London morning`() {
        // London sleeps 23:00 to 07:00 (UTC in January); Kolkata (UTC+5:30) sleeps 00:00 to 08:00, 18:30 to 02:30 UTC.
        val me = Hours(ZoneId.of("Europe/London"), SleepWindow(minutes(23), minutes(7)))
        val partner = Hours(ZoneId.of("Asia/Kolkata"), SleepWindow(minutes(0), minutes(8)))
        val now = at("2027-01-11T05:10:00Z")
        // Both awake from 07:00 UTC (London wakes) until 18:30 UTC (Kolkata sleeps).
        assertEquals(at("2027-01-11T07:00:00Z"), TimeFinder.next(now, me, partner))
    }

    @Test
    fun `when both are awake now it starts at the next quarter hour`() {
        val me = Hours(ZoneId.of("Europe/London"), SleepWindow(minutes(23), minutes(7)))
        val partner = Hours(ZoneId.of("Europe/Paris"), SleepWindow(minutes(23), minutes(7)))
        assertEquals(at("2027-01-11T12:15:00Z"), TimeFinder.next(at("2027-01-11T12:01:00Z"), me, partner))
    }

    @Test
    fun `no window when the sleep hours leave less than an hour of overlap all week`() {
        // Opposite schedules: each is awake only while the other sleeps.
        val me = Hours(ZoneId.of("UTC"), SleepWindow(minutes(12), minutes(0)))
        val partner = Hours(ZoneId.of("UTC"), SleepWindow(minutes(0), minutes(12)))
        assertNull(TimeFinder.next(at("2027-01-11T05:00:00Z"), me, partner))
    }

    @Test
    fun `a spring-forward night is an hour shorter, so the morning starts an hour earlier in UTC`() {
        val me = Hours(ZoneId.of("America/New_York"), SleepWindow(minutes(23), minutes(7)))
        val partner = Hours(ZoneId.of("UTC"), SleepWindow(minutes(2), minutes(3)))
        // Saturday 7 March 2026 23:00 EST (04:00Z on the 8th); wakes Sunday 07:00 EDT = 11:00Z.
        assertEquals(at("2026-03-08T11:00:00Z"), TimeFinder.next(at("2026-03-08T04:30:00Z"), me, partner))
        // A week earlier the same morning began at 12:00Z (07:00 EST).
        assertEquals(at("2026-03-01T12:00:00Z"), TimeFinder.next(at("2026-03-01T04:30:00Z"), me, partner))
    }

    @Test
    fun `a suggestion always has both awake for its whole length`() {
        val random = Random(42)
        val zones = listOf("Europe/London", "Asia/Kolkata", "America/New_York", "Australia/Sydney", "Asia/Kathmandu")
            .map(ZoneId::of)
        repeat(300) {
            val me = Hours(zones.random(random), window(random))
            val partner = Hours(zones.random(random), window(random))
            val now = at("2026-01-01T00:00:00Z") + random.nextLong(0, 365L * TimeFinder.DAY_MILLIS)
            val found = TimeFinder.next(now, me, partner) ?: return@repeat
            assertTrue(found >= now)
            assertEquals(0L, found % TimeFinder.STEP_MILLIS)
            val until = now + 8 * TimeFinder.DAY_MILLIS
            for (person in listOf(me, partner)) {
                val awake = TimeFinder.awake(now, until, person)
                assertTrue(awake.any { it.start <= found && found + TimeFinder.DEFAULT_LENGTH_MILLIS <= it.end })
            }
        }
    }

    private fun window(random: Random): SleepWindow {
        val sleep = random.nextInt(0, 24 * 60)
        val wake = (sleep + random.nextInt(4 * 60, 10 * 60)) % (24 * 60)
        return SleepWindow(sleep, wake)
    }
}
