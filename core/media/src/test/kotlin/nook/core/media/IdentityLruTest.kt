package nook.core.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/** ADR-111: the thumbnail memory's map is bounded, least recently used first out, and keyed by identity only. */
class IdentityLruTest {
    @Test
    fun `a key equal in content but not the same array is a miss`() {
        val lru = IdentityLru<ByteArray, String>(4)
        val bytes = byteArrayOf(1, 2, 3)
        lru.put(bytes, "decoded")
        assertSame("decoded", lru[bytes])
        assertNull(lru[byteArrayOf(1, 2, 3)])
    }

    @Test
    fun `it never holds more than its capacity and drops the least recently used`() {
        val lru = IdentityLru<Any, Int>(3)
        val keys = List(5) { Any() }
        lru.put(keys[0], 0)
        lru.put(keys[1], 1)
        lru.put(keys[2], 2)
        // Reading the oldest makes it the most recent: the next insert evicts keys[1].
        assertEquals(0, lru[keys[0]])
        lru.put(keys[3], 3)
        assertEquals(3, lru.size)
        assertNull(lru[keys[1]])
        assertEquals(0, lru[keys[0]])
        keys.forEach { lru.put(it, 9) }
        assertEquals(3, lru.size)
        lru.clear()
        assertEquals(0, lru.size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `a capacity below one is refused`() {
        IdentityLru<Any, Any>(0)
    }

    @Test
    fun `retaining keeps only the live keys, compared by identity`() {
        val lru = IdentityLru<ByteArray, String>(4)
        val (kept, gone, alsoKept) = List(3) { byteArrayOf(it.toByte()) }
        lru.put(kept, "kept")
        lru.put(gone, "gone")
        lru.put(alsoKept, "also")
        // A content-equal copy of a deleted row's bytes does not keep its entry alive.
        lru.retainOnly(listOf(alsoKept, kept, gone.copyOf()))
        assertEquals(2, lru.size)
        assertNull(lru[gone])
        assertSame("kept", lru[kept])
        assertSame("also", lru[alsoKept])
        lru.retainOnly(emptyList())
        assertEquals(0, lru.size)
    }
}
