package nook.feature.call.mode

import nook.feature.call.remainingParts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/** ADR-096: when a Sleep timer ends, including "until morning" across midnight and daylight-saving changes. */
class SleepTimerTest {
    private val utc = ZoneOffset.UTC
    private val berlin = ZoneId.of("Europe/Berlin")
    private val minute = 60_000L
    private val hour = 60 * minute

    private fun at(text: String, zone: ZoneId) = LocalDateTime.parse(text).atZone(zone).toInstant()

    @Test
    fun fixedLengthsStartFromNowOnTheBootClock() {
        val wall = at("2026-12-25T22:00", utc)
        assertNull(SleepTimer.endsAt(SleepTimerOption.Off, 500, wall, utc))
        assertEquals(500 + 30 * minute, SleepTimer.endsAt(SleepTimerOption.Minutes30, 500, wall, utc))
        assertEquals(500 + hour, SleepTimer.endsAt(SleepTimerOption.Hour1, 500, wall, utc))
        assertEquals(500 + 2 * hour, SleepTimer.endsAt(SleepTimerOption.Hours2, 500, wall, utc))
    }

    @Test
    fun untilMorningIsTheNextSevenOClock() {
        assertEquals(8 * hour, SleepTimer.untilMorning(at("2026-12-25T23:00", utc), utc))
        assertEquals(hour, SleepTimer.untilMorning(at("2026-12-26T06:00", utc), utc))
        // Exactly seven: the next morning, not now.
        assertEquals(24 * hour, SleepTimer.untilMorning(at("2026-12-26T07:00", utc), utc))
        assertEquals(8 * hour, SleepTimer.endsAt(SleepTimerOption.UntilMorning, 0, at("2026-12-25T23:00", utc), utc))
    }

    @Test
    fun untilMorningIsCappedAtTheCallLimitAndNeverUnderAMinute() {
        val morning = SleepTimerOption.UntilMorning
        assertEquals(SleepTimer.MAX_MILLIS, SleepTimer.endsAt(morning, 0, at("2026-12-26T07:00", utc), utc))
        assertEquals(minute, SleepTimer.endsAt(morning, 0, at("2026-12-26T06:59:59", utc), utc))
    }

    @Test
    fun untilMorningCountsRealTimeAcrossDaylightSaving() {
        // Spring forward (02:00 to 03:00 on 29 March 2026): from 01:00 to 07:00 is five real hours.
        assertEquals(5 * hour, SleepTimer.untilMorning(at("2026-03-29T01:00", berlin), berlin))
        // Fall back (03:00 to 02:00 on 25 October 2026): seven real hours.
        assertEquals(7 * hour, SleepTimer.untilMorning(at("2026-10-25T01:00", berlin), berlin))
    }

    @Test
    fun dueAndRemainingFollowTheBootClock() {
        val timed = CallModeState.Running(CallMode.Sleep, SleepTimerOption.Hour1, sleepEndsAtMillis = 1_000)
        assertFalse(SleepTimer.due(timed, 999))
        assertTrue(SleepTimer.due(timed, 1_000))
        assertEquals(1L, SleepTimer.remaining(timed, 999))
        assertEquals(0L, SleepTimer.remaining(timed, 5_000))
        val untimed = CallModeState.Running(CallMode.Sleep)
        assertFalse(SleepTimer.due(untimed, Long.MAX_VALUE))
        assertNull(SleepTimer.remaining(untimed, 0))
        assertFalse(SleepTimer.due(CallModeState.Idle, Long.MAX_VALUE))
    }

    @Test
    fun theRemainingTimeIsRoundedUpToWholeMinutes() {
        assertEquals(0L to 1L, remainingParts(0))
        assertEquals(0L to 1L, remainingParts(1))
        assertEquals(0L to 1L, remainingParts(minute))
        assertEquals(0L to 2L, remainingParts(minute + 1))
        assertEquals(1L to 0L, remainingParts(hour))
        assertEquals(1L to 5L, remainingParts(hour + 4 * minute + 1))
        assertEquals(0L to 1L, remainingParts(-5))
    }
}
