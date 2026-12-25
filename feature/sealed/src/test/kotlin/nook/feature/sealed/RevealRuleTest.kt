package nook.feature.sealed

import nook.core.protocol.sealed.RevealAt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

/** Reveal at the right instant in the receiver's time zone (M9B acceptance, ADR-089). */
class RevealRuleTest {
    private val newYearsEve = LocalDateTime.of(2026, 12, 31, 23, 59)
    private val theirTime = RevealAt.LocalMinute(RevealRule.localMinuteOf(newYearsEve))

    @Test
    fun `a local time opens at that wall-clock time in whichever zone the receiver is in`() {
        for (zone in listOf("Asia/Kolkata", "America/New_York", "Pacific/Kiritimati", "Pacific/Pago_Pago", "UTC")) {
            val id = ZoneId.of(zone)
            val opens = RevealRule.instant(theirTime, id)
            assertEquals(zone, ZonedDateTime.of(newYearsEve, id).toInstant().toEpochMilli(), opens)
        }
        // The same letter opens 10.5 hours apart in Kolkata and New York (winter).
        val kolkata = RevealRule.instant(theirTime, ZoneId.of("Asia/Kolkata"))
        val newYork = RevealRule.instant(theirTime, ZoneId.of("America/New_York"))
        assertEquals(10L * HOUR + 30 * MINUTE, newYork - kolkata)
    }

    @Test
    fun `a moment opens at the same instant everywhere`() {
        val at = RevealAt.Moment(1_798_761_540_000L)
        for (zone in ZoneId.getAvailableZoneIds().take(50)) {
            assertEquals(at.epochMillis, RevealRule.instant(at, ZoneId.of(zone)))
        }
    }

    @Test
    fun `daylight saving gaps move forward and repeated hours open at the first`() {
        val newYork = ZoneId.of("America/New_York")
        // 2026-03-08 02:30 does not exist in New York: it opens at 03:30 EDT, the gap's length later.
        val gap = RevealAt.LocalMinute(RevealRule.localMinuteOf(LocalDateTime.of(2026, 3, 8, 2, 30)))
        val expected = ZonedDateTime.of(LocalDateTime.of(2026, 3, 8, 3, 30), newYork).toInstant().toEpochMilli()
        assertEquals(expected, RevealRule.instant(gap, newYork))
        // 2026-11-01 01:30 happens twice: the first (EDT, UTC-4) counts.
        val twice = RevealAt.LocalMinute(RevealRule.localMinuteOf(LocalDateTime.of(2026, 11, 1, 1, 30)))
        assertEquals(1_793_511_000_000L, RevealRule.instant(twice, newYork))
    }

    @Test
    fun `changing the zone east after arrival never opens a letter earlier`() {
        val home = ZoneId.of("America/Los_Angeles")
        val pinned = RevealRule.instant(theirTime, home)
        // Setting the phone to UTC+14 would bring it forward by a day; the pin holds it.
        assertEquals(pinned, RevealRule.due(theirTime, ZoneId.of("Pacific/Kiritimati"), pinned))
        // Travelling west still opens it at the later local time.
        val west = ZoneId.of("Pacific/Honolulu")
        assertEquals(RevealRule.instant(theirTime, west), RevealRule.due(theirTime, west, pinned))
        assertTrue(RevealRule.instant(theirTime, west) > pinned)
    }

    @Test
    fun `the send window accepts the future and refuses the past and the far future`() {
        val now = 1_767_225_600_000L
        assertTrue(SendWindow.accepts(RevealAt.Moment(now + MINUTE), now))
        assertFalse(SendWindow.accepts(RevealAt.Moment(now), now))
        assertFalse(SendWindow.accepts(RevealAt.Moment(now + SendWindow.MAX_AHEAD_MILLIS + 1), now))
        // A local time that has passed here may still be ahead in the far west (UTC-12).
        val elevenHoursAgo = RevealAt.LocalMinute((now - 11 * HOUR) / MINUTE)
        assertTrue(SendWindow.accepts(elevenHoursAgo, now))
        val thirteenHoursAgo = RevealAt.LocalMinute((now - 13 * HOUR) / MINUTE)
        assertFalse(SendWindow.accepts(thirteenHoursAgo, now))
        assertFalse(SendWindow.accepts(RevealAt.LocalMinute(Long.MAX_VALUE), now))
    }

    private companion object {
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
    }
}
