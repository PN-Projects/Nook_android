package nook.core.games

import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The commit-reveal primitive (FR-FUN-2, ADR-095): frozen known answers computed independently (Python hashlib over
 * the documented layout, tools/vectors/games_m9c.py), binding of every input, and totality of [CommitReveal.verify]
 * on any partner input.
 */
class CommitRevealTest {
    private val context = byteArrayOf(1, 2, 3, 4, 5)
    private val nonce = ByteArray(CommitReveal.NONCE_SIZE) { it.toByte() }

    @Test
    fun `known answers are frozen`() {
        assertEquals(
            "f3c538712626a3916287ebd9ea3afddcf62b1653af54d1d97fa5f53bf27085ae",
            CommitReveal.commitment(context, nonce, "yes".toByteArray()).hex(),
        )
        assertEquals(
            "f827b41e340cc17ec33a3491e198c4fe70dfb0637a85f09a33c20e5921a57869",
            CommitReveal.commitment(ByteArray(0), ByteArray(CommitReveal.NONCE_SIZE) { 0xAA.toByte() }, ByteArray(0))
                .hex(),
        )
        assertEquals(
            "cca514893097593f5de68f797bcca1f4314847d689e8fdec3cb0a6f2eaa89139",
            CommitReveal.commitment(context, nonce, "Meet me at the café ☕".toByteArray(Charsets.UTF_8)).hex(),
        )
    }

    @Test
    fun `an honest reveal verifies`() {
        val secret = "pancakes".toByteArray()
        val commitment = CommitReveal.commitment(context, nonce, secret)
        assertTrue(CommitReveal.verify(commitment, context, nonce, secret))
    }

    @Test
    fun `a changed answer, nonce, context or commitment is rejected`() {
        val secret = "pancakes".toByteArray()
        val commitment = CommitReveal.commitment(context, nonce, secret)
        assertFalse(CommitReveal.verify(commitment, context, nonce, "waffles".toByteArray()))
        assertFalse(CommitReveal.verify(commitment, context, nonce.copyOf().also { it[0] = 9 }, secret))
        assertFalse(CommitReveal.verify(commitment, byteArrayOf(1, 2, 3, 4, 6), nonce, secret))
        val altered = commitment.copyOf().also { it[it.size - 1] = (it[it.size - 1] + 1).toByte() }
        assertFalse(CommitReveal.verify(altered, context, nonce, secret))
    }

    @Test
    fun `moving bytes between context and secret changes the commitment`() {
        // The context is length-prefixed, so (ctx = A B, secret = C) and (ctx = A, secret = B C) never collide.
        val a = CommitReveal.commitment(byteArrayOf(1, 2), nonce, byteArrayOf(3))
        val b = CommitReveal.commitment(byteArrayOf(1), nonce, byteArrayOf(2, 3))
        assertFalse(a.contentEquals(b))
    }

    @Test
    fun `verify is total on wrong sizes`() {
        val secret = "ok".toByteArray()
        val commitment = CommitReveal.commitment(context, nonce, secret)
        assertFalse(CommitReveal.verify(commitment.copyOf(31), context, nonce, secret))
        assertFalse(CommitReveal.verify(commitment, context, nonce.copyOf(31), secret))
        assertFalse(CommitReveal.verify(commitment, ByteArray(CommitReveal.MAX_CONTEXT + 1), nonce, secret))
        assertFalse(CommitReveal.verify(commitment, context, nonce, ByteArray(CommitReveal.MAX_SECRET + 1)))
        assertFalse(CommitReveal.verify(ByteArray(0), ByteArray(0), ByteArray(0), ByteArray(0)))
    }

    @Test
    fun `property - random reveals verify only when every input matches`() {
        val random = Random(SEED)
        repeat(RUNS) {
            val ctx = random.nextBytes(random.nextInt(0, CommitReveal.MAX_CONTEXT + 1))
            val n = random.nextBytes(CommitReveal.NONCE_SIZE)
            val secret = random.nextBytes(random.nextInt(0, 64))
            val commitment = CommitReveal.commitment(ctx, n, secret)
            assertTrue(CommitReveal.verify(commitment, ctx, n, secret))
            val flipped = secret.copyOf(secret.size + 1).also { it[it.size - 1] = random.nextInt().toByte() }
            assertFalse(CommitReveal.verify(commitment, ctx, n, flipped))
        }
    }

    @Test
    fun `nonces come from the secure source and differ`() {
        val random = SeededRandomSource(SEED.toLong())
        val first = CommitReveal.nonce(random)
        val second = CommitReveal.nonce(random)
        assertEquals(CommitReveal.NONCE_SIZE, first.size)
        assertFalse(first.contentEquals(second))
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    private companion object {
        const val SEED = 95
        const val RUNS = 500
    }
}
