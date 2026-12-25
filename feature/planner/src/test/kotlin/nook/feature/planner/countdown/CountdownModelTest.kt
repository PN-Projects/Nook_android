package nook.feature.planner.countdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/** Bounds and checks of a countdown, and the editor's draft (ADR-088). */
class CountdownModelTest {
    private val day = CountdownWhen.OnDay(LocalDate.of(2027, 3, 3))

    private fun problem(title: String, whenever: CountdownWhen = day, zone: ZoneId? = null): CountdownProblem? =
        (Countdown.of(title, whenever, zone) as? CountdownCheck.Invalid)?.problem

    @Test
    fun `titles are trimmed and bounded in characters and bytes`() {
        assertEquals("Visit", ((Countdown.of("  Visit \t", day)) as CountdownCheck.Valid).countdown.title)
        assertEquals(null, problem("a".repeat(CountdownLimits.MAX_TITLE_CHARS)))
        assertEquals(CountdownProblem.TitleTooLong, problem("a".repeat(CountdownLimits.MAX_TITLE_CHARS + 1)))
        // Sixty emoji are sixty characters (120 UTF-16 units, 240 bytes): allowed; one more is not.
        assertEquals(null, problem("😀".repeat(CountdownLimits.MAX_TITLE_CHARS)))
        assertEquals(CountdownProblem.TitleTooLong, problem("😀".repeat(CountdownLimits.MAX_TITLE_CHARS + 1)))
        assertEquals(CountdownProblem.TitleEmpty, problem(""))
        assertEquals(CountdownProblem.TitleEmpty, problem("   "))
    }

    @Test
    fun `titles refuse control characters, direction overrides and lone surrogates`() {
        assertEquals(CountdownProblem.TitleCharacters, problem("a\nb"))
        assertEquals(CountdownProblem.TitleCharacters, problem("a\u0000b"))
        assertEquals(CountdownProblem.TitleCharacters, problem("evil\u202Etxt"))
        assertEquals(CountdownProblem.TitleCharacters, problem("a\u2066b"))
        assertEquals(CountdownProblem.TitleCharacters, problem("a\uD83Db"))
        // Joined emoji (zero-width joiner, variation selector) are ordinary titles.
        assertEquals(null, problem("👩‍❤️‍👨 anniversary"))
    }

    @Test
    fun `dates outside 1900 to 2200 and impossible days are refused`() {
        assertEquals(CountdownProblem.DateRange, problem("a", CountdownWhen.OnDay(LocalDate.of(1899, 12, 31))))
        assertEquals(CountdownProblem.DateRange, problem("a", CountdownWhen.OnDay(LocalDate.of(2201, 1, 1))))
        assertEquals(null, problem("a", CountdownWhen.OnDay(LocalDate.of(2200, 12, 31))))
        assertEquals(CountdownProblem.DateRange, problem("a", CountdownWhen.At(Long.MIN_VALUE)))
        assertEquals(CountdownProblem.DateRange, problem("a", CountdownWhen.At(Long.MAX_VALUE)))
        assertEquals(CountdownProblem.DateRange, problem("a", CountdownWhen.Yearly(2, 30, null)))
        assertEquals(CountdownProblem.DateRange, problem("a", CountdownWhen.Yearly(13, 1, null)))
        assertEquals(CountdownProblem.DateRange, problem("a", CountdownWhen.Yearly(0, 1, null)))
        // February 29 is a yearly date, but its first year must have had one.
        assertEquals(null, problem("a", CountdownWhen.Yearly(2, 29, null)))
        assertEquals(null, problem("a", CountdownWhen.Yearly(2, 29, 2024)))
        assertEquals(CountdownProblem.DateRange, problem("a", CountdownWhen.Yearly(2, 29, 2023)))
        assertEquals(CountdownProblem.DateRange, problem("a", CountdownWhen.Yearly(3, 1, 1899)))
    }

    @Test
    fun `only a moment may carry a zone`() {
        val zone = ZoneId.of("Asia/Kolkata")
        assertEquals(null, problem("a", CountdownWhen.At(0L), zone))
        assertEquals(CountdownProblem.ZoneNotAllowed, problem("a", day, zone))
        assertEquals(CountdownProblem.ZoneNotAllowed, problem("a", CountdownWhen.Yearly(1, 1, null), zone))
    }

    @Test
    fun `a countdown never prints its title`() {
        val countdown = (Countdown.of("Secret trip", day) as CountdownCheck.Valid).countdown
        assertTrue("Secret" !in countdown.toString())
    }

    @Test
    fun `a draft round-trips each kind and resolves a skipped local time forward`() {
        val newYork = ZoneId.of("America/New_York")
        val now = LocalDateTime.parse("2027-03-01T09:00").atZone(newYork).toInstant().toEpochMilli()
        val fresh = CountdownDraft.from(null, now, newYork)
        assertTrue(fresh.allDay && !fresh.yearly && !fresh.shareZone)
        assertEquals(LocalDate.of(2027, 3, 2), fresh.date)
        // 02:30 on 2027-03-14 does not exist in New York; it becomes 03:30 daylight time.
        val gap = fresh.copy(allDay = false, epochDay = LocalDate.of(2027, 3, 14).toEpochDay(), minuteOfDay = 150)
        val moment = (gap.toCountdown("Gap", newYork) as CountdownCheck.Valid).countdown
        val at = (moment.whenever as CountdownWhen.At).epochMillis
        assertEquals(LocalDateTime.parse("2027-03-14T03:30").atZone(newYork).toInstant().toEpochMilli(), at)
        // Each kind comes back as it was set.
        for (countdown in listOf(
            moment,
            (Countdown.of("Day", day) as CountdownCheck.Valid).countdown,
            (Countdown.of("Leap", CountdownWhen.Yearly(2, 29, 2024)) as CountdownCheck.Valid).countdown,
            (Countdown.of("Leap", CountdownWhen.Yearly(2, 29, null)) as CountdownCheck.Valid).countdown,
            (Countdown.of("Mine", CountdownWhen.At(at), newYork) as CountdownCheck.Valid).countdown,
        )) {
            val draft = CountdownDraft.from(countdown, now, newYork)
            assertEquals(countdown, (draft.toCountdown(countdown.title, newYork) as CountdownCheck.Valid).countdown)
        }
        // Another person's zone is not kept on an edit unless this person turns the switch on.
        val theirs = (Countdown.of("Theirs", CountdownWhen.At(at), ZoneId.of("Asia/Kolkata")) as CountdownCheck.Valid)
        val edited = CountdownDraft.from(theirs.countdown, now, newYork)
        assertEquals(false, edited.shareZone)
        assertEquals(null, (edited.toCountdown("Theirs", newYork) as CountdownCheck.Valid).countdown.zone)
    }
}
