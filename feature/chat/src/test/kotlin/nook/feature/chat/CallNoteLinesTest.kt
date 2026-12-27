package nook.feature.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.result.Outcome
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.storage.db.CallNoteLimits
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
import kotlin.time.Duration.Companion.seconds

/**
 * ADR-114 over the real chat engines and the fake pipe: a finished call note gets one local "Call note" line, tied
 * to it in the same transaction; the line is an own Delivered System row that never travels; a second pass writes
 * nothing again; a pass writes at most [CallNoteLimits.LINES_PER_PASS] lines; and the line shows only on an own row.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CallNoteLinesTest {
    private class Phone(test: TestScope, end: FakeChatPipe.End, seed: Long) {
        val store = MemoryChatStore()
        val chat = ChatEngine(
            transport = end,
            store = store,
            pairing = { ChatPairing(byteArrayOf(1, 2, 3), 0L) },
            random = SeededRandomSource(seed),
            clock = SchedulerClock(test.testScheduler),
            scope = test.backgroundScope,
            shareTypingAndRead = { true },
            onIncoming = {},
            onQueuedApart = {},
            onGone = {},
        ).also { it.start() }

        fun lines() = store.messages.values.filter { it.kind == MessageKind.System }
    }

    private fun TestScope.settle() {
        advanceTimeBy(60.seconds)
        runCurrent()
    }

    @Test
    fun `a finished note gets one local line tied to it that never reaches the partner`() = runTest {
        val pipe = FakeChatPipe().apply { features = FEATURES }
        val a = Phone(this, pipe.offerer, 1)
        val b = Phone(this, pipe.responder, 2)
        pipe.connect()
        settle()
        a.store.callNotes["note-1"] = null
        assertEquals("1", (a.chat.lineCallNotes() as Outcome.Success).value)
        settle()
        val line = a.lines().single()
        assertEquals(SystemLines.CALL_NOTE, line.body)
        assertEquals(Direction.Outgoing, line.direction)
        assertEquals("never queued, so the outbox never sends it", MessageState.Delivered, line.state)
        assertEquals(line.id, a.store.callNotes["note-1"])
        assertEquals(0, a.store.waiting())
        assertTrue("nothing about the note travels", b.store.messages.isEmpty())
        assertEquals("a second pass writes nothing", "0", (a.chat.lineCallNotes() as Outcome.Success).value)
        assertEquals(1, a.lines().size)
    }

    @Test
    fun `one pass writes a bounded number of lines and the next pass the rest`() = runTest {
        val pipe = FakeChatPipe().apply { features = FEATURES }
        val a = Phone(this, pipe.offerer, 1)
        val total = CallNoteLimits.LINES_PER_PASS + 3
        repeat(total) { a.store.callNotes["note-%03d".format(it)] = null }
        assertEquals(CallNoteLimits.LINES_PER_PASS.toString(), (a.chat.lineCallNotes() as Outcome.Success).value)
        assertEquals("3", (a.chat.lineCallNotes() as Outcome.Success).value)
        assertEquals(total, a.lines().size)
        assertTrue(a.store.callNotes.values.all { it != null })
        assertEquals("one line per note", total, a.store.callNotes.values.toSet().size)
    }

    @Test
    fun `removing a line removes its note`() = runTest {
        val pipe = FakeChatPipe().apply { features = FEATURES }
        val a = Phone(this, pipe.offerer, 1)
        a.store.callNotes["note"] = null
        a.chat.lineCallNotes()
        val line = a.lines().single().id
        a.store.transaction { it.remove(line) }
        assertNull(a.store.callNotes["note"])
        assertTrue(a.store.callNotes.isEmpty())
    }

    @Test
    fun `the call note line shows only on an own row`() {
        assertEquals(R.string.chat_line_call_note, systemLineText(SystemLines.CALL_NOTE, mine = true))
        assertNull("a partner can never make one appear", systemLineText(SystemLines.CALL_NOTE, mine = false))
        assertTrue(opensCallNote(SystemLines.CALL_NOTE, mine = true))
        assertTrue(!opensCallNote(SystemLines.CALL_NOTE, mine = false))
        assertTrue(!opensCallNote(SystemLines.PIN_MINE, mine = true))
    }

    private companion object {
        const val FEATURES = ProtocolFeatures.SHARED_SYNC or ProtocolFeatures.ATTACHMENTS
    }
}
