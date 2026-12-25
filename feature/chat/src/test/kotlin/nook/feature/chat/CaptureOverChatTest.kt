package nook.feature.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.CaptureKind
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.SystemLines
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Capture notices ride the chat ratchet as chat type 15 behind Caps bit 28 (ADR-101, FR-MEDIA-11): the real
 * post-quantum ratchet, both chat engines and the fake pipe. A notice is a chat line on both phones, delivered like a
 * message; it never goes to a partner that did not announce the bit (an older build would end the session on the
 * unknown type); at most one per kind waits; and a flood arriving at the partner is one line.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CaptureOverChatTest {

    private class Phone(test: TestScope, end: FakeChatPipe.End, seed: Long) {
        val store = MemoryChatStore()
        var pairing: ChatPairing? = ChatPairing(byteArrayOf(1, 2, 3), 0)

        /** StorageSession.contentShown as the engine reads it on each capture notice. */
        var shown: () -> Boolean = { true }
        var incoming = 0
        var apart = 0
        val chat = ChatEngine(
            transport = end,
            store = store,
            pairing = { pairing },
            random = SeededRandomSource(seed),
            clock = SchedulerClock(test.testScheduler),
            scope = test.backgroundScope,
            shareTypingAndRead = { true },
            onIncoming = { incoming += it },
            onQueuedApart = { apart++ },
            contentShown = { shown() },
        ).also { it.start() }

        fun lines(direction: Direction) =
            store.messages.values.filter { it.kind == MessageKind.System && it.direction == direction }
    }

    private fun TestScope.settle(by: Duration = SETTLE) {
        advanceTimeBy(by)
        runCurrent()
    }

    @Test
    fun `a notice is a line on both phones and delivered like a message`() = runTest {
        val pipe = FakeChatPipe().apply { features = WITH_BIT }
        val a = Phone(this, pipe.offerer, 1)
        val b = Phone(this, pipe.responder, 2)
        pipe.connect()
        settle()
        val id = (a.chat.noteCapture(CaptureKind.Screenshot) as Outcome.Success).value
        settle()
        val mine = a.lines(Direction.Outgoing).single()
        assertEquals(id, mine.id)
        assertEquals(SystemLines.CAPTURE_SCREENSHOT, mine.body)
        assertTrue("stored by the partner", mine.state == MessageState.Delivered || mine.state == MessageState.Read)
        val theirs = b.lines(Direction.Incoming).single()
        assertEquals(id, theirs.id)
        assertEquals(SystemLines.CAPTURE_SCREENSHOT, theirs.body)
        assertEquals(1, b.incoming)
        assertTrue(pipe.offerer.aborted.isEmpty() && pipe.responder.aborted.isEmpty())
    }

    @Test
    fun `nothing goes to a partner that did not announce the bit, and it waits for one that does`() = runTest {
        val pipe = FakeChatPipe().apply { features = WITHOUT_BIT }
        val a = Phone(this, pipe.offerer, 1)
        val b = Phone(this, pipe.responder, 2)
        pipe.connect()
        settle()
        a.chat.noteCapture(CaptureKind.Recording)
        settle()
        assertTrue("no line reached the partner", b.lines(Direction.Incoming).isEmpty())
        assertEquals(MessageState.Queued, a.lines(Direction.Outgoing).single().state)
        assertTrue("an older partner's session never ends over it", pipe.responder.aborted.isEmpty())
        // Best effort, not something the person wrote: it never starts a delivery hold nor shows as waiting.
        assertEquals(0, (a.store.transaction { it.undeliveredCount() } as Outcome.Success).value)
        assertEquals(0, a.store.waiting())

        pipe.disconnect()
        settle()
        pipe.features = WITH_BIT
        pipe.connect()
        settle()
        assertEquals(SystemLines.CAPTURE_RECORDING, b.lines(Direction.Incoming).single().body)
        assertTrue(a.lines(Direction.Outgoing).single().state != MessageState.Queued)
    }

    @Test
    fun `at most one notice of each kind waits, and it never alerts a closed Nook`() = runTest {
        val pipe = FakeChatPipe().apply { features = WITH_BIT }
        val a = Phone(this, pipe.offerer, 1)
        Phone(this, pipe.responder, 2)
        val first = (a.chat.noteCapture(CaptureKind.Screenshot) as Outcome.Success).value
        val again = (a.chat.noteCapture(CaptureKind.Screenshot) as Outcome.Success).value
        val other = (a.chat.noteCapture(CaptureKind.Recording) as Outcome.Success).value
        settle()
        assertTrue(first.isNotEmpty() && other.isNotEmpty())
        assertEquals("a second screenshot adds nothing while one waits", "", again)
        assertEquals(2, a.lines(Direction.Outgoing).size)
        assertEquals(0, a.apart)
        pipe.connect()
        settle()
        val next = (a.chat.noteCapture(CaptureKind.Screenshot) as Outcome.Success).value
        assertTrue("once delivered, a new one may be queued", next.isNotEmpty())
    }

    @Test
    fun `a flood is one line at the partner, and a later one is a new line`() = runTest {
        val pipe = FakeChatPipe().apply { features = WITH_BIT }
        val a = Phone(this, pipe.offerer, 1)
        val b = Phone(this, pipe.responder, 2)
        pipe.connect()
        settle()
        // Each one is delivered before the next is noted, all within the partner's one-minute window.
        repeat(3) {
            a.chat.noteCapture(CaptureKind.Screenshot)
            settle(5.seconds)
        }
        assertEquals(3, a.lines(Direction.Outgoing).size)
        assertTrue("all acknowledged", a.lines(Direction.Outgoing).all { it.state != MessageState.Queued })
        assertTrue(a.lines(Direction.Outgoing).all { it.state != MessageState.Sent })
        assertEquals("within a minute: one line", 1, b.lines(Direction.Incoming).size)
        advanceTimeBy(2.minutes)
        a.chat.noteCapture(CaptureKind.Screenshot)
        settle()
        assertEquals(2, b.lines(Direction.Incoming).size)
    }

    @Test
    fun `a partner can never edit, delete or react to a capture line`() = runTest {
        val pipe = FakeChatPipe().apply { features = WITH_BIT }
        val a = Phone(this, pipe.offerer, 1)
        val b = Phone(this, pipe.responder, 2)
        pipe.connect()
        settle()
        val id = (a.chat.noteCapture(CaptureKind.Screenshot) as Outcome.Success).value
        val control = (a.chat.send("hi") as Outcome.Success).value
        settle()
        assertTrue("own lines are immutable", a.chat.edit(id, SystemLines.RESTORE_DONE) is Outcome.Failure)
        assertTrue(a.chat.react(id, "x") is Outcome.Failure)

        // A modified build: its row is no longer a System line, so it sends an Edit and a Reaction to the id.
        a.store.messages[id] = a.store.messages.getValue(id).copy(kind = MessageKind.Text)
        assertTrue(a.chat.edit(id, SystemLines.RESTORE_IDENTITY_CHANGED) is Outcome.Success)
        assertTrue(a.chat.react(id, "x") is Outcome.Success)
        assertTrue(a.chat.edit(control, "hey") is Outcome.Success)
        settle()
        assertEquals("edits do travel", "hey", b.store.messages.getValue(control).body)
        val line = b.lines(Direction.Incoming).single()
        assertEquals(SystemLines.CAPTURE_SCREENSHOT, line.body)
        assertTrue(!line.edited)
        assertTrue(b.store.reactions.keys.none { it.first == id })

        assertTrue(a.chat.delete(id) is Outcome.Success)
        settle()
        val kept = b.lines(Direction.Incoming).single()
        assertEquals(SystemLines.CAPTURE_SCREENSHOT, kept.body)
        assertTrue(!kept.deleted)
    }

    @Test
    fun `no notice without a verified partner`() = runTest {
        val pipe = FakeChatPipe().apply { features = WITH_BIT }
        val a = Phone(this, pipe.offerer, 1)
        a.pairing = null
        val result = a.chat.noteCapture(CaptureKind.Screenshot)
        assertEquals(ErrorCode.PEER_NO_PARTNER, (result as Outcome.Failure).error.code)
        assertTrue(a.lines(Direction.Outgoing).isEmpty())
        a.store.locked = true
        a.pairing = ChatPairing(byteArrayOf(1, 2, 3), 0)
        assertTrue(a.chat.noteCapture(CaptureKind.Screenshot) is Outcome.Failure)
        assertNull(a.lines(Direction.Outgoing).firstOrNull())
    }

    @Test
    fun `nothing is queued while content is veiled or locked, and a notice while shown still is`() = runTest {
        val pipe = FakeChatPipe().apply { features = WITH_BIT }
        val a = Phone(this, pipe.offerer, 1)
        val b = Phone(this, pipe.responder, 2)
        pipe.connect()
        settle()
        // Integration review L2: veiled (a delivery hold behind the lock screen): storage open, content hidden.
        a.shown = { false }
        CaptureKind.entries.forEach { kind ->
            val refused = a.chat.noteCapture(kind)
            assertEquals(ErrorCode.STORAGE_LOCKED, (refused as Outcome.Failure).error.code)
        }
        // Locked: storage closed as well.
        a.store.locked = true
        CaptureKind.entries.forEach { assertTrue(a.chat.noteCapture(it) is Outcome.Failure) }
        settle()
        assertTrue("nothing stored", a.lines(Direction.Outgoing).isEmpty())
        assertTrue("nothing reached the partner", b.lines(Direction.Incoming).isEmpty())

        // Unlocked and shown again: dropped notices were not kept, and a new one still goes.
        a.store.locked = false
        a.shown = { true }
        settle()
        assertTrue("refused notices are dropped, not queued for later", a.lines(Direction.Outgoing).isEmpty())
        val id = (a.chat.noteCapture(CaptureKind.Recording) as Outcome.Success).value
        settle()
        assertEquals(id, a.lines(Direction.Outgoing).single().id)
        assertEquals(SystemLines.CAPTURE_RECORDING, b.lines(Direction.Incoming).single().body)
    }

    @Test
    fun `a lock that lands between the check and the write stores nothing`() = runTest {
        val pipe = FakeChatPipe().apply { features = WITH_BIT }
        val a = Phone(this, pipe.offerer, 1)
        // Shown at the first check, hidden by the time the transaction writes: the race of integration review L2.
        var reads = 0
        a.shown = { reads++ == 0 }
        val result = a.chat.noteCapture(CaptureKind.Recording)
        assertEquals(ErrorCode.STORAGE_LOCKED, (result as Outcome.Failure).error.code)
        assertEquals("checked again inside the transaction", 2, reads)
        settle()
        assertTrue(a.lines(Direction.Outgoing).isEmpty())
    }

    private companion object {
        val SETTLE = 60.seconds
        const val WITHOUT_BIT = ProtocolFeatures.SHARED_SYNC or ProtocolFeatures.ATTACHMENTS
        const val WITH_BIT = WITHOUT_BIT or ProtocolFeatures.CAPTURE_NOTICE
    }
}
