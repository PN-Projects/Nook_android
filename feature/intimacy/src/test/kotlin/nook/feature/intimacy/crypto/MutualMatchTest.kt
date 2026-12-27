package nook.feature.intimacy.crypto

import nook.core.crypto.SecretBytes
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The boundaries map's mutual match (ADR-109 item 6): known answers from an independent Python implementation
 * (tools/vectors/intimacy_m9g.py, with its own RFC 7748 ladder), topics and every round-one value on the curve (never
 * the twist), commutativity of the blinding, and seeded random runs that reveal exactly the mutual set and nothing
 * that depends on the partner's other answers.
 */
class MutualMatchTest {
    private val scalarA = ByteArray(32) { it.toByte() }
    private val scalarB = ByteArray(32) { (it + 32).toByte() }

    @Test
    fun `known answers match the independent reference`() {
        assertEquals(POINT_1, MutualMatch.point(1).hex())
        assertEquals(POINT_24, MutualMatch.point(24).hex())
        val blinded = requireNotNull(SecretBytes.copyOf(scalarA).use { MutualMatch.blind(it, MutualMatch.point(1)) })
        assertEquals(BLIND_A1, blinded.hex())
        val double = requireNotNull(SecretBytes.copyOf(scalarB).use { MutualMatch.blind(it, blinded) })
        assertEquals(DOUBLE_1, double.hex())
    }

    @Test
    fun `blinding commutes for random points on the curve and its twist`() {
        val random = Random(SEED)
        repeat(RUNS) {
            val a = SecretBytes.copyOf(random.nextBytes(32))
            val b = SecretBytes.copyOf(random.nextBytes(32))
            val u = random.nextBytes(32).also { it[31] = (it[31].toInt() and 0x7F).toByte() }
            val ab = MutualMatch.blind(b, MutualMatch.blind(a, u) ?: return@repeat)
            val ba = MutualMatch.blind(a, MutualMatch.blind(b, u) ?: return@repeat)
            assertArrayEquals(ab, ba)
        }
    }

    @Test
    fun `every topic maps onto the curve, never its twist`() {
        for (topic in 1..MutualMatch.MAX_TOPICS) {
            assertTrue("topic $topic", MutualMatch.onCurve(MutualMatch.point(topic)))
        }
        // u = 9 is the base point; u = 2 lies on the twist (as tools/vectors/intimacy_m9g.py checks independently).
        assertTrue(MutualMatch.onCurve(u(9)))
        assertFalse(MutualMatch.onCurve(u(2)))
        // Not canonical: the top bit set, or a value at or above p = 2^255 - 19.
        assertFalse(MutualMatch.onCurve(u(9).also { it[31] = 0x80.toByte() }))
        val p = ByteArray(32) { 0xFF.toByte() }.also {
            it[0] = 0xED.toByte()
            it[31] = 0x7F
        }
        assertFalse(MutualMatch.onCurve(p))
        assertFalse(MutualMatch.onCurve(ByteArray(31)))
    }

    @Test
    fun `every round-one value is on the curve whatever the answers`() {
        // Security review: a No sent as a raw random u-coordinate fell on the twist half the time, and the Legendre
        // side of a value then proved the No. Real values and dummies must have the same side, always.
        val random = Random(SEED + 2)
        val topics = IntArray(MutualMatch.MAX_TOPICS) { it + 1 }
        val source = SeededRandomSource(SEED + 2)
        repeat(RUNS) {
            val inSet = BooleanArray(topics.size) { random.nextBoolean() }
            val values = SecretBytes.copyOf(random.nextBytes(32)).use { MutualMatch.round1(it, topics, inSet, source) }
            assertTrue(MutualMatch.allOnCurve(values))
            // And so is a reply over them.
            val reply = SecretBytes.copyOf(random.nextBytes(32)).use { MutualMatch.round2(it, values, source) }
            assertTrue(MutualMatch.allOnCurve(reply))
        }
        val none = SecretBytes.copyOf(scalarA).use { MutualMatch.round1(it, topics, BooleanArray(topics.size), source) }
        assertTrue(MutualMatch.allOnCurve(none))
        assertFalse(MutualMatch.allOnCurve(none.toMutableList().also { it[5] = u(2) }))
    }

    @Test
    fun `random maps reveal exactly the mutual set`() {
        val random = Random(SEED + 1)
        val topics = IntArray(MutualMatch.MAX_TOPICS) { it + 1 }
        repeat(RUNS) { run ->
            val mineIn = BooleanArray(topics.size) { random.nextBoolean() }
            val theirsIn = BooleanArray(topics.size) { random.nextBoolean() }
            val matches = exchange(topics, mineIn, theirsIn, run.toLong())
            for (i in topics.indices) assertEquals(mineIn[i] && theirsIn[i], matches.first[i])
            // Both phones see the same mutual set.
            assertArrayEquals(matches.first, matches.second)
        }
    }

    @Test
    fun `what one phone learns does not depend on the partner's answers where it said no`() {
        val topics = IntArray(MutualMatch.MAX_TOPICS) { it + 1 }
        val mine = BooleanArray(topics.size) { it % 3 == 0 }
        val partnerA = BooleanArray(topics.size) { it % 2 == 0 }
        // The partner changes every answer where this phone said no: what this phone learns is unchanged.
        val partnerB = BooleanArray(topics.size) { if (mine[it]) partnerA[it] else !partnerA[it] }
        assertArrayEquals(exchange(topics, mine, partnerA, 7).first, exchange(topics, mine, partnerB, 8).first)
    }

    @Test
    fun `round one hides which topics are in the set`() {
        val topics = IntArray(MutualMatch.MAX_TOPICS) { it + 1 }
        val random = SeededRandomSource(SEED)
        val everything = BooleanArray(topics.size) { true }
        val all = SecretBytes.copyOf(scalarA).use { MutualMatch.round1(it, topics, everything, random) }
        val none = SecretBytes.copyOf(scalarA).use { MutualMatch.round1(it, topics, BooleanArray(topics.size), random) }
        // Every topic has a value of the same size, whatever the answers.
        assertEquals(all.size, none.size)
        assertTrue(all.all { it.size == MutualMatch.VALUE_SIZE } && none.all { it.size == MutualMatch.VALUE_SIZE })
        // A value for "not in the set" is not the value of the topic.
        for (i in topics.indices) assertFalse(all[i].contentEquals(none[i]))
    }

    @Test
    fun `tampered or short replies match nothing`() {
        val topics = IntArray(MutualMatch.MAX_TOPICS) { it + 1 }
        val inSet = BooleanArray(topics.size) { true }
        val random = SeededRandomSource(SEED)
        val a = SecretBytes.copyOf(scalarA)
        val b = SecretBytes.copyOf(scalarB)
        val r1a = MutualMatch.round1(a, topics, inSet, random)
        val r1b = MutualMatch.round1(b, topics, inSet, random)
        val replyA = MutualMatch.round2(a, r1b, random)
        val replyB = MutualMatch.round2(b, r1a, random).toMutableList()
        replyB[3] = replyB[3].copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        val matches = MutualMatch.matches(replyA, replyB)
        assertFalse(matches[3])
        assertTrue(matches[2])
        assertTrue(MutualMatch.matches(replyA, replyB.take(3)).none { it })
        // Low-order and malformed partner values never throw; they become non-matching random values.
        val hostile = List(topics.size) { ByteArray(32) }
        assertEquals(topics.size, MutualMatch.round2(a, hostile, random).size)
    }

    private fun exchange(
        topics: IntArray,
        mineIn: BooleanArray,
        theirsIn: BooleanArray,
        seed: Long,
    ): Pair<BooleanArray, BooleanArray> {
        val random = SeededRandomSource(seed)
        val a = SecretBytes.copyOf(random.nextBytes(32))
        val b = SecretBytes.copyOf(random.nextBytes(32))
        val r1a = MutualMatch.round1(a, topics, mineIn, random)
        val r1b = MutualMatch.round1(b, topics, theirsIn, random)
        val replyA = MutualMatch.round2(a, r1b, random)
        val replyB = MutualMatch.round2(b, r1a, random)
        return MutualMatch.matches(replyA, replyB) to MutualMatch.matches(replyB, replyA)
    }

    private fun u(value: Int): ByteArray = ByteArray(32).also { it[0] = value.toByte() }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    private companion object {
        const val SEED = 109L
        const val RUNS = 64
        const val POINT_1 = "fcdaf9b16c13f404a695300c11bd9f0b4dd60dfde6dc495e301e68eb41b5ba11"
        const val POINT_24 = "6e2736b33b9628cc9ada3b37ac8a5ce2b8113ae2a1766617ae75349e24c40a13"
        const val BLIND_A1 = "90c5c87f6e9416c6891b508c978c1d15d82a872ee5bc2496d4a3c0c351092f39"
        const val DOUBLE_1 = "bafb52499725b8da2d170a79256336197c971b9bea46bed6a89cc8dbb6d3a149"
    }
}
