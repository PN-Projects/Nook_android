package nook.feature.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.result.Outcome
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.storage.db.ChatSettingKeys
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.SystemLines
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import nook.feature.chat.pins.PinForget
import nook.feature.chat.pins.messageId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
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

        /** When this pairing began: messages created before it are an earlier pairing's. */
        var pairedAt = 0L
        val chat = ChatEngine(
            transport = end,
            store = store,
            pairing = { ChatPairing(byteArrayOf(1, 2, 3), pairedAt) },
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

    /** [count] messages from A, stored on both phones. */
    private suspend fun TestScope.sent(a: Phone, count: Int): List<String> =
        List(count) { (a.chat.send("note $it") as Outcome.Success).value }.also { settle() }

    @Test
    fun `partner pins are announced once each, at most three at a time and three an hour`() = runTest {
        val pipe = FakeChatPipe().apply { features = FEATURES }
        val a = Phone(this, pipe.offerer, 1)
        val b = Phone(this, pipe.responder, 2)
        pipe.connect()
        settle()
        val pins = sent(a, 9)
        assertTrue(b.chat.announcePins(pins.take(2)) is Outcome.Success)
        assertEquals(listOf(SystemLines.PIN_PARTNER, SystemLines.PIN_PARTNER), b.lines())
        b.chat.announcePins(pins.take(2))
        assertEquals("the same pins again add nothing", 2, b.lines().size)
        b.chat.announcePins(pins.take(5))
        assertEquals("three new pins, but one line left in this hour", 3, b.lines().size)
        b.chat.announcePins(pins.take(6))
        assertEquals("no line left in this hour", 3, b.lines().size)
        b.chat.announcePins(pins.take(5))
        assertEquals("pins already remembered stay quiet in the next hour too", 3, b.lines().size)
        advanceTimeBy(1.hours)
        runCurrent()
        b.chat.announcePins(pins)
        assertEquals("three new pins at once in a new hour: three lines", 6, b.lines().size)
        b.chat.announcePins(listOf("not an id", ""))
        assertEquals("malformed identifiers add nothing", 6, b.lines().size)
        val lines = b.store.messages.values.filter { it.kind == MessageKind.System }
        assertTrue(lines.all { it.state == MessageState.Delivered && it.direction == Direction.Outgoing })
        assertTrue("the lines are local", a.store.incoming().none { it.kind == MessageKind.System })
    }

    @Test
    fun `pins naming a message not held in this pairing write no line`() = runTest {
        // Security review H1 and L2: a partner can never make lines appear for messages that are not this pairing's.
        val pipe = FakeChatPipe().apply { features = FEATURES }
        val a = Phone(this, pipe.offerer, 1)
        val b = Phone(this, pipe.responder, 2)
        pipe.connect()
        settle()
        val (deleted, earlier) = sent(a, 2)
        assertTrue(a.chat.delete(deleted) is Outcome.Success)
        settle()
        val ownLine = (b.chat.notePinned() as Outcome.Success).value
        val random = Random(9)
        b.chat.announcePins(listOf(deleted, ownLine, messageId(random), messageId(random)))
        assertEquals("only b's own line", listOf(SystemLines.PIN_MINE), b.lines())
        // The same phones paired again later: what came before belongs to the earlier pairing.
        b.pairedAt = SchedulerClock(testScheduler).nowEpochMillis() + 1.hours.inWholeMilliseconds
        b.chat.announcePins(listOf(earlier))
        assertEquals(listOf(SystemLines.PIN_MINE), b.lines())
        assertEquals(null, b.store.settings[ChatSettingKeys.PINS_ANNOUNCED])
    }

    @Test
    fun `a pinned message removed when it disappeared is noted for its pin to go`() = runTest {
        // Review L1: the note is written with the removal, so a lost unpin is retried by the pin keeper.
        val pipe = FakeChatPipe().apply { features = FEATURES }
        val a = Phone(this, pipe.offerer, 1)
        val b = Phone(this, pipe.responder, 2)
        pipe.connect()
        settle()
        a.chat.setDisappearTimer(TIMER_SECONDS)
        settle()
        val (pinned, plain) = sent(a, 2)
        a.store.pinned += pinned
        advanceTimeBy((TIMER_SECONDS * 2 + 1).seconds)
        runCurrent()
        assertEquals(null, a.store.messages[pinned])
        assertEquals(null, a.store.messages[plain])
        assertEquals(listOf(pinned), PinForget.decode(a.store.settings[ChatSettingKeys.PINS_TO_FORGET]))
        assertTrue("both reported gone", a.gone.containsAll(listOf(pinned, plain)))
        assertEquals("b holds no pin of it", null, b.store.settings[ChatSettingKeys.PINS_TO_FORGET])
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
        /** Longer than a settle, so the messages are still there when one is marked pinned. */
        const val TIMER_SECONDS = 600
        val SETTLE = 60.seconds
        const val FEATURES = ProtocolFeatures.SHARED_SYNC or ProtocolFeatures.ATTACHMENTS
    }
}
