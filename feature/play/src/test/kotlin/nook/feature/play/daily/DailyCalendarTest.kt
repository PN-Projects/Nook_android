package nook.feature.play.daily

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

/** What "a day" is (ADR-095 item 3): local dates, zone differences, midnight and daylight-saving edges, the window. */
class DailyCalendarTest {
    private fun millis(text: String): Long = ZonedDateTime.parse(text).toInstant().toEpochMilli()

    private fun day(text: String): Int = LocalDate.parse(text).toEpochDay().toInt()

    @Test
    fun `today is the local date of the wall clock in the current zone`() {
        val instant = millis("2026-12-25T23:30:00Z")
        assertEquals(day("2026-12-25"), DailyCalendar.today(instant, ZoneId.of("UTC")))
        // The same instant is already tomorrow in Kolkata and still the 25th in Los Angeles.
        assertEquals(day("2026-12-26"), DailyCalendar.today(instant, ZoneId.of("Asia/Kolkata")))
        assertEquals(day("2026-12-25"), DailyCalendar.today(instant, ZoneId.of("America/Los_Angeles")))
    }

    @Test
    fun `midnight belongs to the new day and the last millisecond to the old one`() {
        val zone = ZoneId.of("Europe/Berlin")
        assertEquals(day("2026-12-26"), DailyCalendar.today(millis("2026-12-26T00:00:00+01:00[Europe/Berlin]"), zone))
        assertEquals(day("2026-12-25"), DailyCalendar.today(millis("2026-12-25T23:59:59.999+01:00"), zone))
    }

    @Test
    fun `daylight-saving days are still one date each`() {
        val zone = ZoneId.of("America/New_York")
        // 2026-03-08 has 23 hours there: 00:30 and 23:30 local are the same date.
        assertEquals(day("2026-03-08"), DailyCalendar.today(millis("2026-03-08T00:30:00-05:00"), zone))
        assertEquals(day("2026-03-08"), DailyCalendar.today(millis("2026-03-08T23:30:00-04:00"), zone))
        // 2026-11-01 has 25 hours: both 01:30s are November 1st.
        assertEquals(day("2026-11-01"), DailyCalendar.today(millis("2026-11-01T01:30:00-04:00"), zone))
        assertEquals(day("2026-11-01"), DailyCalendar.today(millis("2026-11-01T01:30:00-05:00"), zone))
    }

    @Test
    fun `the widest zone gap still leaves a shared window for every date`() {
        // Kiritimati (UTC+14) and Baker Island time (UTC-12) are 26 hours apart: up to two dates apart.
        val east = ZoneId.of("Pacific/Kiritimati")
        val west = ZoneId.of("Etc/GMT+12")
        val target = day("2026-12-25")
        var both = 0L
        var t = millis("2026-12-23T00:00:00Z")
        while (t < millis("2026-12-29T00:00:00Z")) {
            val e = requireNotNull(DailyCalendar.today(t, east))
            val w = requireNotNull(DailyCalendar.today(t, west))
            assertTrue(e - w in 0..DailyCalendar.AHEAD_DAYS)
            if (DailyCalendar.answerable(target, e) && DailyCalendar.answerable(target, w)) both += STEP
            t += STEP
        }
        assertTrue("shared window ${both / HOUR} h", both >= 22 * HOUR)
    }

    @Test
    fun `only today and yesterday are answerable`() {
        val today = day("2026-12-25")
        assertTrue(DailyCalendar.answerable(today, today))
        assertTrue(DailyCalendar.answerable(today - 1, today))
        assertFalse(DailyCalendar.answerable(today - 2, today))
        assertFalse(DailyCalendar.answerable(today + 1, today))
    }

    @Test
    fun `sixty days are kept, a partner's tomorrow is kept, older days expire`() {
        val today = day("2026-12-25")
        assertTrue(DailyCalendar.kept(today - DailyCalendar.KEEP_DAYS, today))
        assertFalse(DailyCalendar.expired(today - DailyCalendar.KEEP_DAYS, today))
        assertTrue(DailyCalendar.expired(today - DailyCalendar.KEEP_DAYS - 1, today))
        assertTrue(DailyCalendar.kept(today + 2, today))
        assertFalse(DailyCalendar.kept(today + 3, today))
    }

    @Test
    fun `a clock outside the supported years gives no day`() {
        assertNull(DailyCalendar.today(millis("2019-12-31T12:00:00Z"), ZoneId.of("UTC")))
        assertNull(DailyCalendar.today(Long.MAX_VALUE, ZoneId.of("UTC")))
        assertEquals(DailyCalendar.FIRST_DAY, DailyCalendar.today(millis("2020-01-01T00:00:00Z"), ZoneId.of("UTC")))
    }

    @Test
    fun `answers are trimmed and checked`() {
        assertEquals(AnswerCheck.Valid("Pancakes"), DailyAnswer.check("  Pancakes \n"))
        assertEquals(AnswerCheck.Valid("Two\nlines"), DailyAnswer.check("Two\nlines"))
        assertEquals(AnswerCheck.Empty, DailyAnswer.check(" \n "))
        assertEquals(AnswerCheck.TooLong, DailyAnswer.check("x".repeat(DailyAnswer.MAX_CHARS + 1)))
        assertEquals(AnswerCheck.TooLong, DailyAnswer.check("a\n".repeat(DailyAnswer.MAX_LINES) + "a"))
        assertTrue(DailyAnswer.check("\uD83D\uDE00".repeat(DailyAnswer.MAX_CHARS)) is AnswerCheck.Valid)
        assertEquals(AnswerCheck.Characters, DailyAnswer.check("tab\there"))
        assertEquals(AnswerCheck.Characters, DailyAnswer.check("flip \u202E this"))
        assertEquals(AnswerCheck.Characters, DailyAnswer.check("lone \uD800"))
        assertFalse(DailyAnswer.isCanonical(" padded"))
        assertTrue(DailyAnswer.isCanonical("fine"))
    }

    private companion object {
        const val HOUR = 3_600_000L
        const val STEP = 15 * 60_000L
    }
}
