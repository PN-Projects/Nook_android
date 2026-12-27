package nook.app.perf

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** ADR-111: the debug jank log reports numbers once per window and starts each window afresh. */
class FrameTallyTest {
    @Test
    fun `a summary comes once per window with the counts and the slowest frame`() {
        val tally = FrameTally(window = 4)
        assertNull(tally.record(8_000_000, jank = false))
        assertNull(tally.record(40_000_000, jank = true))
        assertNull(tally.record(16_000_000, jank = false))
        assertEquals(FrameTally.Summary(frames = 4, janky = 2, worstMillis = 40), tally.record(33_000_000, jank = true))
        // The next window starts from zero.
        repeat(3) { assertNull(tally.record(5_000_000, jank = false)) }
        assertEquals(FrameTally.Summary(frames = 4, janky = 0, worstMillis = 5), tally.record(1_000_000, jank = false))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `an empty window is refused`() {
        FrameTally(window = 0)
    }
}
