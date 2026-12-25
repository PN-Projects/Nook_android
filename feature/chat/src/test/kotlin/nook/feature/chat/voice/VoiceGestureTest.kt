package nook.feature.chat.voice

import nook.feature.chat.voice.VoiceGesture.Result
import nook.feature.chat.voice.VoiceGesture.State
import org.junit.Assert.assertEquals
import org.junit.Test

/** The hold-to-record microphone (ADR-091): send on release, slide to cancel, slide up to lock, taps too short. */
class VoiceGestureTest {
    private fun gesture() = VoiceGesture(cancelPx = 100f, lockPx = 80f, minMillis = 600)

    @Test
    fun `hold and release sends`() {
        val g = gesture()
        assertEquals(State.Holding(1_000, 0f, 0f), g.press(1_000))
        g.drag(-30f, -20f)
        assertEquals(State.Done(Result.Send), g.release(2_000))
        assertEquals(State.Idle, g.reset())
    }

    @Test
    fun `a quick tap is too short`() {
        val g = gesture()
        g.press(1_000)
        assertEquals(State.Done(Result.TooShort), g.release(1_599))
    }

    @Test
    fun `sliding left past the threshold cancels, and later moves do nothing`() {
        val g = gesture()
        g.press(0)
        assertEquals(State.Holding(0, -99f, 0f), g.drag(-99f, 0f))
        assertEquals(State.Done(Result.Cancel), g.drag(-100f, 0f))
        assertEquals(State.Done(Result.Cancel), g.drag(0f, -200f))
        assertEquals(State.Done(Result.Cancel), g.release(5_000))
    }

    @Test
    fun `sliding up locks, and then a release keeps recording`() {
        val g = gesture()
        g.press(10)
        assertEquals(State.Locked(10), g.drag(-10f, -80f))
        assertEquals(State.Locked(10), g.release(3_000))
        assertEquals(State.Locked(10), g.drag(-500f, 0f))
        assertEquals(3_990L, g.elapsed(4_000))
        assertEquals(State.Done(Result.Send), g.send(4_000))
    }

    @Test
    fun `cancel wins over lock when both thresholds pass at once`() {
        val g = gesture()
        g.press(0)
        assertEquals(State.Done(Result.Cancel), g.drag(-150f, -150f))
    }

    @Test
    fun `hands-free start, then cancel or a send too soon`() {
        val g = gesture()
        assertEquals(State.Locked(0), g.startLocked(0))
        assertEquals(State.Done(Result.Cancel), g.cancel())
        g.reset()
        g.startLocked(0)
        assertEquals(State.Done(Result.TooShort), g.send(100))
    }

    @Test
    fun `presses while busy are ignored, and idle ignores everything but a start`() {
        val g = gesture()
        assertEquals(State.Idle, g.release(0))
        assertEquals(State.Idle, g.drag(-500f, -500f))
        assertEquals(State.Idle, g.send(0))
        assertEquals(State.Idle, g.cancel())
        assertEquals(0L, g.elapsed(99))
        g.press(5)
        assertEquals(State.Holding(5, 0f, 0f), g.press(50))
        assertEquals(State.Holding(5, 0f, 0f), g.startLocked(50))
    }

    @Test
    fun `the hint offset never moves right of the press point`() {
        val g = gesture()
        g.press(0)
        assertEquals(State.Holding(0, 0f, 0f), g.drag(40f, 30f))
    }
}
