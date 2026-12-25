package nook.feature.together.skies

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.skies.SkyShare
import nook.core.protocol.skies.SleepWindow
import nook.core.testing.SchedulerClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant
import java.time.ZoneId

/** The card's state (FR-LD-1, FR-LD-2, ADR-092), the sleep-hours row and the minute clock. */
@OptIn(ExperimentalCoroutinesApi::class)
class SkiesModelTest {
    private val newYork = ZoneId.of("America/New_York")
    private val night = SleepWindow(23 * 60, 7 * 60)

    @Test
    fun `the time difference follows both zones' offsets at the moment`() {
        val winter = Instant.parse("2026-01-15T12:00:00Z")
        val summer = Instant.parse("2026-07-15T12:00:00Z")
        assertEquals(630, SkiesModel.differenceMinutes(winter, newYork, ZoneId.of("Asia/Kolkata")))
        assertEquals(570, SkiesModel.differenceMinutes(summer, newYork, ZoneId.of("Asia/Kolkata")))
        assertEquals(-570, SkiesModel.differenceMinutes(summer, ZoneId.of("Asia/Kolkata"), newYork))
        assertEquals(345, SkiesModel.differenceMinutes(winter, ZoneId.of("UTC"), ZoneId.of("Asia/Kathmandu")))
        assertEquals(0, SkiesModel.differenceMinutes(winter, newYork, newYork))
    }

    @Test
    fun `without the partner's zone their half is not shown and no guess is made`() {
        val now = Instant.parse("2026-06-01T12:00:00Z")
        val alone = SkiesModel.build(now, newYork, night, partner = null, sharingMine = true, paused = false)
        assertNull(alone.partner)
        assertNull(alone.differenceMinutes)
        assertEquals(GoodTime.NeedPartner, alone.goodTime)
        // A zone this phone does not know reads as not shared.
        val unknown = SkiesModel.build(now, newYork, night, SkyShare("Mars/Olympus", night), true, false)
        assertNull(unknown.partner)
        assertEquals(GoodTime.NeedPartner, unknown.goodTime)
        // Zone without sleep hours: their sky, but still no good time.
        val zoneOnly = SkiesModel.build(now, newYork, night, SkyShare("Asia/Kolkata", null), true, false)
        assertEquals(570, zoneOnly.differenceMinutes)
        assertEquals(GoodTime.NeedPartner, zoneOnly.goodTime)
    }

    @Test
    fun `without my own sleep hours the card asks for them`() {
        val now = Instant.parse("2026-06-01T12:00:00Z")
        val ui = SkiesModel.build(now, newYork, null, SkyShare("Asia/Kolkata", night), true, false)
        assertEquals(GoodTime.NeedMine, ui.goodTime)
    }

    @Test
    fun `a good time is now while both are awake and later otherwise`() {
        val partner = SkyShare("Asia/Kolkata", SleepWindow(23 * 60 + 30, 7 * 60 + 30))
        // 08:00 in New York, 17:30 in Kolkata: both awake until 18:00Z.
        val morning = SkiesModel.build(Instant.parse("2026-06-01T12:00:00Z"), newYork, night, partner, true, false)
        assertEquals(GoodTime.Now(Instant.parse("2026-06-01T18:00:00Z")), morning.goodTime)
        // 19:00 in New York, 04:30 in Kolkata: next at 02:00Z (22:00 in New York) for an hour.
        val evening = SkiesModel.build(Instant.parse("2026-06-01T23:00:00Z"), newYork, night, partner, true, false)
        assertEquals(
            GoodTime.Later(Instant.parse("2026-06-02T02:00:00Z"), Instant.parse("2026-06-02T03:00:00Z")),
            evening.goodTime,
        )
        // Exactly opposite hours: none.
        val opposite = SkyShare("America/New_York", SleepWindow(7 * 60, 23 * 60))
        val none = SkiesModel.build(Instant.parse("2026-06-01T12:00:00Z"), newYork, night, opposite, true, false)
        assertEquals(GoodTime.None, none.goodTime)
    }

    @Test
    fun `each half reads its own wall clock`() {
        val now = Instant.parse("2026-06-01T23:30:00Z")
        val ui = SkiesModel.build(now, newYork, null, SkyShare("Asia/Tokyo", null), true, false)
        assertEquals(19 * 60 + 30, ui.mine.minuteOfDay)
        val partner = checkNotNull(ui.partner)
        assertEquals(8 * 60 + 30, partner.minuteOfDay)
        assertEquals(ui.mine.epochDay + 1, partner.epochDay)
    }

    @Test
    fun `sleep hours are stored as two minutes and anything else reads as not set`() = runTest {
        assertEquals(night, SleepHours.parse(SleepHours.format(night)))
        listOf("", "none", "-", "1380", "1380-", "-420", "1380-1380", "1440-0", "a-b", "1-2-3", "9".repeat(40))
            .forEach { assertNull(it, SleepHours.parse(it)) }
        val unlocked = MutableStateFlow(true)
        val hours = SleepHours(MemorySleepRow(), unlocked, backgroundScope)
        runCurrent()
        assertEquals(SleepState.Known(null), hours.state.value)
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            (hours.save(SleepWindow(60, 60)) as Outcome.Failure).error.code,
        )
        hours.save(night)
        assertEquals(SleepState.Known(night), hours.state.value)
        unlocked.value = false
        runCurrent()
        assertEquals(SleepState.Unknown, hours.state.value)
        unlocked.value = true
        runCurrent()
        assertEquals(SleepState.Known(night), hours.state.value)
        hours.save(null)
        assertEquals(SleepState.Known(null), hours.state.value)
    }

    @Test
    fun `the clock ticks at once and then on each minute boundary`() = runTest {
        val start = Instant.parse("2026-06-01T12:00:12.345Z").toEpochMilli()
        val clock = SchedulerClock(testScheduler, wallStartMillis = start)
        val ticks = minuteTicks(clock).take(3).toList()
        assertEquals(
            listOf("2026-06-01T12:00:12.345Z", "2026-06-01T12:01:00Z", "2026-06-01T12:02:00Z").map(Instant::parse),
            ticks,
        )
    }
}
