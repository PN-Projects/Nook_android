package nook.core.media.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The waveform cache's store (security review L1): bounded, and a clear wins over a decode that was still running. */
class StampedLruTest {

    @Test
    fun `a value computed before a clear is refused, so nothing refills the cache behind the lock`() {
        val cache = StampedLru<String>(capacity = 4)
        val stamp = cache.stamp()
        cache.clear()
        assertFalse(cache.putIfCurrent(stamp, "note", "bars"))
        assertNull(cache["note"])
        assertEquals(0, cache.size)
    }

    @Test
    fun `a value computed after the clear is stored`() {
        val cache = StampedLru<String>(capacity = 4)
        cache.clear()
        val stamp = cache.stamp()
        assertTrue(cache.putIfCurrent(stamp, "note", "bars"))
        assertEquals("bars", cache["note"])
    }

    @Test
    fun `the least recently used entry goes past the capacity`() {
        val cache = StampedLru<Int>(capacity = 2)
        val stamp = cache.stamp()
        cache.putIfCurrent(stamp, "a", 1)
        cache.putIfCurrent(stamp, "b", 2)
        assertEquals(1, cache["a"])
        cache.putIfCurrent(stamp, "c", 3)
        assertEquals(2, cache.size)
        assertNull(cache["b"])
        assertEquals(1, cache["a"])
        assertEquals(3, cache["c"])
    }
}
