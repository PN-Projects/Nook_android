package nook.feature.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.result.Outcome
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.SystemLines
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import nook.feature.chat.pins.messageId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * ADR-108 over the real chat engines and the fake pipe: pin lines are local rows that never travel (the shared pins
 * collection carries the pin itself), a partner's pins are announced once each and at most three at a time, and the
 * engine reports every message that went away (own delete, partner delete) so pins and stars follow it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PinLinesOverChatTest {

    private class Phone(test: TestScope, end: FakeChatPipe.End, seed: Long) {
        val store = MemoryChatStore()
        val gone = mutableListOf<String>()
        val chat = ChatEngine(
            transport = end,
            store = store,
            pairing = { ChatPairing(byteArrayOf(1, 2, 3), 0) },
            random = SeededRandomSource(seed),
            clock = SchedulerClock(test.testScheduler),
            scope = test.backgroundScope,
            shareTypingAndRead = { true },
            onIncoming = {},
            onQueuedApart = {},
            onGone = { gone += it },
        ).also { it.start() }

        fun lines(): List<String?> = store.messages.values.filter { it.kind == MessageKind.System }.map { it.body }
    }

    private fun TestScope.settle(by: Duration = SETTLE) {
        advanceTimeBy(by)
        runCurrent()
    }

    @Test
    fun `an own pin line is a delivered local row that never reaches the partner`() = runTest {
        val pipe = FakeChatPipe().apply { features = FEATURES }
        val a = Phone(this, pipe.offerer, 1)
        val b = Phone(this, pipe.responder, 2)
        pipe.connect()
        settle()
        val id = (a.chat.notePinned() as Outcome.Success).value
        settle()
        val row = a.store.messages.getValue(id)
        assertEquals(SystemLines.PIN_MINE, row.body)
        assertEquals(Direction.Outgoing, row.direction)
        assertEquals("never queued, so the outbox never sends it", MessageState.Delivered, row.state)
        assertEquals(0, a.store.waiting())
        assertTrue("nothing about the pin travels as chat", b.store.messages.isEmpty())
    }

    @Test
    fun `partner pins are announced once each and at most three at a time`() = runTest {
        val pipe = FakeChatPipe().apply { features = FEATURES }
        val a = Phone(this, pipe.offerer, 1)
        val random = Random(7)
        val pins = List(5) { messageId(random) }
        assertTrue(a.chat.announcePins(pins.take(2)) is Outcome.Success)
        assertEquals(listOf(SystemLines.PIN_PARTNER, SystemLines.PIN_PARTNER), a.lines())
        a.chat.announcePins(pins.take(2))
        assertEquals("the same pins again add nothing", 2, a.lines().size)
        a.chat.announcePins(pins)
        assertEquals("three new pins, one line each", 5, a.lines().size)
        a.chat.announcePins(pins + List(6) { messageId(random) })
        assertEquals("six new pins at once: at most three lines", 8, a.lines().size)
        a.chat.announcePins(listOf("not an id", ""))
        assertEquals("malformed identifiers add nothing", 8, a.lines().size)
        assertTrue(a.store.messages.values.all { it.state == MessageState.Delivered })
    }

    @Test
    fun `a message deleted on either phone is reported gone on both`() = runTest {
        val pipe = FakeChatPipe().apply { features = FEATURES }
        val a = Phone(this, pipe.offerer, 1)
        val b = Phone(this, pipe.responder, 2)
        pipe.connect()
        settle()
        val first = (a.chat.send("first") as Outcome.Success).value
        val second = (a.chat.send("second") as Outcome.Success).value
        settle()
        assertTrue(a.chat.delete(first) is Outcome.Success)
        settle()
        assertEquals(listOf(first), a.gone)
        assertEquals(listOf(first), b.gone)
        assertTrue(b.store.messages.getValue(first).deleted)
        assertTrue(b.chat.delete(second) is Outcome.Success)
        settle()
        assertEquals("a delete on the other phone is reported there too", listOf(first, second), b.gone)
    }

    private companion object {
        val SETTLE = 60.seconds
        const val FEATURES = ProtocolFeatures.SHARED_SYNC or ProtocolFeatures.ATTACHMENTS
    }
}
