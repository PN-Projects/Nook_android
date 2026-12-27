package nook.feature.call.notes

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.storage.db.CallNoteLimits
import nook.core.testing.SeededRandomSource
import nook.feature.call.mode.CallMode
import nook.feature.call.mode.CallModeState
import nook.feature.call.mode.SleepTimerOption
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADR-114: call notes are offered only in a running Standard call, their text is bounded and well formed, one call has
 * one note (saved again in place, deleted by empty text), the end of a call starts a new note next time, and the chat
 * line pass runs only while no call is active and storage is open, again at each unlock. Nothing here can send: the
 * notes feature has no transport at all.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CallNotesTest {
    private class FakeStore : CallNoteStore {
        val notes = LinkedHashMap<String, String>()
        var locked = false

        override suspend fun create(id: String, body: String, at: Long): Outcome<Unit> = guarded {
            check(id !in notes) { "unique" }
            notes[id] = body
        }

        override suspend fun update(id: String, body: String, at: Long): Outcome<Boolean> = guarded {
            (id in notes).also { if (it) notes[id] = body }
        }

        override suspend fun read(id: String): Outcome<String?> = guarded { notes[id] }

        override suspend fun delete(id: String): Outcome<Unit> = guarded { notes.remove(id) }

        private fun <T> guarded(block: () -> T): Outcome<T> =
            if (locked) failure(ErrorCode.STORAGE_LOCKED) else Outcome.Success(block())
    }

    private class Clock : NookClock {
        override fun nowEpochMillis() = 1_000L

        override fun monotonicNanos() = 0L

        override fun bootElapsedMillis() = 0L
    }

    private class Harness(test: TestScope) {
        val store = FakeStore()
        val modes = MutableStateFlow<CallModeState>(CallModeState.Running(CallMode.Standard))
        val inCall = MutableStateFlow(true)
        val unlocked = MutableStateFlow(true)
        var passes = 0
        val notes = CallNotes(
            store = store,
            lines = CallNoteLines {
                passes++
                Outcome.Success("0")
            },
            random = SeededRandomSource(7),
            clock = Clock(),
            modes = modes,
            inCall = inCall,
            unlocked = unlocked,
            scope = test.backgroundScope,
        ).also { it.start() }
    }

    @Test
    fun `notes are offered only in a running standard call`() {
        assertTrue(CallNotePolicy.available(CallModeState.Running(CallMode.Standard)))
        assertFalse("never in a Private call", CallNotePolicy.available(CallModeState.Running(CallMode.Private)))
        val sleep = CallModeState.Running(CallMode.Sleep, SleepTimerOption.Off)
        assertFalse("never in a Sleep call", CallNotePolicy.available(sleep))
        assertFalse(CallNotePolicy.available(CallModeState.Idle))
        assertFalse(CallNotePolicy.available(CallModeState.Armed(CallMode.Standard, 0)))
    }

    @Test
    fun `note text is bounded in characters, not units, and well formed`() {
        val full = "a".repeat(CallNoteLimits.MAX_CHARS)
        assertNull(CallNoteText.problem(full))
        assertEquals(CallNoteProblem.TooLong, CallNoteText.problem(full + "a"))
        val hearts = "\uD83D\uDC9C".repeat(CallNoteLimits.MAX_CHARS)
        assertNull("an emoji is one character", CallNoteText.problem(hearts))
        assertEquals(CallNoteProblem.TooLong, CallNoteText.problem(hearts + "a"))
        assertNull("line breaks and tabs are kept", CallNoteText.problem("one\n\ttwo"))
        assertEquals(CallNoteProblem.Characters, CallNoteText.problem("lone \uD83D surrogate"))
        assertEquals(CallNoteProblem.Characters, CallNoteText.problem("bidi \u202E override"))
        assertEquals(CallNoteProblem.Characters, CallNoteText.problem("bell \u0007"))
        val clamped = CallNoteText.clamp(hearts + "tail")
        assertEquals(CallNoteLimits.MAX_CHARS, clamped.codePointCount(0, clamped.length))
        assertNull(CallNoteText.problem(clamped))
    }

    @Test
    fun `pasted CRLF and a pair split by the field's trim are stored, not refused`() = runTest {
        // Security review: both used to fail as "Characters" behind a message that blamed the lock.
        assertEquals("one\ntwo\nthree", CallNoteText.normalise("one\r\ntwo\rthree"))
        val split = "a".repeat(CallNoteLimits.MAX_CHARS - 1) + "\uD83D"
        assertEquals("a".repeat(CallNoteLimits.MAX_CHARS - 1), CallNoteText.normalise(split))
        assertNull(CallNoteText.problem(CallNoteText.normalise(split)))
        assertEquals(
            "a lone surrogate inside is still refused",
            CallNoteProblem.Characters,
            CallNoteText.problem(CallNoteText.normalise("lone \uD83D surrogate")),
        )
        assertEquals("nothing else changes", "\uD83D\uDC9C\ttab", CallNoteText.normalise("\uD83D\uDC9C\ttab"))
        val h = Harness(this)
        runCurrent()
        assertTrue(h.notes.save("pasted\r\nlines") is Outcome.Success)
        assertEquals("pasted\nlines", h.store.notes.values.single())
        assertTrue(h.notes.save(split) is Outcome.Success)
        assertEquals(CallNoteLimits.MAX_CHARS - 1, h.store.notes.values.single().length)
    }

    @Test
    fun `one call keeps one note, saved in place and deleted by empty text`() = runTest {
        val h = Harness(this)
        runCurrent()
        assertEquals("", (h.notes.open() as Outcome.Success).value)
        assertTrue(h.notes.save("first") is Outcome.Success)
        assertTrue(h.notes.save("second") is Outcome.Success)
        assertEquals(1, h.store.notes.size)
        assertEquals("second", (h.notes.open() as Outcome.Success).value)
        assertTrue(h.notes.save("   ") is Outcome.Success)
        assertTrue("empty text deletes it", h.store.notes.isEmpty())
        assertTrue(h.notes.save("again") is Outcome.Success)
        assertEquals(1, h.store.notes.size)
    }

    @Test
    fun `the end of a call starts a new note next time`() = runTest {
        val h = Harness(this)
        runCurrent()
        h.notes.save("call one")
        h.inCall.value = false
        runCurrent()
        h.inCall.value = true
        runCurrent()
        assertEquals("", (h.notes.open() as Outcome.Success).value)
        h.notes.save("call two")
        assertEquals(listOf("call one", "call two"), h.store.notes.values.toList())
    }

    @Test
    fun `nothing is written outside a standard call or over the bound`() = runTest {
        val h = Harness(this)
        runCurrent()
        h.modes.value = CallModeState.Running(CallMode.Private)
        runCurrent()
        assertTrue(h.notes.save("private") is Outcome.Failure)
        assertTrue(h.notes.open() is Outcome.Failure)
        h.modes.value = CallModeState.Running(CallMode.Standard)
        runCurrent()
        assertTrue(h.notes.save("a".repeat(CallNoteLimits.MAX_CHARS + 1)) is Outcome.Failure)
        assertTrue(h.store.notes.isEmpty())
    }

    @Test
    fun `a locked store refuses and a later save still works`() = runTest {
        val h = Harness(this)
        runCurrent()
        h.store.locked = true
        assertEquals(ErrorCode.STORAGE_LOCKED, (h.notes.save("x") as Outcome.Failure).error.code)
        h.store.locked = false
        assertTrue(h.notes.save("x") is Outcome.Success)
        assertEquals(1, h.store.notes.size)
    }

    @Test
    fun `chat lines are written only with no call and storage open, again at each unlock`() = runTest {
        val h = Harness(this)
        runCurrent()
        assertEquals("not during a call", 0, h.passes)
        h.inCall.value = false
        runCurrent()
        assertEquals(1, h.passes)
        h.unlocked.value = false
        runCurrent()
        assertEquals(1, h.passes)
        h.unlocked.value = true
        runCurrent()
        assertEquals("again at the next unlock", 2, h.passes)
    }
}
