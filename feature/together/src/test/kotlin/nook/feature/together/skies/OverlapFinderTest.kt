package nook.feature.together.skies

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.protocol.skies.SleepWindow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

/**
 * The overlap finder (FR-LD-2, ADR-092): midnight-wrapping and same-day windows, zero and full overlap, and the
 * daylight-saving changes of New York, London and Sydney, checked against UTC instants worked out by hand.
 */
class OverlapFinderTest {
    private val utc = ZoneId.of("UTC")
    private val newYork = ZoneId.of("America/New_York")
    private val london = ZoneId.of("Europe/London")
    private val sydney = ZoneId.of("Australia/Sydney")
    private val kolkata = ZoneId.of("Asia/Kolkata")

    @Test
    fun `windows that cross midnight and windows within a day overlap where both are awake`() {
        val now = at("2026-06-01T12:00:00Z")
        val me = Sleeper(utc, window(23, 0, 7, 0))
        val partner = Sleeper(utc, window(1, 0, 9, 0))
        assertEquals(
            listOf(
                span("2026-06-01T12:00:00Z", "2026-06-01T23:00:00Z"),
                span("2026-06-02T09:00:00Z", "2026-06-02T12:00:00Z"),
            ),
            OverlapFinder.overlap(now, me, partner),
        )
    }

    @Test
    fun `partners in different zones get the windows in UTC`() {
        // 08:00 in New York (EDT), 17:30 in Kolkata.
        val now = at("2026-06-01T12:00:00Z")
        val me = Sleeper(newYork, window(23, 0, 7, 0))
        val partner = Sleeper(kolkata, window(23, 30, 7, 30))
        assertEquals(
            listOf(
                span("2026-06-01T12:00:00Z", "2026-06-01T18:00:00Z"),
                span("2026-06-02T02:00:00Z", "2026-06-02T03:00:00Z"),
                span("2026-06-02T11:00:00Z", "2026-06-02T12:00:00Z"),
            ),
            OverlapFinder.overlap(now, me, partner),
        )
    }

    @Test
    fun `no shared waking hours give no window`() {
        val now = at("2026-06-01T12:00:00Z")
        // One sleeps through the other's day exactly.
        val me = Sleeper(utc, window(23, 0, 7, 0))
        val partner = Sleeper(utc, window(7, 0, 23, 0))
        assertEquals(emptyList<TimeSpan>(), OverlapFinder.overlap(now, me, partner))
        // Touching ends and a ten-minute sliver are not offered either.
        val sliver = Sleeper(utc, window(7, 10, 22, 50))
        assertEquals(emptyList<TimeSpan>(), OverlapFinder.overlap(now, Sleeper(utc, window(22, 50, 7, 0)), sliver))
    }

    @Test
    fun `identical hours overlap fully`() {
        val now = at("2026-06-01T03:00:00Z")
        val me = Sleeper(london, window(23, 0, 7, 0))
        assertEquals(OverlapFinder.awake(now, me), OverlapFinder.overlap(now, me, me))
        // 04:00 BST, asleep until 07:00 BST (06:00Z), awake until 23:00 BST (22:00Z), then asleep past the horizon.
        assertEquals(listOf(span("2026-06-01T06:00:00Z", "2026-06-01T22:00:00Z")), OverlapFinder.overlap(now, me, me))
    }

    @Test
    fun `a New York spring-forward night is an hour shorter`() {
        // 2026-03-08 02:00 EST becomes 03:00 EDT. Asleep 01:00 to 09:00: 06:00Z to 13:00Z, seven hours.
        val now = at("2026-03-07T20:00:00Z")
        val person = Sleeper(newYork, window(1, 0, 9, 0))
        assertEquals(
            listOf(
                span("2026-03-07T20:00:00Z", "2026-03-08T06:00:00Z"),
                span("2026-03-08T13:00:00Z", "2026-03-08T20:00:00Z"),
            ),
            OverlapFinder.awake(now, person),
        )
    }

    @Test
    fun `a sleep time inside the New York gap moves forward by the gap`() {
        // 02:30 does not exist on 2026-03-08: it is read as 03:30 EDT (07:30Z); waking at 08:00 EDT is 12:00Z.
        val now = at("2026-03-07T20:00:00Z")
        val person = Sleeper(newYork, window(2, 30, 8, 0))
        assertEquals(
            listOf(
                span("2026-03-07T20:00:00Z", "2026-03-08T07:30:00Z"),
                span("2026-03-08T12:00:00Z", "2026-03-08T20:00:00Z"),
            ),
            OverlapFinder.awake(now, person),
        )
    }

    @Test
    fun `a London fall-back night is an hour longer and an ambiguous wake takes the earlier offset`() {
        // 2026-10-25 02:00 BST becomes 01:00 GMT. Asleep 23:00 BST (22:00Z) to 07:00 GMT (07:00Z): nine hours.
        val now = at("2026-10-24T12:00:00Z")
        assertEquals(
            listOf(
                span("2026-10-24T12:00:00Z", "2026-10-24T22:00:00Z"),
                span("2026-10-25T07:00:00Z", "2026-10-25T12:00:00Z"),
            ),
            OverlapFinder.awake(now, Sleeper(london, window(23, 0, 7, 0))),
        )
        // 01:30 happens twice that night; the first (BST, 00:30Z) is when they wake.
        assertEquals(
            span("2026-10-24T12:00:00Z", "2026-10-24T22:00:00Z"),
            OverlapFinder.awake(now, Sleeper(london, window(23, 0, 1, 30))).first(),
        )
        assertEquals(
            at("2026-10-25T00:30:00Z"),
            OverlapFinder.awake(now, Sleeper(london, window(23, 0, 1, 30)))[1].start,
        )
    }

    @Test
    fun `Sydney's spring-forward and fall-back nights follow the southern calendar`() {
        // 2026-10-04 02:00 AEST becomes 03:00 AEDT. Asleep 22:00 AEST (12:00Z) to 06:00 AEDT (19:00Z): seven hours.
        val spring = at("2026-10-03T00:00:00Z")
        assertEquals(
            listOf(
                span("2026-10-03T00:00:00Z", "2026-10-03T12:00:00Z"),
                span("2026-10-03T19:00:00Z", "2026-10-04T00:00:00Z"),
            ),
            OverlapFinder.awake(spring, Sleeper(sydney, window(22, 0, 6, 0))),
        )
        // 2026-04-05 03:00 AEDT becomes 02:00 AEST. Asleep 22:00 AEDT (11:00Z) to 06:00 AEST (20:00Z): nine hours.
        val autumn = at("2026-04-04T00:00:00Z")
        assertEquals(
            listOf(
                span("2026-04-04T00:00:00Z", "2026-04-04T11:00:00Z"),
                span("2026-04-04T20:00:00Z", "2026-04-05T00:00:00Z"),
            ),
            OverlapFinder.awake(autumn, Sleeper(sydney, window(22, 0, 6, 0))),
        )
    }

    @Test
    fun `results are sorted, disjoint, inside the horizon and awake for both, for any zones and windows`() = runTest {
        val zones = listOf(
            utc,
            newYork,
            london,
            sydney,
            kolkata,
            ZoneId.of("Asia/Kathmandu"),
            ZoneId.of("Pacific/Chatham"),
        )
        checkAll(
            PropTestConfig(iterations = 500),
            Arb.long(at("2026-01-01T00:00:00Z").epochSecond..at("2027-01-01T00:00:00Z").epochSecond),
            Arb.element(zones),
            Arb.element(zones),
            Arb.int(0 until DAY),
            Arb.int(0 until DAY),
            Arb.int(0 until DAY),
            Arb.int(0 until DAY),
        ) { seconds, zoneA, zoneB, sleepA, wakeA, sleepB, wakeB ->
            if (sleepA == wakeA || sleepB == wakeB) return@checkAll
            val now = Instant.ofEpochSecond(seconds)
            val a = Sleeper(zoneA, SleepWindow(sleepA, wakeA))
            val b = Sleeper(zoneB, SleepWindow(sleepB, wakeB))
            val spans = OverlapFinder.overlap(now, a, b)
            assertTrue(spans.size <= MAX_SPANS)
            spans.zipWithNext().forEach { (x, y) -> assertTrue(x.end < y.start || x.end == y.start) }
            spans.forEach { span ->
                assertTrue(span.start >= now && span.end <= now.plus(OverlapFinder.HORIZON))
                assertTrue(span.duration >= OverlapFinder.MIN_WINDOW)
                // The middle of a window is a moment neither sleeps (away from a clock change, where a gap or a
                // repeated hour makes "the local time is inside the window" a different question; the DST cases
                // above check those nights exactly).
                val middle = span.start.plus(span.duration.dividedBy(2))
                if (steady(zoneA, now) && steady(zoneB, now)) assertTrue(!asleep(middle, a) && !asleep(middle, b))
            }
        }
    }

    /** No clock change within two days of [now] in [zone]. */
    private fun steady(zone: ZoneId, now: Instant): Boolean {
        val next = zone.rules.nextTransition(now.minus(Duration.ofDays(2)))
        return next == null || next.instant > now.plus(Duration.ofDays(2))
    }

    /** Asleep by the plain definition: the local time of day is inside the window. */
    private fun asleep(at: Instant, person: Sleeper): Boolean {
        val local = at.atZone(person.zone)
        val minute = local.hour * 60 + local.minute
        val window = person.sleep
        return if (window.sleepMinute < window.wakeMinute) {
            minute >= window.sleepMinute && minute < window.wakeMinute
        } else {
            minute >= window.sleepMinute || minute < window.wakeMinute
        }
    }

    private fun window(sleepHour: Int, sleepMinute: Int, wakeHour: Int, wakeMinute: Int) =
        SleepWindow(sleepHour * 60 + sleepMinute, wakeHour * 60 + wakeMinute)

    private fun at(text: String): Instant = Instant.parse(text)

    private fun span(start: String, end: String) = TimeSpan(at(start), at(end))

    private companion object {
        const val DAY = 1440
        const val MAX_SPANS = 10
    }
}
