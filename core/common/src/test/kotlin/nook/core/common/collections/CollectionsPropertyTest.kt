package nook.core.common.collections

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.pair
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.BitSet

class CollectionsPropertyTest {

    private val config = PropTestConfig(seed = 20_261_221L, iterations = 400)

    @Test
    fun `interval set matches a bitset model and keeps its invariants`() = runTest {
        val ranges = Arb.list(Arb.pair(Arb.long(0L..500L), Arb.long(1L..60L)), 0..40)
        checkAll(config, ranges) { inserts ->
            val set = IntervalSet()
            val model = BitSet()
            inserts.forEach { (start, length) ->
                set.add(start, start + length)
                model.set(start.toInt(), (start + length).toInt())
            }
            // Invariant: sorted, non-overlapping, non-adjacent, non-empty ranges.
            val snapshot = set.snapshot()
            snapshot.zipWithNext().forEach { (a, b) -> assertTrue("ranges touch or overlap", a.second < b.first) }
            snapshot.forEach { assertTrue(it.first < it.second) }
            assertEquals(model.cardinality().toLong(), set.coveredLength())
            // Containment and gaps agree with the model on random windows.
            for (probe in 0 until 600 step 37) {
                val end = probe + 25L
                val modelAll = (probe until end).all { model.get(it.toInt()) }
                assertEquals(modelAll, set.containsAll(probe.toLong(), end))
                val missing = set.gaps(probe.toLong(), end).sumOf { it.last - it.first + 1 }
                assertEquals((probe until end).count { !model.get(it.toInt()) }.toLong(), missing)
            }
        }
    }

    @Test
    fun `interval set rejects invalid ranges and respects its range cap`() {
        val set = IntervalSet(maxRanges = 3)
        assertFalse(set.add(5, 5))
        assertFalse(set.add(-1, 4))
        assertTrue(set.add(0, 1))
        assertTrue(set.add(10, 11))
        assertTrue(set.add(20, 21))
        assertFalse("fourth disjoint range must be refused", set.add(30, 31))
        assertTrue("merging never needs a new slot", set.add(1, 10))
        assertEquals(2, set.rangeCount)
    }

    @Test
    fun `lru cache never exceeds capacity and keeps the most recent entries`() = runTest {
        checkAll(config, Arb.list(Arb.int(0..30), 0..200)) { keys ->
            val evicted = mutableListOf<Int>()
            val cache = LruCache<Int, String>(maxWeight = 8, onEvict = { k, _ -> evicted += k })
            keys.forEach { cache.put(it, "v$it") }
            assertTrue(cache.weight <= 8)
            val expectedRecent = keys.asReversed().distinct().take(8)
            expectedRecent.forEach { assertEquals("v$it", cache[it]) }
            assertEquals(expectedRecent.size, cache.size)
        }
    }

    @Test
    fun `weighted lru evicts until under budget and rejects oversized entries`() {
        val evicted = mutableListOf<String>()
        val cache = LruCache<String, ByteArray>(maxWeight = 100, weigher = { _, v -> v.size.toLong() }) { k, _ ->
            evicted += k
        }
        cache.put("a", ByteArray(60))
        cache.put("b", ByteArray(30))
        cache["a"] // a becomes most recent
        cache.put("c", ByteArray(30))
        assertEquals(listOf("b"), evicted)
        cache.put("huge", ByteArray(101))
        assertNull(cache["huge"])
        assertEquals(listOf("b", "huge"), evicted)
        cache.clear()
        assertEquals(0L, cache.weight)
    }

    @Test
    fun `ring buffer keeps the newest capacity items in order`() = runTest {
        checkAll(config, Arb.list(Arb.int(), 0..50), Arb.int(1..10)) { items, capacity ->
            val ring = RingBuffer<Int>(capacity)
            items.forEach { ring.add(it) }
            assertEquals(items.takeLast(capacity), ring.toList())
            assertEquals(items.lastOrNull(), ring.latest())
        }
    }

    @Test
    fun `bounded recent set de-duplicates and evicts the oldest`() {
        val set = BoundedRecentSet<Int>(capacity = 3)
        assertTrue(set.add(1))
        assertFalse(set.add(1))
        set.add(2)
        set.add(3)
        set.add(4)
        assertFalse(1 in set)
        assertTrue(4 in set)
        assertEquals(3, set.size)
    }
}
