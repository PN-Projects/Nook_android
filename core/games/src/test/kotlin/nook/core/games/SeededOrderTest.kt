package nook.core.games

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import kotlin.random.Random

/**
 * Seeded orders and the pairing seed (ADR-095): frozen known answers (independent Python reference,
 * tools/vectors/games_m9c.py), permutation and symmetry.
 */
class SeededOrderTest {
    @Test
    fun `known permutations are frozen`() {
        assertArrayEquals(intArrayOf(3, 2, 7, 0, 1, 5, 8, 6, 4, 9), SeededOrder.permutation("nook".toByteArray(), 10))
        assertArrayEquals(
            intArrayOf(5, 10, 14, 13, 3, 2, 9, 8, 11, 12, 0, 4, 15, 7, 6, 1),
            SeededOrder.permutation(ByteArray(32), 16),
        )
    }

    @Test
    fun `property - every order is a permutation and depends only on the seed`() {
        val random = Random(SEED)
        repeat(RUNS) {
            val seed = random.nextBytes(random.nextInt(0, 40))
            val size = random.nextInt(0, 300)
            val order = SeededOrder.permutation(seed, size)
            assertEquals((0 until size).toList(), order.sorted())
            assertArrayEquals(order, SeededOrder.permutation(seed.copyOf(), size))
        }
    }

    @Test
    fun `small orders are fine`() {
        assertArrayEquals(IntArray(0), SeededOrder.permutation(ByteArray(1), 0))
        assertArrayEquals(intArrayOf(0), SeededOrder.permutation(ByteArray(1), 1))
    }

    @Test
    fun `positions are close to uniform`() {
        // 3,000 seeds of a 6-card order: each card lands first about 500 times.
        val firsts = IntArray(6)
        repeat(3000) { firsts[SeededOrder.permutation(it.toString().toByteArray(), 6)[0]]++ }
        firsts.forEach { assertEquals(500.0, it.toDouble(), 90.0) }
    }

    @Test
    fun `the pairing seed is frozen and the same from either phone`() {
        val a = ByteArray(32) { 1 }
        val b = ByteArray(32) { 2 }
        assertEquals("7a85903cd29ecae2130274674caa2231a571ad80437cdb4e48e7e0982160eed8", PairSeed.of(a, b)!!.hex())
        assertArrayEquals(PairSeed.of(a, b), PairSeed.of(b, a))
        // Unsigned order: 0x7F... sorts before 0x80...
        val high = ByteArray(32).also { it[0] = 0x80.toByte() }
        val low = ByteArray(32) { 0xFF.toByte() }.also { it[0] = 0x7F }
        assertEquals("a10d24406084443b9433205c1200a7aaf783727bf8cdad27a087ab42ea976805", PairSeed.of(high, low)!!.hex())
        assertArrayEquals(PairSeed.of(high, low), PairSeed.of(low, high))
    }

    @Test
    fun `the pairing seed refuses empty or oversized keys`() {
        assertNull(PairSeed.of(ByteArray(0), ByteArray(32)))
        assertNull(PairSeed.of(ByteArray(32), ByteArray(PairSeed.MAX_KEY + 1)))
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    private companion object {
        const val SEED = 95
        const val RUNS = 300
    }
}
