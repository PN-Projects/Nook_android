package nook.feature.planner.countdown

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * Countdown time maths (ADR-088): yearly recurrence with February 29, daylight-saving changes, and partners in
 * different zones. Every instant is an argument, as from an injected clock.
 */
class CountdownMathTest {
    private val newYork = ZoneId.of("America/New_York")
    private val kolkata = ZoneId.of("Asia/Kolkata")
    private val auckland = ZoneId.of("Pacific/Auckland")

    private fun millis(local: String, zone: ZoneId): Long =
        LocalDateTime.parse(local).atZone(zone).toInstant().toEpochMilli()

    private fun remaining(whenever: CountdownWhen, local: String, zone: ZoneId): Remaining =
        CountdownMath.remaining(whenever, millis(local, zone), zone)

    @Test
    fun `february 29 falls on february 28 in other years and on the 29th in leap years`() {
        assertEquals(LocalDate.of(2027, 2, 28), CountdownMath.occurrence(2, 29, 2027))
        assertEquals(LocalDate.of(2028, 2, 29), CountdownMath.occurrence(2, 29, 2028))
        assertEquals(LocalDate.of(2100, 2, 28), CountdownMath.occurrence(2, 29, 2100)) // Not a leap year.
        assertEquals(LocalDate.of(2000, 2, 29), CountdownMath.occurrence(2, 29, 2000))
        val leapDay = CountdownWhen.Yearly(2, 29, 2024)
        // In January 2027 the next one is February 28, 2027, the third anniversary.
        val january = remaining(leapDay, "2027-01-10T09:00", kolkata)
        assertEquals(Phase.Upcoming, january.phase)
        assertEquals(49L, january.days)
        assertEquals(3, january.years)
        // On February 28, 2027 it is today; on March 1 the next one is February 29, 2028.
        assertEquals(Phase.Today, remaining(leapDay, "2027-02-28T23:59", kolkata).phase)
        val march = remaining(leapDay, "2027-03-01T00:00", kolkata)
        assertEquals(Phase.Upcoming, march.phase)
        assertEquals(365L, march.days)
        assertEquals(4, march.years)
        assertEquals(millis("2028-02-29T00:00", kolkata), march.atMillis)
        // In a leap year, February 28 is the day before.
        assertEquals(1L, remaining(leapDay, "2028-02-28T12:00", kolkata).days)
    }

    @Test
    fun `a yearly date never passes and counts years only after its first year`() {
        val birthday = CountdownWhen.Yearly(12, 25, 2026)
        val today = remaining(birthday, "2026-12-25T08:00", kolkata)
        assertEquals(Phase.Today, today.phase)
        assertEquals(null, today.years) // The first year itself is not an anniversary.
        val after = remaining(birthday, "2026-12-26T00:00", kolkata)
        assertEquals(Phase.Upcoming, after.phase)
        assertEquals(364L, after.days)
        assertEquals(1, after.years)
        assertEquals(null, remaining(CountdownWhen.Yearly(12, 25, null), "2026-12-26T00:00", kolkata).years)
    }

    @Test
    fun `a moment counts the hours that really pass across the spring-forward change`() {
        // New York springs forward on 2027-03-14 at 02:00: noon Saturday to noon Sunday is 23 hours.
        val sundayNoon = CountdownWhen.At(millis("2027-03-14T12:00", newYork))
        val left = remaining(sundayNoon, "2027-03-13T12:00", newYork)
        assertEquals(Phase.Upcoming, left.phase)
        assertEquals(0L, left.days)
        assertEquals(23, left.hours)
        assertEquals(0, left.minutes)
        // And across the fall-back change (2027-11-07) a calendar day is 25 hours.
        val fall = remaining(CountdownWhen.At(millis("2027-11-07T12:00", newYork)), "2027-11-06T12:00", newYork)
        assertEquals(1L, fall.days)
        assertEquals(1, fall.hours)
    }

    @Test
    fun `a floating date counts calendar days and measures today on its real length`() {
        val monday = CountdownWhen.OnDay(LocalDate.of(2027, 3, 15))
        // Sunday 2027-03-14 is 23 hours long in New York: at noon 11 of them have gone.
        val sunday = remaining(monday, "2027-03-14T12:00", newYork)
        assertEquals(Phase.Upcoming, sunday.phase)
        assertEquals(1L, sunday.days)
        assertEquals(11f / 23f, sunday.ring, 1e-4f)
        assertEquals(millis("2027-03-15T00:00", newYork), sunday.atMillis)
        // Late Sunday evening it is still tomorrow, though fewer than 24 hours remain.
        assertEquals(1L, remaining(monday, "2027-03-14T23:30", newYork).days)
        assertEquals(Phase.Today, remaining(monday, "2027-03-15T00:00", newYork).phase)
        assertEquals(Phase.Passed, remaining(monday, "2027-03-16T00:00", newYork).phase)
        assertEquals(1L, remaining(monday, "2027-03-16T00:00", newYork).days)
        // The fall-back day is 25 hours long: at noon 13 have gone.
        val fallDay = remaining(CountdownWhen.OnDay(LocalDate.of(2027, 11, 8)), "2027-11-07T12:00", newYork)
        assertEquals(13f / 25f, fallDay.ring, 1e-4f)
    }

    @Test
    fun `a midnight that a gap skips begins at the first valid instant`() {
        // Brazil sprang forward at midnight: on 2018-11-04 the clocks went from 00:00 straight to 01:00. A past
        // transition, so the test does not depend on the time zone database's guess about future rules (CI and
        // desktop JDKs ship different releases).
        val saoPaulo = ZoneId.of("America/Sao_Paulo")
        val day = LocalDate.of(2018, 11, 4)
        val left = CountdownMath.remaining(CountdownWhen.OnDay(day), millis("2018-11-03T12:00", saoPaulo), saoPaulo)
        assertEquals(1L, left.days)
        val begins = ZonedDateTime.ofInstant(Instant.ofEpochMilli(left.atMillis), saoPaulo)
        assertEquals(LocalDateTime.parse("2018-11-04T01:00"), begins.toLocalDateTime())
        // That day is 23 hours long, so at noon 11 of them have gone.
        val noon = CountdownMath.remaining(CountdownWhen.OnDay(day), millis("2018-11-04T12:00", saoPaulo), saoPaulo)
        assertEquals(11f / 23f, noon.ring, 1e-4f)
    }

    @Test
    fun `partners in Kolkata and Auckland see the same moment and their own calendar days`() {
        // Set in Kolkata for midnight on New Year's Day there.
        val draft = CountdownDraft.from(null, millis("2026-12-25T10:00", kolkata), kolkata)
            .copy(allDay = false, epochDay = LocalDate.of(2027, 1, 1).toEpochDay(), minuteOfDay = 0)
        val newYear = (draft.toCountdown("New Year", kolkata) as CountdownCheck.Valid).countdown
        val moment = (newYear.whenever as CountdownWhen.At).epochMillis
        assertEquals(millis("2027-01-01T00:00", kolkata), moment)
        // In Auckland that moment is 07:30 on New Year's Day.
        assertEquals(
            LocalDateTime.parse("2027-01-01T07:30"),
            ZonedDateTime.ofInstant(Instant.ofEpochMilli(moment), auckland).toLocalDateTime(),
        )
        // Both phones count the same exact time left.
        val now = millis("2026-12-31T10:00", kolkata)
        val inKolkata = CountdownMath.remaining(newYear.whenever, now, kolkata)
        val inAuckland = CountdownMath.remaining(newYear.whenever, now, auckland)
        assertEquals(inKolkata, inAuckland)
        assertEquals(14, inKolkata.hours)
        // A floating New Year's Day is already today in Auckland while Kolkata still waits a day.
        val day = CountdownWhen.OnDay(LocalDate.of(2027, 1, 1))
        val instant = millis("2026-12-31T18:00", kolkata) // 01:30 on January 1 in Auckland.
        assertEquals(Phase.Today, CountdownMath.remaining(day, instant, auckland).phase)
        assertEquals(Phase.Upcoming, CountdownMath.remaining(day, instant, kolkata).phase)
        assertEquals(1L, CountdownMath.remaining(day, instant, kolkata).days)
    }

    @Test
    fun `a moment's time left does not depend on the zone it is viewed from`() = runTest {
        val zones = Arb.element(newYork, kolkata, auckland, ZoneId.of("UTC"), ZoneId.of("Pacific/Chatham"))
        val instants = Arb.long(1_700_000_000_000L..1_900_000_000_000L)
        val config = PropTestConfig(seed = 88L, iterations = 300)
        checkAll(config, instants, instants, zones, zones) { target, now, z1, z2 ->
            val at = CountdownWhen.At(target)
            val one = CountdownMath.remaining(at, now, z1)
            assertEquals(one, CountdownMath.remaining(at, now, z2))
            if (one.phase == Phase.Upcoming) {
                val total = ((one.days * 24 + one.hours) * 60 + one.minutes) * 60_000
                assertTrue(target - now - total in 0 until 60_000)
                assertTrue(one.ring in 0f..1f)
            }
        }
    }

    @Test
    fun `a time zone change while travelling moves floating dates, not moments`() {
        val countdowns = listOf(
            CountdownWhen.OnDay(LocalDate.of(2027, 1, 2)),
            CountdownWhen.At(millis("2027-01-02T00:00", kolkata)),
        )
        val now = millis("2027-01-01T20:00", kolkata) // 03:30 on January 2 in Auckland.
        val home = countdowns.map { CountdownMath.remaining(it, now, kolkata) }
        val away = countdowns.map { CountdownMath.remaining(it, now, auckland) }
        assertEquals(Phase.Upcoming, home[0].phase)
        assertEquals(Phase.Today, away[0].phase)
        assertEquals(home[1], away[1])
    }

    @Test
    fun `the list reads today first, then upcoming by when, then passed most recent first`() {
        val now = millis("2027-03-10T12:00", kolkata)
        val items = listOf(
            "passed long ago" to CountdownWhen.OnDay(LocalDate.of(2027, 1, 1)),
            "in a week" to CountdownWhen.OnDay(LocalDate.of(2027, 3, 17)),
            "today" to CountdownWhen.OnDay(LocalDate.of(2027, 3, 10)),
            "in an hour" to CountdownWhen.At(now + 3_600_000),
            "passed yesterday" to CountdownWhen.OnDay(LocalDate.of(2027, 3, 9)),
            "yearly tomorrow" to CountdownWhen.Yearly(3, 11, null),
            "also in a week" to CountdownWhen.OnDay(LocalDate.of(2027, 3, 17)),
        )
        val arranged = CountdownMath.arrange(items, { it.second }, { it.first }, now, kolkata).map { it.first.first }
        assertEquals(
            listOf(
                "today",
                "in an hour",
                "yearly tomorrow",
                "also in a week",
                "in a week",
                "passed yesterday",
                "passed long ago",
            ),
            arranged,
        )
    }
}
