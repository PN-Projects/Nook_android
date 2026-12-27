package nook.feature.location

import nook.core.protocol.location.LocationId
import nook.core.protocol.location.LocationMessage
import nook.core.protocol.location.ShareMode
import nook.core.protocol.location.SharePrecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The receiver's rules (acceptance test 5): latest wins, ended shares stay ended, expiry here, bounded memory. */
class PartnerShareTrackerTest {
    private var nanos = 0L
    private val tracker = PartnerShareTracker(0L)

    private fun id(n: Int) = LocationId.of(ByteArray(LocationId.SIZE) { n.toByte() })!!

    private fun update(share: Int, sequence: Long, remaining: Long = 60_000L, mode: ShareMode = ShareMode.Live) =
        LocationMessage.Update(
            share = id(share),
            sequence = sequence,
            mode = mode,
            precision = SharePrecision.Exact,
            remainingMillis = remaining,
            ageMillis = 0,
            windowSeconds = 5,
            latitudeE7 = 488_529_680 + sequence.toInt(),
            longitudeE7 = 23_499_020,
            accuracyMeters = 8,
            lowBattery = false,
        )

    private fun take(update: LocationMessage.Update, nowMillis: Long = 0L): Verdict {
        nanos += 1_000_000_000L // One second apart: well inside the rate.
        return tracker.onUpdate(update, nowMillis, nanos)
    }

    @Test
    fun replayedAndOlderSequencesAreIgnored() {
        assertEquals(Verdict.Accepted(started = true), take(update(1, 5)))
        assertEquals(Verdict.Refused(Refusal.OldSequence), take(update(1, 5)))
        assertEquals(Verdict.Refused(Refusal.OldSequence), take(update(1, 4)))
        assertEquals(Verdict.Accepted(started = false), take(update(1, 9)))
        assertEquals(9L, tracker.current!!.sequence)
    }

    @Test
    fun anEndedShareIsNeverRevived() {
        take(update(1, 1))
        assertTrue(tracker.stop(id(1)))
        assertNull(tracker.current)
        assertEquals(Verdict.Refused(Refusal.NotActive), take(update(1, 2)))
        assertNull(tracker.current)
    }

    @Test
    fun aNewShareReplacesTheOldOneWhichThenStaysEnded() {
        take(update(1, 1))
        assertEquals(Verdict.Accepted(started = true), take(update(2, 1)))
        assertEquals(Verdict.Refused(Refusal.NotActive), take(update(1, 2)))
        assertEquals(id(2), tracker.current!!.id)
    }

    @Test
    fun expiryHereWipesThePointAndTrail() {
        take(update(1, 1, remaining = 10_000L), nowMillis = 0L)
        assertFalse(tracker.expire(9_999L))
        assertTrue(tracker.expire(10_000L))
        assertNull(tracker.current)
        assertEquals(Verdict.Refused(Refusal.NotActive), take(update(1, 2), nowMillis = 10_001L))
    }

    @Test
    fun theTrailAndTheEndedIdsAreBounded() {
        for (sequence in 1..200L) take(update(1, sequence))
        assertEquals(PartnerShareTracker.TRAIL_CAPACITY, tracker.current!!.trail.size)
        assertEquals(488_529_680 + 200, tracker.current!!.trail.last().latitudeE7)
        for (n in 2..100) take(update(n, 1))
        // The oldest ids fall out of memory once more than ENDED_CAPACITY shares ended; that is the bound's price.
        assertEquals(Verdict.Refused(Refusal.NotActive), take(update(99, 2)))
    }

    @Test
    fun aFloodIsRateLimited() {
        var refused = 0
        for (sequence in 1..50L) {
            if (tracker.onUpdate(update(1, sequence), 0L, 0L) == Verdict.Refused(Refusal.RateLimited)) refused++
        }
        assertEquals(50 - PartnerShareTracker.BURST, refused)
    }

    @Test
    fun silenceShowsAfterOneMissedWindowButNeverForASnapshot() {
        take(update(1, 1), nowMillis = 0L)
        assertFalse(tracker.silent(5_000L + PartnerShareTracker.GRACE_MILLIS))
        assertTrue(tracker.silent(5_001L + PartnerShareTracker.GRACE_MILLIS))
        take(update(2, 1, mode = ShareMode.Once), nowMillis = 0L)
        assertFalse(tracker.silent(3_600_000L))
    }

    @Test
    fun theStringFormIsRedacted() {
        take(update(1, 1))
        assertFalse(tracker.current.toString().contains("48852"))
    }
}
