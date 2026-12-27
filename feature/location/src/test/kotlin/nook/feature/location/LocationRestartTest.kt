package nook.feature.location

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.result.Outcome
import nook.core.protocol.location.LocationCodec
import nook.core.protocol.location.LocationId
import nook.core.protocol.location.LocationMessage
import nook.core.protocol.location.ShareMode
import nook.core.protocol.location.SharePrecision
import nook.core.protocol.location.StopReason
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.rtc.MailboxLocationInbound
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Clears and ends that survive a restart (security re-review of live location part 2, ADR-117 amendment 2): a clear
 * still owed when the process dies is cleared by the next one (M1), a partner share that ended here stays ended after
 * a restart whatever the mailbox delivers late (M2), and an update on the wire when the share ends never lands after
 * its clear (L2).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LocationRestartTest {
    private val phones = mutableListOf<Phone>()

    private fun TestScope.phone(
        seed: Long,
        rows: MemoryRows = MemoryRows(),
        ledger: MemoryLedger = MemoryLedger(),
        world: BrokerWorld = BrokerWorld(),
    ): Phone = Phone(this, seed, rows, ledger, world).also { phones += it }

    private fun test(body: suspend TestScope.() -> Unit) = runTest {
        try {
            body()
        } finally {
            phones.forEach { it.job.cancel() }
        }
    }

    /** [a] and [b] met in a session where both speak part 2 with their Companion Link on, then lost it. */
    private suspend fun TestScope.meetThenPart(a: Phone, b: Phone) {
        a.mailbox.peer = b.mailbox
        b.mailbox.peer = a.mailbox
        runCurrent()
        assertTrue(a.settings.setMailbox(true) is Outcome.Success)
        connect(a, b, aFeatures = PART_TWO, bFeatures = PART_TWO)
        runCurrent()
        disconnect(a, b)
        runCurrent()
    }

    private suspend fun TestScope.shareApart(a: Phone) {
        assertNull(a.engine.startShare(HOUR, SharePrecision.City))
        runCurrent()
        a.fix(PARIS)
        advanceTimeBy(SECOND)
        runCurrent()
    }

    /** M1: stop with one broker down, a new engine over the same ledger, the broker back: nothing stays retained. */
    @Test
    fun aClearOwedWhenTheProcessDiesIsClearedByTheNextOneOnceTheBrokerIsBack() = test {
        val world = BrokerWorld(setOf("broker-1", "broker-2"))
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val a = phone(seed = 1, rows, ledger, world)
        val b = phone(seed = 2)
        meetThenPart(a, b)
        shareApart(a)
        assertEquals(setOf("broker-1", "broker-2"), world.retained.keys)
        assertEquals("kept before it went", setOf("broker-1", "broker-2"), ledger.state.clears.single().brokers)

        // The share ends while broker-2 is down: broker-1 takes the Stop and the clear, broker-2 keeps the update.
        world.down += "broker-2"
        a.engine.stop()
        runCurrent()
        assertEquals(setOf("broker-2"), world.retained.keys)
        assertEquals("only what is still owed", setOf("broker-2"), ledger.state.clears.single().brokers)

        // The process dies. The next one runs on another UTC day: only the ledger names the topic.
        a.job.cancel()
        world.sameDay = false
        val next = phone(seed = 3, rows, ledger, world)
        runCurrent()
        advanceTimeBy(MINUTE)
        assertEquals("still down: still owed", setOf("broker-2"), world.retained.keys)
        assertEquals(setOf("broker-2"), ledger.state.clears.single().brokers)
        assertTrue(next.mailbox.clears >= 1)

        world.down.clear()
        advanceTimeBy(6 * MINUTE)
        runCurrent()
        assertTrue("nothing stays retained", world.isEmpty())
        assertTrue("and nothing is owed any more", ledger.state.clears.isEmpty())
    }

    /**
     * N1: the application creates the engine at every process start (LocationStartTest in :app); such an engine, with
     * no screen, Nook locked (storage closed, the pairing unknown), clears what the ledger owes.
     */
    @Test
    fun aNewProcessWithNoScreenAndStorageLockedClearsWhatTheLedgerOwes() = test {
        val world = BrokerWorld(setOf("broker-1", "broker-2"))
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val a = phone(seed = 1, rows, ledger, world)
        val b = phone(seed = 2)
        meetThenPart(a, b)
        shareApart(a)
        world.down += "broker-2"
        a.engine.stop()
        runCurrent()
        assertEquals(setOf("broker-2"), world.retained.keys)
        a.job.cancel()

        // Started by Android for something else (the Companion Link, a boot): nothing on screen, Nook locked.
        world.sameDay = false
        world.down.clear()
        rows.locked = true
        val next = phone(seed = 3, rows, ledger, world)
        next.unlocked.value = false
        next.paired.value = null
        runCurrent()
        advanceTimeBy(MINUTE)
        assertTrue("cleared without the app being opened", world.isEmpty())
        assertTrue(ledger.state.clears.isEmpty())
        assertNull(next.state.own)
    }

    /** L-c: with nothing happening the engine does no periodic work; a share wakes it, and it ticks every second. */
    @Test
    fun withNoShareTheEngineDoesNoPeriodicWorkAndAShareWakesIt() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        meetThenPart(a, b)
        advanceTimeBy(5 * SECOND)
        val idle = a.engine.ticks
        advanceTimeBy(10 * MINUTE)
        assertEquals("no tick while nothing happens", idle, a.engine.ticks)
        assertEquals("nothing reads the platform's location", 0, a.source.active)
        assertNull(a.engine.startShare(HOUR, SharePrecision.City))
        runCurrent()
        val started = a.engine.ticks
        advanceTimeBy(10 * SECOND)
        assertTrue("a share wakes it: ${a.engine.ticks - started}", a.engine.ticks - started >= 9)
        a.engine.stop()
        runCurrent()
        advanceTimeBy(5 * SECOND)
        val stopped = a.engine.ticks
        advanceTimeBy(10 * MINUTE)
        assertEquals("idle again once it ended", stopped, a.engine.ticks)
    }

    /** L-c: with only an owed clear, the engine wakes for each attempt by its backoff, not every second. */
    @Test
    fun anOwedClearWakesTheEngineOnlyForItsAttempts() = test {
        val world = BrokerWorld(setOf("broker-1", "broker-2"))
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val a = phone(seed = 1, rows, ledger, world)
        val b = phone(seed = 2)
        meetThenPart(a, b)
        shareApart(a)
        world.down += "broker-2"
        a.engine.stop()
        runCurrent()
        a.job.cancel()
        world.sameDay = false
        val next = phone(seed = 3, rows, ledger, world)
        runCurrent()
        val start = next.engine.ticks
        advanceTimeBy(10 * MINUTE)
        val ticked = next.engine.ticks - start
        assertTrue("woken for the attempts only: $ticked", ticked in 3..20)
        assertTrue(next.mailbox.clears >= 3)
        world.down.clear()
        advanceTimeBy(6 * MINUTE)
        assertTrue(world.isEmpty())
        val done = next.engine.ticks
        advanceTimeBy(30 * MINUTE)
        assertEquals("nothing owed: no more wakes", done, next.engine.ticks)
    }

    /**
     * L-a: a ledger that cannot be read at start is read again by the engine itself, with backoff, without an unlock
     * or a session; a stop that is not this phone's own share (here an unpairing) never erases what it has not read.
     */
    @Test
    fun aLedgerUnreadableAtStartIsReadAgainAndNeverErasedUnread() = test {
        val world = BrokerWorld(setOf("broker-1", "broker-2"))
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val a = phone(seed = 1, rows, ledger, world)
        val b = phone(seed = 2)
        meetThenPart(a, b)
        shareApart(a)
        world.down += "broker-2"
        a.engine.stop()
        runCurrent()
        a.job.cancel()
        ledger.stored = LedgerCodec.encode(ledger.state.ending(OLD_SHARE, b.clock.nowEpochMillis()))
        val kept = ledger.stored

        world.sameDay = false
        world.down.clear()
        ledger.unreadable = true
        rows.locked = true
        val next = phone(seed = 3, rows, ledger, world)
        next.unlocked.value = false
        runCurrent()
        // The pairing ends while the ledger cannot be read: nothing is erased.
        next.paired.value = false
        runCurrent()
        advanceTimeBy(MINUTE)
        assertEquals("never erased unread", kept, ledger.stored)
        assertEquals(0, ledger.erases)
        assertEquals(setOf("broker-2"), world.retained.keys)

        ledger.unreadable = false
        advanceTimeBy(2 * MINUTE)
        assertTrue("read again by itself, and its owed clear cleared", world.isEmpty())
        assertTrue("the unpairing then applied: nothing ended is kept", ledger.state.ended.isEmpty())
        assertTrue(ledger.state.clears.isEmpty())
    }

    /** L-b: after a failed ledger write the engine writes it again by itself, with backoff, until it holds. */
    @Test
    fun aFailedLedgerWriteIsWrittenAgainByItself() = test {
        val ledger = MemoryLedger()
        val a = phone(seed = 1)
        val b = phone(seed = 2, ledger = ledger)
        meetThenPart(a, b)
        val share = id(6)
        b.mailbox.inbound.tryEmit(inbound(update(share, sequence = 1), b.clock.nowEpochMillis()))
        runCurrent()
        assertTrue(b.state.partner is PartnerView.Sharing)
        ledger.broken = true
        b.mailbox.inbound.tryEmit(inbound(LocationMessage.Stop(share, StopReason.Stopped), b.clock.nowEpochMillis()))
        runCurrent()
        assertFalse("the write failed", ledger.state.hasEnded(share))
        ledger.broken = false
        advanceTimeBy(5 * SECOND)
        assertTrue("written again without any new event", ledger.state.hasEnded(share))
        advanceTimeBy(5 * SECOND)
        val settled = b.engine.ticks
        advanceTimeBy(10 * MINUTE)
        assertEquals("then idle", settled, b.engine.ticks)
    }

    /** N4: a mailbox Stop whose retained copy cannot be kept for a clear still goes, once, not retained. */
    @Test
    fun theStopStillGoesPlainWhenItsRetainedCopyCannotBeKept() = test {
        val ledger = MemoryLedger()
        val a = phone(seed = 1, ledger = ledger)
        val b = phone(seed = 2)
        meetThenPart(a, b)
        shareApart(a)
        assertTrue(b.state.partner is PartnerView.Sharing)
        ledger.broken = true
        a.engine.stop()
        runCurrent()
        assertEquals("sent plain, once", 1, a.mailbox.plainStops)
        assertTrue("never retained", a.mailbox.stopRetainSeconds.isEmpty())
        assertEquals(PartnerView.Ended(StopReason.Stopped, byMe = false), b.state.partner)
        assertNull("the update it would have replaced is still cleared", a.mailbox.retained)
    }

    /** M1: a retained send whose clear cannot be kept in the ledger does not go (fail closed). */
    @Test
    fun nothingIsRetainedThatTheLedgerCouldNotKeepAClearFor() = test {
        val ledger = MemoryLedger()
        val a = phone(seed = 1, ledger = ledger)
        val b = phone(seed = 2)
        meetThenPart(a, b)
        assertNull(a.engine.startShare(HOUR, SharePrecision.City))
        runCurrent()
        ledger.broken = true
        a.fix(PARIS)
        advanceTimeBy(SECOND)
        runCurrent()
        assertTrue("refused before anything left", a.mailbox.updates.isEmpty())
        assertTrue(a.mailbox.keepRefused >= 1)
        assertNull(a.mailbox.retained)
    }

    /** M2: restart the receiver, then deliver an earlier mailbox update for a stopped share: it is refused. */
    @Test
    fun aPartnerShareThatEndedHereStaysEndedAfterARestart() = test {
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val a = phone(seed = 1)
        val b = phone(seed = 2, rows, ledger)
        meetThenPart(a, b)
        val share = id(7)
        val sentAt = b.clock.nowEpochMillis()
        val early = update(share, sequence = 1)
        b.mailbox.inbound.tryEmit(inbound(early, sentAt))
        runCurrent()
        assertTrue(b.state.partner is PartnerView.Sharing)
        b.mailbox.inbound.tryEmit(inbound(LocationMessage.Stop(share, StopReason.Stopped), sentAt + SECOND))
        runCurrent()
        assertEquals(PartnerView.Ended(StopReason.Stopped, byMe = false), b.state.partner)
        assertTrue("kept in the ledger", ledger.state.hasEnded(share))

        // A new process: a broker (or anyone who kept the frame) hands the earlier update over again, late.
        b.job.cancel()
        val next = phone(seed = 3, rows, ledger)
        runCurrent()
        advanceTimeBy(MINUTE)
        next.mailbox.inbound.tryEmit(inbound(early, sentAt))
        runCurrent()
        assertFalse("an ended share never shows again", next.state.partner is PartnerView.Sharing)
        // A share the partner starts afresh is still shown.
        next.mailbox.inbound.tryEmit(inbound(update(id(8), sequence = 1), next.clock.nowEpochMillis()))
        runCurrent()
        assertEquals(id(8), (next.state.partner as PartnerView.Sharing).share.id)
    }

    /** M2: a share that expired here is kept as ended too. */
    @Test
    fun aPartnerShareThatExpiredHereStaysEndedAfterARestart() = test {
        val rows = MemoryRows()
        val ledger = MemoryLedger()
        val a = phone(seed = 1)
        val b = phone(seed = 2, rows, ledger)
        meetThenPart(a, b)
        val share = id(5)
        val sentAt = b.clock.nowEpochMillis()
        val short = update(share, sequence = 1, remaining = 2 * MINUTE)
        b.mailbox.inbound.tryEmit(inbound(short, sentAt))
        runCurrent()
        assertTrue(b.state.partner is PartnerView.Sharing)
        advanceTimeBy(3 * MINUTE)
        runCurrent()
        assertTrue(ledger.state.hasEnded(share))
        b.job.cancel()
        val next = phone(seed = 3, rows, ledger)
        runCurrent()
        // A later sequence with time left (from a phone whose Stop was lost): refused all the same.
        next.mailbox.inbound.tryEmit(inbound(update(share, sequence = 2), next.clock.nowEpochMillis()))
        runCurrent()
        assertFalse(next.state.partner is PartnerView.Sharing)
    }

    /** L2: an update on the wire when the share ends is waited for; the Stop and the clear go after it. */
    @Test
    fun anUpdateOnTheWireWhenTheShareEndsNeverLandsAfterTheClear() = test {
        val a = phone(seed = 1)
        val b = phone(seed = 2)
        meetThenPart(a, b)
        b.mailbox.deliver = false
        a.mailbox.deliver = false
        shareApart(a)
        assertEquals(listOf("update"), a.mailbox.events)
        // The next update (City: every 5 minutes) is held on the wire.
        val gate = CompletableDeferred<Unit>()
        a.mailbox.gate = gate
        advanceTimeBy(4 * MINUTE + 50 * SECOND)
        a.fix(PARIS)
        advanceTimeBy(20 * SECOND)
        runCurrent()
        val stopping = launch { a.engine.stop() }
        runCurrent()
        assertNull("the share has ended here", a.state.own)
        assertEquals("the Stop and the clear wait for the update on the wire", listOf("update"), a.mailbox.events)
        gate.complete(Unit)
        runCurrent()
        stopping.join()
        assertEquals(listOf("update", "update", "stop", "clear"), a.mailbox.events)
        assertNull("nothing is left retained", a.mailbox.retained)
        a.mailbox.gate = null
        repeat(3) {
            a.fix(PARIS)
            advanceTimeBy(5 * MINUTE)
        }
        assertEquals("nothing after the end", 2, a.mailbox.updates.size)
    }

    private fun id(n: Int): LocationId = LocationId.of(ByteArray(LocationId.SIZE) { (n + it + 1).toByte() })!!

    private fun update(share: LocationId, sequence: Long, remaining: Long = HOUR) = LocationMessage.Update(
        share = share,
        sequence = sequence,
        mode = ShareMode.Live,
        precision = SharePrecision.City,
        remainingMillis = remaining,
        ageMillis = 0,
        windowSeconds = 300,
        latitudeE7 = 488_000_000,
        longitudeE7 = 23_000_000,
        accuracyMeters = 15_839,
        lowBattery = false,
    )

    private fun inbound(message: LocationMessage, sentAt: Long) =
        MailboxLocationInbound(sentAt, (LocationCodec.encode(message) as Outcome.Success).value)

    private companion object {
        val OLD_SHARE: LocationId = LocationId.of(ByteArray(LocationId.SIZE) { 42 })!!
        const val SECOND = 1_000L
        const val MINUTE = 60 * SECOND
        const val HOUR = 60 * MINUTE
        const val PART_TWO =
            ProtocolFeatures.LOCATION or ProtocolFeatures.LOCATION_MAILBOX or ProtocolFeatures.ALERTS
    }
}
