package nook.core.rtc

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatPacerTest {
    @Test
    fun `a burst passes, then chat is held to the rate`() {
        val pacer = ChatPacer(rateBytesPerSecond = 1000, burstBytes = 4000)
        repeat(4) { assertTrue(pacer.take(1000, 0)) }
        assertFalse(pacer.take(1000, 0))
        assertFalse(pacer.take(1000, 999))
        assertTrue(pacer.take(1000, 1000))
        // A long pause refills only up to the burst.
        assertTrue(pacer.take(4000, 60_000))
        assertFalse(pacer.take(1, 60_000))
    }

    @Test
    fun `a clock that steps back never mints tokens`() {
        val pacer = ChatPacer(rateBytesPerSecond = 1000, burstBytes = 1000)
        assertTrue(pacer.take(1000, 5000))
        assertFalse(pacer.take(1, 1000))
        assertFalse(pacer.take(1, 5000))
        assertTrue(pacer.take(500, 5500))
    }
}
