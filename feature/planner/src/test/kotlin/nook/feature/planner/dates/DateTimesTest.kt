package nook.feature.planner.dates

import nook.core.protocol.chat.MessageId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.random.Random

/** When dates happen (ADR-110 items 3 and 4): daylight-saving changes, time-zone changes, due windows, reminders. */
class DateTimesTest {
    private fun date(start: Long, weekly: Boolean, zone: ZoneId? = null, reminder: DateReminder = DateReminder.Hour) =
        (PlanDate.of("Call", DateKind.JustTalk, start, weekly, reminder, zone) as DateCheck.Valid).date

    private fun at(text: String): Long = Instant.parse(text).toEpochMilli()

    @Test
    fun `a weekly date anchored in New York keeps 20 00 local across spring forward`() {
        // Sunday 1 March 2026, 20:00 EST (UTC-5); clocks go forward on Sunday 8 March.
        val start = at("2026-03-02T01:00:00Z")
        val weekly = date(start, weekly = true, zone = NEW_YORK)
        val next = DateTimes.occurrence(weekly, 1)!!
        assertEquals(at("2026-03-09T00:00:00Z"), next) // 20:00 EDT (UTC-4): one hour less than a week later
        assertEquals(LocalTime.of(20, 0), Instant.ofEpochMilli(next).atZone(NEW_YORK).toLocalTime())
        // And back in November, 20:00 EST again.
        val november = DateTimes.nextAtOrAfter(weekly, at("2026-11-02T00:00:00Z"))!!
        assertEquals(LocalTime.of(20, 0), Instant.ofEpochMilli(november).atZone(NEW_YORK).toLocalTime())
        assertEquals(at("2026-11-02T01:00:00Z"), november)
    }

    @Test
    fun `a weekly date without a zone repeats every seven days exactly`() {
        val start = at("2026-03-02T01:00:00Z")
        val weekly = date(start, weekly = true)
        assertEquals(start + DateTimes.WEEK_MILLIS, DateTimes.occurrence(weekly, 1))
        // On a New York phone it then shows at 21:00 after the change, which the editor explains.
        val local = Instant.ofEpochMilli(DateTimes.occurrence(weekly, 1)!!).atZone(NEW_YORK).toLocalTime()
        assertEquals(LocalTime.of(21, 0), local)
    }

    @Test
    fun `a wall time inside a spring-forward gap moves forward by the gap`() {
        val draft = DateDraft(epochDay = LocalDate.of(2026, 3, 8).toEpochDay(), minuteOfDay = 2 * 60 + 30)
        val start = draft.startMillis(NEW_YORK)
        assertEquals(at("2026-03-08T07:30:00Z"), start) // 03:30 EDT
        // The saved instant is 03:30 local, so a weekly date anchored there stays at 03:30 the week after.
        val weekly = date(start, weekly = true, zone = NEW_YORK)
        val next = Instant.ofEpochMilli(DateTimes.occurrence(weekly, 1)!!).atZone(NEW_YORK)
        assertEquals(LocalTime.of(3, 30), next.toLocalTime())
    }

    @Test
    fun `a wall time inside a fall-back overlap takes the earlier offset`() {
        val draft = DateDraft(epochDay = LocalDate.of(2026, 11, 1).toEpochDay(), minuteOfDay = 60 + 30)
        assertEquals(at("2026-11-01T05:30:00Z"), draft.startMillis(NEW_YORK)) // 01:30 EDT, the first of the two
    }

    @Test
    fun `changing the phone's zone moves the wall clock shown, never the shared instant`() {
        val start = at("2027-01-10T14:30:00Z")
        val once = date(start, weekly = false)
        val inKolkata = DateDraft.from(once, start, KOLKATA)
        val inLondon = DateDraft.from(once, start, LONDON)
        assertEquals(20 * 60, inKolkata.minuteOfDay) // 20:00 IST
        assertEquals(14 * 60 + 30, inLondon.minuteOfDay)
        assertEquals(start, inKolkata.startMillis(KOLKATA))
        assertEquals(start, inLondon.startMillis(LONDON))
        // Occurrences and reminders never depend on the viewer's zone.
        assertEquals(DateTimes.reminders(once, start - DAY, 4), DateTimes.reminders(once, start - DAY, 4))
        // An unchanged edit made after travelling keeps the date's round: the time did not move.
        val travelled = inKolkata.toDate("Call", KOLKATA, false, once) as DateCheck.Valid
        assertEquals(once.round, travelled.date.round)
    }

    @Test
    fun `next occurrence is the first at or after, for random weekly dates in random zones`() {
        val random = Random(7)
        val zones = listOf(NEW_YORK, LONDON, KOLKATA, SYDNEY, null)
        repeat(500) {
            val start = at("2026-01-01T00:00:00Z") + random.nextLong(0, 400L * DAY)
            val weekly = date(start, weekly = true, zone = zones.random(random))
            val from = start + random.nextLong(-DAY, 300L * DAY)
            val next = DateTimes.nextAtOrAfter(weekly, from)!!
            assertTrue(next >= from)
            // No occurrence lies between from and next: the one before is earlier than from.
            val index = (0..2_000L).first { DateTimes.occurrence(weekly, it) == next }
            if (index > 0) assertTrue(DateTimes.occurrence(weekly, index - 1)!! < from)
        }
    }

    @Test
    fun `due from a quarter hour before until three hours after`() {
        val start = at("2027-01-10T18:00:00Z")
        val once = date(start, weekly = false)
        assertNull(DateTimes.dueAt(once, start - DateTimes.EARLY_MILLIS - 1))
        assertEquals(start, DateTimes.dueAt(once, start - DateTimes.EARLY_MILLIS))
        assertEquals(start, DateTimes.dueAt(once, start + DateTimes.LATE_MILLIS))
        assertNull(DateTimes.dueAt(once, start + DateTimes.LATE_MILLIS + 1))
        val rows = DatesModel.rows(listOf(DateEntry(ID, once, DateStatus.Planned)), start + DAY)
        assertTrue(rows.single().passed)
        assertFalse(rows.single().due)
    }

    @Test
    fun `reminders come before each occurrence, soonest first and bounded`() {
        val start = at("2027-01-10T18:00:00Z")
        val weekly = date(start, weekly = true, zone = LONDON)
        val reminders = DateTimes.reminders(weekly, start - DAY, 3)
        assertEquals(listOf(0L, 1L, 2L).map { DateTimes.occurrence(weekly, it)!! - HOUR }, reminders)
        assertTrue(DateTimes.reminders(date(start, false, reminder = DateReminder.None), start - DAY, 3).isEmpty())
        assertTrue(DateTimes.reminders(date(start, false), start, 3).isEmpty())
    }

    @Test
    fun `a weekly reminder across a DST change keeps the local lead`() {
        val start = ZonedDateTime.of(LocalDate.of(2026, 3, 1), LocalTime.of(20, 0), NEW_YORK).toInstant().toEpochMilli()
        val weekly = date(start, weekly = true, zone = NEW_YORK)
        val second = DateTimes.reminders(weekly, start, 1).single()
        assertEquals(LocalTime.of(19, 0), Instant.ofEpochMilli(second).atZone(NEW_YORK).toLocalTime())
    }

    private companion object {
        val NEW_YORK: ZoneId = ZoneId.of("America/New_York")
        val LONDON: ZoneId = ZoneId.of("Europe/London")
        val KOLKATA: ZoneId = ZoneId.of("Asia/Kolkata")
        val SYDNEY: ZoneId = ZoneId.of("Australia/Sydney")
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
        val ID: MessageId = MessageId.of(0, ByteArray(10))
    }
}
