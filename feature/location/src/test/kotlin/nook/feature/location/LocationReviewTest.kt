package nook.feature.location

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.location.GeoPoint
import nook.core.protocol.location.LocationId
import nook.core.protocol.location.LocationMessage
import nook.core.protocol.location.SharePrecision
import nook.core.protocol.location.StopReason
import nook.core.storage.db.SystemLines
import nook.core.storage.location.LocationKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Regression tests for the security review of live location (ADR-106 amendment): a stop is final across a process
 * death even while storage is locked (H1); nothing is read or sent without a notification verified on screen (H2);
 * deadlines hold through deep sleep (M); owed Stops are retried and kept (M); sequences are reserved while locked, and
 * a moved wall clock does not lengthen a resumed share (L).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocationReviewTest {
    private val phones = mutableListOf<Phone>()

    private fun TestScope.phone(
        seed: Long,
        rows: MemoryRows = MemoryRows(),
        ledger: MemoryLedger = MemoryLedger(),
    ): Phone = Phone(this, seed, rows, ledger).also { phones += it }

    private fun test(body: suspend TestScope.() -> Unit) = runTest {
        try {
            body()
        } finally {
            phones.forEach { it.job.cancel() }
        }
    }

    /** [a] shares with [b] for [length], one fix sent. */
    private suspend fun TestScope.sharing(a: Phone, b: Phone, length: Long = HOUR) {
        connect(a, b)
        runCurrent()
        assertNull(a.engine.startShare(length, SharePrecision.Exact))
        runCurrent()
        a.fix(PARIS)
        advanceTimeBy(SECOND)
        runCurrent()
        assertTrue(b.state.partner is PartnerView.Sharing)
    }

    /** A fix [step] times 10 m north of Paris, moving, so the sampler never slows down for standing still. */
    private fun Phone.walk(step: Int) =
        fix(GeoPoint.of(PARIS.latitude + step * NORTH_10M, PARIS.longitude), speed = 10f)

    // ---- H1: a stop is final ----------------------------------------------------------------------------------------

    @Test
    fun aShareStoppedWhileLockedNeverComesBackAfterProcessDeath() = test {
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val first = phone(seed = 1, rows = rows, ledger = ledger)
        val b = phone(seed = 2)
        sharing(first, b)
        val id = first.updatesSent().last().share
        // Nook locks (storage closes), the phones lose each other, and the person taps Stop in the notification.
        rows.locked = true
        disconnect(first, b)
        runCurrent()
        first.engine.stop()
        runCurrent()
        assertTrue("the row could not be deleted while locked", rows.values.containsKey(LocationKeys.OWN_SHARE))
        first.job.cancel() // The process dies.
        runCurrent()

        rows.locked = false // The next unlock.
        val second = phone(seed = 3, rows = rows, ledger = ledger)
        runCurrent()
        second.fix(PARIS)
        advanceTimeBy(MINUTE)
        assertNull("a stopped share is never resumed", second.state.own)
        assertEquals(0, second.presence.shows)
        assertEquals("nothing sampled", 0, second.source.active)
        assertFalse(rows.values.containsKey(LocationKeys.OWN_SHARE))

        connect(second, b)
        runCurrent()
        second.fix(PARIS)
        advanceTimeBy(MINUTE)
        assertTrue("nothing sent", second.updatesSent().isEmpty())
        val owed = listOf(LocationMessage.Stop(id, StopReason.Stopped))
        assertEquals("the Stop was still owed", owed, second.stopsSent())
        assertEquals(PartnerView.Ended(StopReason.Stopped, byMe = false), b.state.partner)
    }

    @Test
    fun aStopIsFinalEvenWhenTheLedgerCannotBeWritten() = test {
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val first = phone(seed = 1, rows = rows, ledger = ledger)
        val b = phone(seed = 2)
        sharing(first, b)
        val id = first.updatesSent().last().share
        rows.locked = true
        ledger.broken = true // The Keystore fails too: nothing can be kept, so no live mark is left.
        disconnect(first, b)
        runCurrent()
        first.engine.stop()
        runCurrent()
        first.job.cancel()
        runCurrent()

        rows.locked = false
        val second = phone(seed = 3, rows = rows, ledger = ledger)
        connect(second, b)
        runCurrent()
        second.fix(PARIS)
        advanceTimeBy(MINUTE)
        assertNull(second.state.own)
        assertEquals(0, second.source.active)
        assertTrue(second.updatesSent().isEmpty())
        assertEquals(listOf(LocationMessage.Stop(id, StopReason.Unavailable)), second.stopsSent())
    }

    @Test
    fun aShareWhoseLiveMarkCannotBeKeptNeverStarts() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        connect(a, b)
        runCurrent()
        a.ledger.broken = true
        assertEquals(LocationProblem.Busy, a.engine.startShare(HOUR, SharePrecision.Exact))
        runCurrent()
        assertNull(a.state.own)
        assertFalse(a.rows.values.containsKey(LocationKeys.OWN_SHARE))
        assertEquals(0, a.presence.shows)
    }

    // ---- H2: the indicator is verified, not assumed -----------------------------------------------------------------

    @Test
    fun aShareDoesNotStartWhenNoNotificationCanBeShown() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        connect(a, b)
        runCurrent()
        a.presence.enabled = false
        assertEquals(LocationProblem.Notifications, a.engine.startShare(HOUR, SharePrecision.Exact))
        runCurrent()
        assertNull(a.state.own)
        assertFalse(a.rows.values.containsKey(LocationKeys.OWN_SHARE))
        assertEquals(0, a.presence.shows)
    }

    @Test
    fun anInterruptedShareCannotResumeWithoutANotification() = test {
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val first = phone(seed = 1, rows = rows, ledger = ledger)
        val b = phone(seed = 2)
        sharing(first, b)
        first.job.cancel() // Notifications were turned off, so Android ended the process.
        runCurrent()

        val second = phone(seed = 3, rows = rows, ledger = ledger)
        second.presence.enabled = false
        connect(second, b)
        runCurrent()
        assertNotNull(second.state.interrupted)
        assertEquals(LocationProblem.Notifications, second.engine.resumeInterrupted())
        second.fix(PARIS)
        advanceTimeBy(MINUTE)
        assertNull(second.state.own)
        assertEquals("nothing sampled without the indicator", 0, second.source.active)
        assertTrue(second.updatesSent().isEmpty())
        second.engine.stopInterrupted()
        runCurrent()
        assertNull(second.state.interrupted)
        assertEquals(StopReason.Stopped, second.stopsSent().single().reason)
        assertTrue(b.state.partner is PartnerView.Ended)
    }

    @Test
    fun aChannelBlockedMidShareEndsItWithinASecondAndNothingMoreIsSent() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        sharing(a, b)
        val before = a.updatesSent().size
        a.presence.enabled = false // The person blocks the location channel (or all of Nook's notifications).
        a.walk(1)
        advanceTimeBy(SECOND + 1)
        runCurrent()
        assertNull(a.state.own)
        assertEquals(LocationProblem.NoIndicator, a.state.notice)
        assertEquals(0, a.source.active)
        assertEquals("no update after the block", before, a.updatesSent().size)
        assertEquals(StopReason.Unavailable, a.stopsSent().single().reason)
        assertEquals(PartnerView.Ended(StopReason.Unavailable, byMe = false), b.state.partner)
    }

    @Test
    fun aSwipedAwayNotificationIsPostedAgainAndNothingIsSentWhileItIsGone() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        sharing(a, b)
        val before = a.updatesSent().size
        a.presence.repostWorks = false
        a.presence.dismissed = true // Swiped away on Android 14 or later.
        repeat(10) {
            a.walk(it)
            advanceTimeBy(SECOND)
        }
        assertEquals("nothing sent while the notification is gone", before, a.updatesSent().size)
        assertEquals("nothing read either", 0, a.source.active)
        assertTrue("posted again every second", a.presence.reposts >= 5)
        assertNotNull("the share is not ended for a swipe; Stop ends it", a.state.own)

        a.presence.repostWorks = true
        repeat(10) {
            a.walk(10 + it)
            advanceTimeBy(SECOND)
        }
        assertTrue("updates resume once it shows again", a.updatesSent().size > before)
    }

    // ---- Medium: deadlines hold through deep sleep ------------------------------------------------------------------

    @Test
    fun afterDeepSleepPastTheEndNothingIsSentAndBothPhonesEndOnTheirOwn() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        sharing(a, b, length = 15 * MINUTE)
        advanceTimeBy(MINUTE)
        val updates = a.updatesSent().size
        a.transport.deliver = false // The receiver must end on its own deadline, not on the sender's Stop.
        // Both phones sleep through the end: the boot clock runs on, coroutine timers do not.
        a.clock.slept = HOUR
        b.clock.slept = HOUR
        a.walk(1) // The first fix after waking.
        advanceTimeBy(SECOND)
        runCurrent()
        assertNull("the sender ended at its boot-clock deadline", a.state.own)
        assertEquals("no update after the end", updates, a.updatesSent().size)
        assertEquals(StopReason.Expired, a.stopsSent().last().reason)
        assertEquals(0, a.source.active)
        assertEquals(PartnerView.Ended(StopReason.Expired, byMe = false), b.state.partner)
    }

    @Test
    fun extendingAShareThatAlreadyPassedItsEndDoesNotReviveIt() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        sharing(a, b, length = 15 * MINUTE)
        a.clock.slept = HOUR
        assertNull(a.engine.extend(HOUR))
        runCurrent()
        assertNull(a.state.own)
        assertEquals(StopReason.Expired, a.stopsSent().last().reason)
    }

    // ---- Medium: owed Stops -----------------------------------------------------------------------------------------

    @Test
    fun anOwedStopIsRetriedWithBoundedBackoffWithinTheSession() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        sharing(a, b)
        a.transport.busy = true // The channel is full for a while.
        a.engine.stop()
        runCurrent()
        val first = a.transport.attempts
        advanceTimeBy(MINUTE)
        val retries = a.transport.attempts - first
        assertTrue("retried within the session ($retries)", retries >= 3)
        assertTrue("backing off, not every second ($retries)", retries <= 8)
        assertEquals(1, a.ledger.state.owed.size)

        a.transport.busy = false
        advanceTimeBy(40 * SECOND)
        assertEquals(PartnerView.Ended(StopReason.Stopped, byMe = false), b.state.partner)
        val delivered = a.transport.attempts
        advanceTimeBy(2 * MINUTE)
        assertEquals("once per session after it went through", delivered, a.transport.attempts)
        assertEquals("kept for later sessions until the share's end", 1, a.ledger.state.owed.size)
    }

    @Test
    fun stopSeeingIsKeptAcrossAProcessDeathAndTheShareIsNotShownAgain() = test {
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val a = phone(seed = 1)
        val b = phone(seed = 2, rows = rows, ledger = ledger)
        sharing(a, b)
        disconnect(a, b)
        runCurrent()
        b.engine.stopViewing()
        runCurrent()
        assertEquals(PartnerView.Ended(StopReason.Stopped, byMe = true), b.state.partner)
        assertNotNull("the sharer has not heard yet", a.state.own)
        b.job.cancel()
        runCurrent()

        val again = phone(seed = 3, rows = rows, ledger = ledger)
        connect(a, again)
        runCurrent()
        a.walk(1)
        advanceTimeBy(10 * SECOND)
        assertNull("the owed Stop ended the share on the sharer's phone", a.state.own)
        assertFalse("never shown again", again.state.partner is PartnerView.Sharing)
        assertEquals("still owed to later sessions until the share's end", 1, ledger.state.owed.size)
    }

    // ---- Low: reservations and the wall clock -----------------------------------------------------------------------

    @Test
    fun sequencesAreReservedWhileLockedAndAResumedShareContinuesAboveThem() = test {
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val first = phone(seed = 1, rows = rows, ledger = ledger)
        val b = phone(seed = 2)
        sharing(first, b)
        rows.locked = true // The share keeps running while Nook is locked.
        repeat(LONG_RUN) {
            first.walk(it)
            advanceTimeBy(SECOND)
        }
        val last = first.updatesSent().last()
        assertTrue("past the first block while locked", last.sequence > ShareLimits.SEQUENCE_BLOCK)
        first.job.cancel()
        runCurrent()

        rows.locked = false
        val second = phone(seed = 3, rows = rows, ledger = ledger)
        connect(second, b)
        runCurrent()
        assertNull("resumed only by the person's tap", second.engine.resumeInterrupted())
        runCurrent()
        second.walk(1)
        advanceTimeBy(10 * SECOND)
        val after = second.updatesSent().first()
        assertEquals(last.share, after.share)
        assertTrue("above every sequence used", after.sequence > last.sequence)
        assertTrue((b.state.partner as PartnerView.Sharing).share.sequence >= after.sequence)
    }

    @Test
    fun whenNoMoreSequencesCanBeRecordedNothingMoreIsSent() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        sharing(a, b)
        a.ledger.broken = true
        repeat(LONG_RUN) {
            a.walk(it)
            advanceTimeBy(SECOND)
        }
        assertEquals(ShareLimits.SEQUENCE_BLOCK, a.updatesSent().maxOf { it.sequence })
    }

    @Test
    fun movingTheWallClockBackDoesNotLengthenAResumedShare() = test {
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val first = phone(seed = 1, rows = rows, ledger = ledger)
        val b = phone(seed = 2)
        sharing(first, b)
        advanceTimeBy(10 * MINUTE)
        first.job.cancel()
        runCurrent()

        val second = phone(seed = 3, rows = rows, ledger = ledger)
        second.clock.wallShift = -2 * HOUR
        connect(second, b)
        runCurrent()
        assertNotNull(second.state.interrupted)
        // About 50 minutes were left; the boot clock says so, whatever the wall clock says. Nobody answered, so it
        // ends then without ever being read or sent again.
        advanceTimeBy(50 * MINUTE)
        runCurrent()
        assertNull(second.state.interrupted)
        assertNull(second.state.own)
        assertTrue(second.updatesSent().isEmpty())
        assertEquals(StopReason.Expired, second.stopsSent().last().reason)
    }

    // ---- Re-review: stops survive a failed write, interruption, force stop, owed Stops, unreadable ledger ----------

    @Test
    fun aStopSurvivesAWriteThatFailsButKeepsTheOldFile() = test {
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val first = phone(seed = 1, rows = rows, ledger = ledger)
        val b = phone(seed = 2)
        sharing(first, b)
        val id = first.updatesSent().last().share
        rows.locked = true
        ledger.broken = true
        ledger.keepsOldOnFailure = true // The commit fails and the old file, with its live mark, stays (M-A).
        disconnect(first, b)
        runCurrent()
        first.engine.stop()
        runCurrent()
        assertTrue("the old file was erased", ledger.erases > 0)
        first.job.cancel()
        runCurrent()

        rows.locked = false
        ledger.broken = false
        val second = phone(seed = 3, rows = rows, ledger = ledger)
        connect(second, b)
        runCurrent()
        assertNull("not even offered again", second.state.interrupted)
        assertNull(second.state.own)
        assertEquals(0, second.source.active)
        assertEquals(listOf(LocationMessage.Stop(id, StopReason.Unavailable)), second.stopsSent())
    }

    @Test
    fun aStopIsRefusedInProcessEvenWhenNothingCanBeErased() = test {
        val rows = MemoryRows()
        val a = phone(seed = 1, rows = rows)
        val b = phone(seed = 2)
        sharing(a, b)
        rows.locked = true
        a.ledger.broken = true
        a.ledger.keepsOldOnFailure = true
        a.ledger.eraseWorks = false
        a.unlocked.value = false
        a.engine.stop()
        runCurrent()
        rows.locked = false
        a.unlocked.value = true // The next unlock reads the stale mark.
        runCurrent()
        assertNull("this process remembers the stop", a.state.interrupted)
        assertNull(a.state.own)
        assertFalse(rows.values.containsKey(LocationKeys.OWN_SHARE))
    }

    @Test
    fun aShareIsNeverResumedByItselfAndEndsAtItsTimeWhenNobodyAnswers() = test {
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val first = phone(seed = 1, rows = rows, ledger = ledger)
        val b = phone(seed = 2)
        sharing(first, b, length = 15 * MINUTE)
        first.job.cancel() // Android ends the process (memory, an update, a crash).
        runCurrent()

        val second = phone(seed = 3, rows = rows, ledger = ledger)
        connect(second, b)
        runCurrent()
        repeat(10) {
            second.walk(it)
            advanceTimeBy(SECOND)
        }
        assertNotNull(second.state.interrupted)
        assertNull(second.state.own)
        assertEquals("no indicator started by itself", 0, second.presence.shows)
        assertEquals("nothing read", 0, second.source.active)
        assertTrue("nothing sent", second.updatesSent().isEmpty())
        advanceTimeBy(15 * MINUTE)
        assertNull(second.state.interrupted)
        assertEquals(StopReason.Expired, second.stopsSent().single().reason)
        assertTrue(second.updatesSent().isEmpty())
        assertTrue(SystemLines.LOCATION_ENDED in second.lines.codes)
    }

    @Test
    fun aForceStoppedShareEndsOutright() = test {
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val first = phone(seed = 1, rows = rows, ledger = ledger)
        val b = phone(seed = 2)
        sharing(first, b)
        val id = first.updatesSent().last().share
        first.job.cancel() // Force stop in Settings, or the Task Manager stop.
        runCurrent()

        val second = phone(seed = 3, rows = rows, ledger = ledger)
        second.exits.userStopped = true
        connect(second, b)
        runCurrent()
        assertNull(second.state.interrupted)
        assertNull(second.state.own)
        assertFalse(rows.values.containsKey(LocationKeys.OWN_SHARE))
        assertEquals(listOf(LocationMessage.Stop(id, StopReason.Stopped)), second.stopsSent())
    }

    @Test
    fun aViewersStopEndsAnInterruptedShare() = test {
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val first = phone(seed = 1, rows = rows, ledger = ledger)
        val b = phone(seed = 2)
        sharing(first, b)
        first.job.cancel()
        runCurrent()

        val second = phone(seed = 3, rows = rows, ledger = ledger)
        connect(second, b)
        runCurrent()
        assertNotNull(second.state.interrupted)
        b.engine.stopViewing()
        runCurrent()
        assertNull("the viewer's Stop ends it here", second.state.interrupted)
        assertNull(ledger.state.live)
        assertFalse(rows.values.containsKey(LocationKeys.OWN_SHARE))
        assertEquals(LocationProblem.Busy, second.engine.resumeInterrupted())
    }

    @Test
    fun aViewersStopEndsAShareMarkedButNotYetRestored() = test {
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val first = phone(seed = 1, rows = rows, ledger = ledger)
        val b = phone(seed = 2)
        sharing(first, b)
        first.job.cancel()
        runCurrent()

        rows.locked = true // Storage still locked: the row cannot be read, but the ledger can.
        val second = phone(seed = 3, rows = rows, ledger = ledger)
        connect(second, b)
        runCurrent()
        assertNull(second.state.interrupted)
        b.engine.stopViewing()
        runCurrent()
        assertNull("the live mark went with the viewer's Stop", ledger.state.live)
        rows.locked = false
        second.unlocked.value = false
        runCurrent()
        second.unlocked.value = true
        runCurrent()
        assertNull("not offered after the unlock", second.state.interrupted)
        assertFalse(rows.values.containsKey(LocationKeys.OWN_SHARE))
    }

    @Test
    fun anOwedStopGoesAgainAtEveryNewSessionUntilTheShareWouldHaveEnded() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        sharing(a, b, length = 15 * MINUTE)
        a.engine.stop()
        runCurrent()
        assertEquals(1, a.stopsSent().size)
        disconnect(a, b)
        runCurrent()
        connect(a, b, epoch = 2)
        runCurrent()
        assertEquals("sent again in the new session", 2, a.stopsSent().size)
        disconnect(a, b)
        advanceTimeBy(30 * MINUTE) // Past the share's end and the 10-minute grace.
        connect(a, b, epoch = 3)
        runCurrent()
        assertEquals("not after the share's end", 2, a.stopsSent().size)
        assertTrue(a.ledger.state.owed.isEmpty())
    }

    @Test
    fun anUnreadableLedgerIsNeverWrittenOverAndIsReadAgain() = test {
        val ledger = MemoryLedger()
        val old = LedgerState().owing(LocationMessage.Stop(OLD_ID, StopReason.Stopped), Long.MAX_VALUE / 2)
        ledger.stored = LedgerCodec.encode(old)
        ledger.unreadable = true
        val a = phone(seed = 1, ledger = ledger)
        val b = phone(seed = 2)
        connect(a, b)
        runCurrent()
        assertEquals(LocationProblem.Busy, a.engine.startShare(HOUR, SharePrecision.Exact))
        assertEquals("not written over", LedgerCodec.encode(old), ledger.stored)
        assertTrue("nothing taken as empty", a.stopsSent().isEmpty())

        ledger.unreadable = false // The key is usable again.
        assertNull(a.engine.startShare(HOUR, SharePrecision.Exact))
        runCurrent()
        assertEquals("the old owed Stop was kept", OLD_ID, ledger.state.owed.single().stop.share)
        assertNotNull(ledger.state.live)
    }

    @Test
    fun aShareOnceStopsReadingWhenItIsCancelled() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        connect(a, b)
        runCurrent()
        val once = backgroundScope.launch { a.engine.shareOnce(SharePrecision.Approximate) }
        runCurrent()
        assertEquals("reading while the screen is in front", 1, a.source.active)
        once.cancel() // The Location screen left the foreground.
        runCurrent()
        assertEquals(0, a.source.active)
        a.fix(PARIS)
        advanceTimeBy(MINUTE)
        assertTrue(a.updatesSent().isEmpty())
    }

    private companion object {
        const val SECOND = 1_000L
        const val MINUTE = 60 * SECOND
        const val HOUR = 60 * MINUTE
        const val LONG_RUN = 300

        /** About 10 m of latitude. */
        const val NORTH_10M = 0.000_09

        val OLD_ID = LocationId.of(ByteArray(LocationId.SIZE) { 7 })!!
    }
}
