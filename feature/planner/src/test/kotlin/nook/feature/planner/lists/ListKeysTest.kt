package nook.feature.planner.lists

import nook.core.protocol.shared.PositionKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Respacing arithmetic (ADR-094 item 4): spread keys are ordered and inside their bounds; windows stay in range. */
class ListKeysTest {
    @Test
    fun `spread keys are strictly increasing and strictly inside the bounds`() {
        val random = Random(SEED)
        val between = { low: String?, high: String? -> PositionKeys.between(low, high) { random.nextInt(it) } }
        repeat(ROUNDS) {
            val a = checkNotNull(PositionKeys.between(null, null) { random.nextInt(it) })
            val b = checkNotNull(between(a, null))
            val (low, high) = when (random.nextInt(4)) {
                0 -> null to null
                1 -> a to null
                2 -> null to b
                else -> a to b
            }
            val count = random.nextInt(0, 61)
            val keys = checkNotNull(ListKeys.spread(low, high, count, between))
            assertEquals(count, keys.size)
            assertTrue(keys.zipWithNext().all { (x, y) -> x < y })
            assertTrue(keys.all { (low == null || it > low) && (high == null || it < high) })
            assertTrue(keys.all(PositionKeys::isValid))
        }
    }

    @Test
    fun `bisection keeps spread keys short`() {
        val random = Random(SEED)
        val between = { low: String?, high: String? -> PositionKeys.between(low, high) { random.nextInt(it) } }
        val keys = checkNotNull(ListKeys.spread("1", "2", 60, between))
        // Six halvings of one digit's gap, plus jitter: far below the 64-character key limit.
        assertTrue("longest ${keys.maxOf { it.length }}", keys.all { it.length <= 10 })
    }

    @Test
    fun `spread reports no room instead of failing`() {
        assertNull(ListKeys.spread("1", "2", 3) { _, _ -> null })
    }

    @Test
    fun `windows are centred and stay inside the list`() {
        assertTrue(ListKeys.window(0, 0, 8).isEmpty())
        assertEquals(0 until 3, ListKeys.window(3, 1, 8))
        assertEquals(6 until 14, ListKeys.window(100, 10, 8))
        assertEquals(0 until 8, ListKeys.window(100, 0, 8))
        assertEquals(92 until 100, ListKeys.window(100, 100, 8))
        repeat(ROUNDS) {
            val random = Random(it)
            val size = random.nextInt(0, 600)
            val index = random.nextInt(0, size + 1)
            val span = random.nextInt(1, 70)
            val window = ListKeys.window(size, index, span)
            assertEquals(minOf(size, span), window.count())
            assertTrue(window.isEmpty() || (window.first >= 0 && window.last < size))
        }
    }

    private companion object {
        const val SEED = 94
        const val ROUNDS = 400
    }
}
