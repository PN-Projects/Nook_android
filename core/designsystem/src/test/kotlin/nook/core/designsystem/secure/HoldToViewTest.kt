package nook.core.designsystem.secure

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-MEDIA-12, ADR-101: shown only while held; letting go closes; the timed reveal closes when its time is up. */
class HoldToViewTest {

    @Test
    fun `press shows, release closes`() {
        val held = HoldToView.Covered.press()
        assertEquals(HoldToView.Held, held)
        assertTrue(held.visible)
        assertEquals(HoldToView.Closed, held.release())
        assertFalse(HoldToView.Covered.visible)
        assertFalse(HoldToView.Closed.visible)
    }

    @Test
    fun `releasing before anything was held changes nothing`() {
        assertEquals(HoldToView.Covered, HoldToView.Covered.release())
        assertEquals(HoldToView.Covered, HoldToView.Covered.tick(Long.MAX_VALUE))
    }

    @Test
    fun `closed is final`() {
        val closed = HoldToView.Closed
        assertEquals(closed, closed.press())
        assertEquals(closed, closed.release())
        assertEquals(closed, closed.reveal(0, HoldToView.TIMED_MILLIS))
        assertEquals(closed, closed.tick(0))
        listOf(HoldToView.Covered, HoldToView.Held, HoldToView.Timed(5)).forEach {
            assertEquals(closed, it.close())
        }
    }

    @Test
    fun `the timed reveal shows for its time, then closes`() {
        val timed = HoldToView.Covered.reveal(1_000, HoldToView.TIMED_MILLIS)
        assertEquals(HoldToView.Timed(11_000), timed)
        assertTrue(timed.visible)
        assertEquals(timed, timed.tick(10_999))
        assertEquals(HoldToView.Closed, timed.tick(11_000))
        assertEquals("a finger on a timed reveal does not end it", timed, timed.press().release())
    }

    @Test
    fun `the timed reveal is bounded and starts only from covered`() {
        assertEquals(HoldToView.Timed(HoldToView.MAX_TIMED_MILLIS), HoldToView.Covered.reveal(0, Long.MAX_VALUE))
        assertEquals(HoldToView.Timed(0), HoldToView.Covered.reveal(0, -5))
        assertEquals(HoldToView.Held, HoldToView.Held.reveal(0, HoldToView.TIMED_MILLIS))
    }

    @Test
    fun `any sequence of events ends closed or stays bounded, and closes at most once`() {
        val random = java.util.Random(7)
        repeat(1_000) {
            var state: HoldToView = HoldToView.Covered
            var closings = 0
            var now = 0L
            repeat(20) {
                val before = state
                now += random.nextInt(5_000)
                state = when (random.nextInt(5)) {
                    0 -> state.press()
                    1 -> state.release()
                    2 -> state.reveal(now, HoldToView.TIMED_MILLIS)
                    3 -> state.tick(now)
                    else -> state
                }
                if (before != HoldToView.Closed && state == HoldToView.Closed) closings++
                if (state is HoldToView.Timed) {
                    assertTrue(state.untilMillis <= now + HoldToView.MAX_TIMED_MILLIS)
                }
            }
            assertTrue(closings <= 1)
        }
    }
}
