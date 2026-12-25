package nook.feature.watch.subtitle

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The session's own subtitle file (ADR-105): loaded once, delay steps, refusals, gone when the session ends. */
@OptIn(ExperimentalCoroutinesApi::class)
class OwnSubtitlesTest {
    private val file = "1\n00:00:01,000 --> 00:00:02,000\nHello\n"

    @Test
    fun `a loaded file shows at once with no delay and the film's own subtitles go off`() = runTest {
        val own = OwnSubtitles(this, StandardTestDispatcher(testScheduler))
        var embeddedOff = false
        own.load({ SubtitleParser.parseText(file) }) { embeddedOff = true }
        assertTrue(own.ui.value.loading)
        advanceUntilIdle()
        val ui = own.ui.value
        assertTrue(ui.shown && !ui.loading && embeddedOff)
        assertEquals(0L, ui.delayMillis)
        assertEquals("Hello", ui.track!!.textAt(1_000, ui.delayMillis))
    }

    @Test
    fun `the delay moves in 100 ms steps and a new file starts from no delay`() = runTest {
        val own = OwnSubtitles(this, StandardTestDispatcher(testScheduler))
        own.load({ SubtitleParser.parseText(file) }) {}
        advanceUntilIdle()
        repeat(3) { own.shift(later = true) }
        assertEquals(300L, own.ui.value.delayMillis)
        assertNull(own.ui.value.track!!.textAt(1_200, own.ui.value.delayMillis))
        assertEquals("Hello", own.ui.value.track!!.textAt(1_300, own.ui.value.delayMillis))
        repeat(100) { own.shift(later = false) }
        assertEquals(SubtitleDelay.MIN_MILLIS, own.ui.value.delayMillis)
        own.load({ SubtitleParser.parseText(file) }) {}
        advanceUntilIdle()
        assertEquals(0L, own.ui.value.delayMillis)
    }

    @Test
    fun `a refused file keeps what showed and says why`() = runTest {
        val own = OwnSubtitles(this, StandardTestDispatcher(testScheduler))
        own.load({ SubtitleParser.parseText(file) }) {}
        advanceUntilIdle()
        own.load({ SubtitleResult.Refused(SubtitleProblem.NotText) }) {}
        advanceUntilIdle()
        assertEquals(SubtitleProblem.NotText, own.ui.value.problem)
        assertTrue(own.ui.value.shown)
        own.clearProblem()
        assertNull(own.ui.value.problem)
    }

    @Test
    fun `the session's end drops the file and a read still running`() = runTest {
        val own = OwnSubtitles(this, StandardTestDispatcher(testScheduler))
        own.load({ SubtitleParser.parseText(file) }) {}
        own.clear()
        advanceUntilIdle()
        assertNull(own.ui.value.track)
        assertFalse(own.ui.value.shown || own.ui.value.loading)
        own.show(true)
        assertFalse(own.ui.value.shown)
    }
}
