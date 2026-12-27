package nook.feature.call.byhand

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** ADR-116, review round 2 L-2: what a person is told about a verified code answered late or not at all. */
@OptIn(ExperimentalCoroutinesApi::class)
class CodeAnswerTest {
    @Test
    fun `a code taken in time is read`() = runTest {
        var marked = 0
        val answer = answerFor(CompletableDeferred(true), backgroundScope, 5.seconds, 1.minutes) { marked++ == 0 }
        assertNull(answer)
        assertEquals(1, marked)
    }

    @Test
    fun `a code not taken, or taken for an exchange that has gone, is another step`() = runTest {
        var marked = false
        val refused = answerFor(CompletableDeferred(false), backgroundScope, 5.seconds, 1.minutes) {
            true.also { marked = it }
        }
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, refused)
        assertFalse(marked)
        val gone = answerFor(CompletableDeferred(true), backgroundScope, 5.seconds, 1.minutes) { false }
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, gone)
    }

    @Test
    fun `a late answer is still checking, and a code taken late is marked read`() = runTest {
        val taken = CompletableDeferred<Boolean>()
        var marked = false
        val answer = answerFor(taken, backgroundScope, 5.seconds, 1.minutes) { true.also { marked = it } }
        assertEquals(ErrorCode.SIGNALING_WAIT_TIMEOUT, answer)
        assertFalse(marked)
        advanceTimeBy(10_000)
        taken.complete(true)
        runCurrent()
        assertTrue(marked)
    }

    @Test
    fun `an answer later than the late bound is forgotten`() = runTest {
        val taken = CompletableDeferred<Boolean>()
        var marked = false
        assertEquals(
            ErrorCode.SIGNALING_WAIT_TIMEOUT,
            answerFor(taken, backgroundScope, 5.seconds, 1.minutes) { true.also { marked = it } },
        )
        advanceTimeBy(120_000)
        taken.complete(true)
        runCurrent()
        assertFalse(marked)
    }
}
