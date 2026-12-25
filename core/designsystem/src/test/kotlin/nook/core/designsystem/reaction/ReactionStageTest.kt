package nook.core.designsystem.reaction

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-090: the floating reactions are bounded, cheap per event, throttled for haptics and speech. */
class ReactionStageTest {

    @Test
    fun aFloodOfTenThousandNeverShowsMoreThanTheCapAndCostsConstantWorkEach() {
        val stage = ReactionStage()
        var now = 0L
        var maxSeen = 0
        repeat(FLOOD) { index ->
            stage.add(code = index % CODES + 1, mine = index % 2 == 0, positionPercent = index % 101, nowNanos = now)
            maxSeen = maxOf(maxSeen, stage.size)
            assertTrue("never above the cap", stage.size <= ReactionStage.MAX_ON_SCREEN)
            now += MICROS_100
        }
        assertEquals(ReactionStage.MAX_ON_SCREEN, maxSeen)
        // One append per reaction and at most one drop: amortised O(1), whatever the flood.
        assertTrue("work ${stage.work} is O(1) per reaction", stage.work <= 2L * FLOOD)
        // A frame touches at most the cap, never the flood.
        val before = stage.work
        stage.prune(now)
        assertTrue(stage.work - before <= ReactionStage.MAX_ON_SCREEN)
    }

    @Test
    fun aFullStageDropsItsOldestFirst() {
        val stage = ReactionStage(capacity = 3)
        repeat(5) { stage.add(code = it + 1, mine = false, positionPercent = 50, nowNanos = it.toLong()) }
        assertEquals(listOf(3, 4, 5), stage.snapshot().map { it.code })
    }

    @Test
    fun finishedReactionsLeaveAndLiveWithinTheirDuration() {
        val stage = ReactionStage()
        repeat(ReactionStage.MAX_ON_SCREEN) { stage.add(1, mine = false, positionPercent = 0, nowNanos = 0) }
        stage.snapshot().forEach { sprite ->
            assertTrue(sprite.durationMillis in ReactionStage.MIN_DURATION_MILLIS..ReactionStage.MAX_DURATION_MILLIS)
            assertTrue("chosen across the middle", sprite.position in 0.15f..0.85f)
            assertTrue(sprite.phase in 0f..1f)
        }
        assertFalse(stage.prune(ReactionStage.MIN_DURATION_MILLIS * MILLI - 1))
        assertTrue(stage.prune(ReactionStage.MAX_DURATION_MILLIS * MILLI))
        assertEquals(0, stage.size)
    }

    @Test
    fun theSendersPositionIsKept() {
        val stage = ReactionStage()
        stage.add(1, mine = false, positionPercent = 25, nowNanos = 0)
        stage.add(1, mine = false, positionPercent = 100, nowNanos = 0)
        assertEquals(listOf(0.25f, 1f), stage.snapshot().map { it.position })
    }

    @Test
    fun hapticsAndAnnouncementsAreForThePartnerAndThrottled() {
        val stage = ReactionStage()
        assertEquals("my own tap is its own feedback", ReactionCue(false, false), stage.add(1, true, 50, 0))
        assertEquals(ReactionCue(haptic = true, announce = true), stage.add(1, false, 50, 0))
        assertEquals(ReactionCue(haptic = false, announce = false), stage.add(1, false, 50, MILLI))
        val afterHapticGap = ReactionStage.HAPTIC_GAP_MILLIS * MILLI
        assertEquals(ReactionCue(haptic = true, announce = false), stage.add(1, false, 50, afterHapticGap))
        val afterAnnounceGap = ReactionStage.ANNOUNCE_GAP_MILLIS * MILLI
        assertEquals(ReactionCue(haptic = true, announce = true), stage.add(1, false, 50, afterAnnounceGap))
    }

    @Test
    fun aFloodRingsAtMostFourHapticsAndOneAnnouncementASecond() {
        val stage = ReactionStage()
        var haptics = 0
        var announcements = 0
        repeat(FLOOD) { index ->
            // Ten thousand over ten seconds.
            val cue = stage.add(1, mine = false, positionPercent = 50, nowNanos = index * MILLI)
            if (cue.haptic) haptics++
            if (cue.announce) announcements++
        }
        assertTrue("$haptics haptics", haptics <= 10 * 4 + 1)
        assertTrue("$announcements announcements", announcements <= 10 / 2 + 1)
    }

    private companion object {
        const val FLOOD = 10_000
        const val CODES = 6
        const val MILLI = 1_000_000L
        const val MICROS_100 = 100_000L
    }
}
