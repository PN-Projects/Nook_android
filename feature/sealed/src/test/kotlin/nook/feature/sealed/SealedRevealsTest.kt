package nook.feature.sealed

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.log.NoOpLogger
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.sealed.RevealAt
import nook.core.shared.LinkSend
import nook.core.shared.SharedEngine
import nook.core.shared.SharedLink
import nook.core.shared.SharedTypes
import nook.core.testing.MemorySharedStore
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.time.Duration.Companion.milliseconds

/**
 * Sealed letters between two phones (M9B acceptance, ADR-089): both shared engines in memory, the letters carried by
 * shared sync as the chat ratchet would, and each phone's reveals with its own clock and zone. Letters arrive sealed,
 * open at the right instant in the receiver's zone, stay sealed while the clock is rewound, survive process death,
 * and open on the next start when the phone was away at reveal time.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SealedRevealsTest {
    /** Virtual time from the test scheduler; [wallShift] moves only the wall clock, as a person editing it would. */
    private class TestTime(private val scheduler: TestCoroutineScheduler) : NookClock {
        var wallShift = 0L

        override fun nowEpochMillis(): Long = START + scheduler.currentTime + wallShift

        override fun monotonicNanos(): Long = scheduler.currentTime * NANOS

        override fun bootElapsedMillis(): Long = scheduler.currentTime
    }

    /** The settings rows, kept in their text form so a "process death" reads back exactly what the database would. */
    private class MemoryLocalStore : SealedLocalStore {
        var records: String? = null
        var clock: String? = null
        var locked = false

        override suspend fun load(): Outcome<SealedLocalState> =
            if (locked) {
                failure(ErrorCode.STORAGE_LOCKED)
            } else {
                Outcome.Success(
                    SealedLocalState(LocalStateCodec.decodeRecords(records), LocalStateCodec.decodeClock(clock)),
                )
            }

        override suspend fun save(state: SealedLocalState): Outcome<Unit> {
            if (locked) return failure(ErrorCode.STORAGE_LOCKED)
            records = LocalStateCodec.encodeRecords(state.records)
            state.clock?.let { clock = LocalStateCodec.encodeClock(it) }
            return Outcome.Unit
        }
    }

    private class Notifier : RevealNotifier {
        var announced = 0

        override fun announce() {
            announced++
        }

        var hidden = false
        var cleared = 0

        override fun clear() {
            cleared++
        }

        override fun clearIfHidden() {
            if (hidden) clear()
        }
    }

    private class Phone(val test: TestScope, val rank: Int, val zone: ZoneId) {
        val time = TestTime(test.testScheduler)
        val sharedStore = MemorySharedStore()
        val local = MemoryLocalStore()
        val shown = MutableStateFlow(true)
        val notifier = Notifier()
        val plans = ArrayList<List<Long>>()
        private var job = Job()
        lateinit var engine: SharedEngine
            private set
        lateinit var reveals: SealedReveals
            private set

        init {
            boot()
        }

        /** A fresh process: new engine and reveals over the same stores. */
        fun boot() {
            job.cancel()
            job = Job(test.backgroundScope.coroutineContext[Job])
            val scope = CoroutineScope(test.backgroundScope.coroutineContext + job)
            engine = SharedEngine(
                sharedStore,
                SharedTypes(listOf(SealedCollection.TYPE)),
                SeededRandomSource(rank.toLong() + test.testScheduler.currentTime),
                time,
                scope,
                NoOpLogger(),
            ).also { it.start() }
            reveals = SealedReveals(
                box = SharedLetterBox(engine),
                store = local,
                contentShown = shown,
                time = PhoneTime(time, bootCount = { 1 }, currentZone = { zone }),
                scheduler = { upcoming, _ -> plans.add(upcoming) },
                notifier = notifier,
                scope = scope,
                logger = NoOpLogger(),
            ).also { it.start() }
        }

        val snapshot: SealedSnapshot get() = reveals.state.value
    }

    /** The chat ratchet between the phones, as shared sync sees it: ordered, reliable, for one session. */
    private class Wire(private val a: Phone, private val b: Phone) {
        private var epoch = 0
        private var open = false

        private inner class End(private val from: Phone, private val to: Phone, private val session: Int) : SharedLink {
            override val epoch: Int get() = session
            override val rank: Int get() = from.rank

            override suspend fun send(payload: ByteArray): LinkSend {
                if (!open || session != this@Wire.epoch) return LinkSend.Closed
                to.engine.receive(session, payload)
                return LinkSend.Sent
            }

            override fun abort(security: Boolean) = disconnect()
        }

        fun connect() {
            disconnect()
            epoch++
            open = true
            a.engine.linkUp(End(a, b, epoch))
            b.engine.linkUp(End(b, a, epoch))
        }

        fun disconnect() {
            if (!open) return
            open = false
            a.engine.linkDown(epoch)
            b.engine.linkDown(epoch)
        }
    }

    private fun TestScope.settle(millis: Long = SETTLE) {
        advanceTimeBy(millis.milliseconds)
        runCurrent()
    }

    private fun TestScope.pair(receiverZone: ZoneId = KOLKATA): Triple<Phone, Phone, Wire> {
        val alice = Phone(this, rank = 0, zone = ZoneId.of("Europe/London"))
        val bob = Phone(this, rank = 1, zone = receiverZone)
        return Triple(alice, bob, Wire(alice, bob))
    }

    /** Tomorrow at 09:00 as a local time, and the instant that is in [zone]. */
    private fun nineTomorrow(zone: ZoneId): Pair<RevealAt.LocalMinute, Long> {
        val date = LocalDateTime.of(2026, 1, 2, 9, 0)
        return RevealAt.LocalMinute(RevealRule.localMinuteOf(date)) to
            ZonedDateTime.of(date, zone).toInstant().toEpochMilli()
    }

    @Test
    fun `a letter arrives sealed and opens at its time in the receiver's zone`() = runTest {
        val (alice, bob, wire) = pair()
        settle()
        val (at, due) = nineTomorrow(KOLKATA)
        assertTrue(alice.reveals.send("  happy new year  ", at) is Outcome.Success)
        wire.connect()
        settle()

        val arrived = bob.snapshot.received.single()
        assertEquals(LetterPhase.Sealed, arrived.phase)
        assertNull("the receiver never holds the words on screen while sealed", arrived.text)
        assertEquals(due, arrived.dueAt)
        assertEquals(listOf(due), bob.plans.last())
        assertEquals("happy new year", alice.snapshot.sent.single().text)
        assertTrue(alice.snapshot.received.isEmpty())

        // One second before: still sealed. At the instant: ready, with one neutral announcement.
        settle(due - bob.time.nowEpochMillis() - SECOND)
        assertEquals(LetterPhase.Sealed, bob.snapshot.received.single().phase)
        assertEquals(0, bob.notifier.announced)
        settle(SECOND)
        assertEquals(LetterPhase.Ready, bob.snapshot.received.single().phase)
        assertEquals(1, bob.notifier.announced)
        assertNull(bob.snapshot.received.single().text)
        assertEquals(emptyList<Long>(), bob.plans.last())

        // Opening shows the words, once.
        assertTrue(bob.reveals.open(arrived.id) is Outcome.Success)
        assertEquals("happy new year", bob.snapshot.received.single().text)
        assertTrue(bob.reveals.open(arrived.id) is Outcome.Failure)
    }

    @Test
    fun `the same letter opens 10 hours 30 minutes apart in Kolkata and New York`() = runTest {
        val (alice, bob, wire) = pair(receiverZone = ZoneId.of("America/New_York"))
        settle()
        val (at, dueNewYork) = nineTomorrow(ZoneId.of("America/New_York"))
        val (_, dueKolkata) = nineTomorrow(KOLKATA)
        alice.reveals.send("hello", at)
        wire.connect()
        settle()
        assertEquals(dueNewYork, bob.snapshot.received.single().dueAt)
        assertEquals(10L * HOUR + 30 * MINUTE, dueNewYork - dueKolkata)
    }

    @Test
    fun `a rewound clock keeps letters sealed, says so calmly, and lets go once it is right`() = runTest {
        val (alice, bob, wire) = pair()
        settle()
        val (at, due) = nineTomorrow(KOLKATA)
        alice.reveals.send("not yet", at)
        wire.connect()
        settle()
        // An hour before the opening instant Bob moves his clock two days back; then real time passes the instant.
        settle(due - START - HOUR)
        assertEquals(LetterPhase.Sealed, bob.snapshot.received.single().phase)
        bob.time.wallShift = -2 * DAY
        bob.reveals.refresh()
        settle()
        assertEquals(ClockNotice.Rewound, bob.snapshot.clock)
        settle(2 * HOUR)
        assertEquals(LetterPhase.Sealed, bob.snapshot.received.single().phase)
        assertEquals(0, bob.notifier.announced)
        // Clock put right: the letter opens on the next pass.
        bob.time.wallShift = 0
        bob.reveals.refresh()
        settle()
        assertEquals(ClockNotice.None, bob.snapshot.clock)
        assertEquals(LetterPhase.Ready, bob.snapshot.received.single().phase)
    }

    @Test
    fun `a clock moved forward opens nothing early`() = runTest {
        val (alice, bob, wire) = pair()
        settle()
        val (at, _) = nineTomorrow(KOLKATA)
        alice.reveals.send("patience", at)
        wire.connect()
        settle()
        bob.time.wallShift = 3 * DAY
        bob.reveals.refresh()
        settle()
        assertEquals(ClockNotice.Ahead, bob.snapshot.clock)
        assertEquals(LetterPhase.Sealed, bob.snapshot.received.single().phase)
    }

    @Test
    fun `phases survive process death, even with the clock rewound afterwards`() = runTest {
        val (alice, bob, wire) = pair()
        settle()
        val (at, due) = nineTomorrow(KOLKATA)
        alice.reveals.send("kept", at)
        wire.connect()
        settle()
        settle(due - bob.time.nowEpochMillis())
        val id = bob.snapshot.received.single().id
        assertTrue(bob.reveals.open(id) is Outcome.Success)
        wire.disconnect()

        // The process dies; the clock is then set back a week before Nook starts again.
        bob.time.wallShift = -7 * DAY
        bob.boot()
        settle()
        val letter = bob.snapshot.received.single()
        assertEquals(LetterPhase.Opened, letter.phase)
        assertEquals("kept", letter.text)
        assertEquals(ClockNotice.Rewound, bob.snapshot.clock)
    }

    @Test
    fun `a sealed letter stays sealed across process death`() = runTest {
        val (alice, bob, wire) = pair()
        settle()
        val (at, due) = nineTomorrow(KOLKATA)
        alice.reveals.send("later", at)
        wire.connect()
        settle()
        bob.boot()
        settle()
        assertEquals(LetterPhase.Sealed, bob.snapshot.received.single().phase)
        assertEquals(due, bob.snapshot.received.single().dueAt)
    }

    @Test
    fun `a phone away at reveal time opens the letter when it is next unlocked`() = runTest {
        val (alice, bob, wire) = pair()
        settle()
        val (at, due) = nineTomorrow(KOLKATA)
        alice.reveals.send("while you were away", at)
        wire.connect()
        settle()
        wire.disconnect()
        // Locked: nothing is evaluated, nothing re-planned, the armed alarm stays.
        bob.shown.value = false
        settle()
        val plansWhileLocked = bob.plans.size
        assertEquals(SealedSnapshot.EMPTY, bob.snapshot)
        settle(due - bob.time.nowEpochMillis() + DAY)
        assertEquals(plansWhileLocked, bob.plans.size)
        assertEquals(0, bob.notifier.announced)
        // Unlocked a day late: ready at once.
        bob.shown.value = true
        settle()
        assertEquals(LetterPhase.Ready, bob.snapshot.received.single().phase)
        assertEquals(1, bob.notifier.announced)
    }

    @Test
    fun `a letter whose time has passed where the receiver is opens on arrival`() = runTest {
        val (alice, bob, wire) = pair(receiverZone = ZoneId.of("Pacific/Kiritimati"))
        settle()
        // 2026-01-01 08:00 local: already past in UTC+14 at the test's start (14:00 there), still ahead in London.
        val at = RevealAt.LocalMinute(RevealRule.localMinuteOf(LocalDateTime.of(2026, 1, 1, 8, 0)))
        assertTrue(alice.reveals.send("arrived late", at) is Outcome.Success)
        wire.connect()
        settle()
        assertEquals(LetterPhase.Ready, bob.snapshot.received.single().phase)
    }

    @Test
    fun `sending is validated and bounded`() = runTest {
        val (alice, _, _) = pair()
        settle()
        val (at, _) = nineTomorrow(KOLKATA)
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, alice.reveals.send("   ", at).code())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, alice.reveals.send("late", RevealAt.Moment(START - 1)).code())
        assertEquals(ErrorCode.PROTOCOL_OVERSIZE, alice.reveals.send("a".repeat(2001), at).code())
        repeat(SealedCollection.MAX_OWN) { n ->
            assertTrue(alice.reveals.send("letter $n", at) is Outcome.Success)
            runCurrent()
        }
        settle()
        assertEquals(SealedCollection.MAX_OWN, alice.snapshot.sent.size)
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, alice.reveals.send("one more", at).code())
        // Locked: nothing is sealed.
        alice.shown.value = false
        settle()
        assertEquals(ErrorCode.STORAGE_LOCKED, alice.reveals.send("x", at).code())
    }

    @Test
    fun `the sender may take a letter back, the receiver may delete only what it opened`() = runTest {
        val (alice, bob, wire) = pair()
        settle()
        val (at, due) = nineTomorrow(KOLKATA)
        alice.reveals.send("first", at)
        alice.reveals.send("second", at)
        wire.connect()
        settle()
        val (first, second) = bob.snapshot.received.map { it.id }.let { it[0] to it[1] }
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, bob.reveals.delete(first).code())
        val taken = alice.snapshot.sent.first { it.text == "second" }.id
        assertTrue(alice.reveals.delete(taken) is Outcome.Success)
        settle()
        assertEquals(1, bob.snapshot.received.size)
        val kept = bob.snapshot.received.single().id
        assertTrue(kept == first || kept == second)
        settle(due - bob.time.nowEpochMillis())
        bob.reveals.open(kept)
        assertTrue(bob.reveals.delete(kept) is Outcome.Success)
        settle()
        assertTrue(bob.snapshot.received.isEmpty())
        assertTrue(alice.snapshot.sent.isEmpty())
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, bob.reveals.delete(kept).code())
    }

    @Test
    fun `a sent letter offers take back before its time and an honest delete after it`() = runTest {
        val (alice, _, wire) = pair()
        settle()
        val (at, _) = nineTomorrow(KOLKATA)
        alice.reveals.send("for later", at)
        wire.connect()
        settle()
        assertEquals(false, alice.snapshot.sent.single().mayBeOpen)
        // 09:00 local comes first in UTC+14, fourteen hours before it does in UTC: past that, they may have read it.
        val earliest = RevealRule.earliest(at)
        settle(earliest - SealedLedger.MAY_BE_OPEN_MARGIN_MILLIS - alice.time.nowEpochMillis() - MINUTE)
        assertEquals(false, alice.snapshot.sent.single().mayBeOpen)
        settle(2 * MINUTE)
        assertEquals(true, alice.snapshot.sent.single().mayBeOpen)
        // Still removable from both phones.
        assertTrue(alice.reveals.delete(alice.snapshot.sent.single().id) is Outcome.Success)
    }

    @Test
    fun `hiding notifications withdraws one already posted on the next pass`() = runTest {
        val (_, bob, _) = pair()
        settle()
        assertEquals(0, bob.notifier.cleared)
        bob.notifier.hidden = true
        settle(MINUTE + SECOND)
        assertTrue(bob.notifier.cleared > 0)
    }

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    private companion object {
        /** 2026-01-01T00:00:00Z. */
        const val START = 1_767_225_600_000L
        const val NANOS = 1_000_000L
        const val SECOND = 1_000L
        const val MINUTE = 60 * SECOND
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
        const val SETTLE = 2 * SECOND
        val KOLKATA: ZoneId = ZoneId.of("Asia/Kolkata")
    }
}
