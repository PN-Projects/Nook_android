package nook.feature.intimacy.crypto

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.X25519
import nook.core.crypto.primitive.XChaCha20Poly1305
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pair key (ADR-109 item 3): both phones derive it alike (known answer from tools/vectors/intimacy_m9g.py), a value
 * opens only for its collection, item type and author, and anything else fails closed.
 */
class PairSealTest {
    private val random = SeededRandomSource(109)
    private val privateA = ByteArray(32) { it.toByte() }
    private val privateB = ByteArray(32) { (it + 32).toByte() }

    private fun public(private: ByteArray): ByteArray =
        (SecretBytes.copyOf(private).use(X25519::publicKeyFromPrivate) as Outcome.Success).value

    private fun seal(mine: ByteArray, theirs: ByteArray): PairSeal =
        SecretBytes.copyOf(mine).use { (PairSeal.derive(it, public(mine), public(theirs)) as Outcome.Success).value }

    @Test
    fun `public keys match the independent reference`() {
        assertEquals(PUBLIC_A, public(privateA).hex())
        assertEquals(PUBLIC_B, public(privateB).hex())
    }

    @Test
    fun `the pair key and value layout match the independent reference`() {
        val sealed = (seal(privateA, privateB).seal(0x0605, 1, byteArrayOf(42), random) as Outcome.Success).value
        assertEquals(PairSeal.VERSION, sealed[0])
        val context = byteArrayOf(0x06, 0x05, 1) + public(privateA)
        val key = SecretBytes.copyOf(PAIR_KEY.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        val opened = XChaCha20Poly1305.open(
            key,
            sealed.copyOfRange(1, sealed.size),
            DomainLabel.IntimacyValue.associatedData(context),
        )
        assertArrayEquals(byteArrayOf(42), (opened as Outcome.Success).value)
        assertEquals(1 + XChaCha20Poly1305.OVERHEAD + 1, sealed.size)
    }

    @Test
    fun `both phones open what the other sealed, with the right author`() {
        val a = seal(privateA, privateB)
        val b = seal(privateB, privateA)
        val value = "a small note".toByteArray()
        val sealed = (a.seal(0x0605, 1, value, random) as Outcome.Success).value
        assertArrayEquals(value, (b.open(0x0605, 1, sealed, byPartner = true) as Outcome.Success).value)
        // The sender opens its own write too (author = this phone).
        assertArrayEquals(value, (a.open(0x0605, 1, sealed, byPartner = false) as Outcome.Success).value)
    }

    @Test
    fun `a value cannot move to another collection, item type or author`() {
        val a = seal(privateA, privateB)
        val b = seal(privateB, privateA)
        val sealed = (a.seal(0x0605, 1, byteArrayOf(1, 2, 3), random) as Outcome.Success).value
        assertFailed(b.open(0x0604, 1, sealed, byPartner = true))
        assertFailed(b.open(0x0605, 2, sealed, byPartner = true))
        // Passed off as the receiver's own write: refused.
        assertFailed(b.open(0x0605, 1, sealed, byPartner = false))
        val flipped = sealed.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertFailed(b.open(0x0605, 1, flipped, byPartner = true))
        val otherVersion = sealed.copyOf().also { it[0] = 2 }
        assertFailed(b.open(0x0605, 1, otherVersion, byPartner = true))
        assertFailed(b.open(0x0605, 1, ByteArray(0), byPartner = true))
    }

    @Test
    fun `a third key opens nothing and a closed seal seals nothing`() {
        val a = seal(privateA, privateB)
        val stranger = seal(ByteArray(32) { 7 }, privateB)
        val sealed = (a.seal(0x0603, 1, byteArrayOf(9), random) as Outcome.Success).value
        assertFailed(stranger.open(0x0603, 1, sealed, byPartner = true))
        a.close()
        val closed = a.seal(0x0603, 1, byteArrayOf(9), random) as Outcome.Failure
        assertEquals(ErrorCode.CRYPTO_KEY_UNAVAILABLE, closed.error.code)
    }

    @Test
    fun `malformed partner keys are refused`() {
        SecretBytes.copyOf(privateA).use { mine ->
            assertTrue(PairSeal.derive(mine, public(privateA), ByteArray(31)) is Outcome.Failure)
            assertTrue(PairSeal.derive(mine, public(privateA), ByteArray(32)) is Outcome.Failure)
            assertTrue(PairSeal.derive(mine, public(privateA), public(privateA)) is Outcome.Failure)
        }
    }

    private fun assertFailed(outcome: Outcome<ByteArray>) {
        assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, (outcome as Outcome.Failure).error.code)
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    private companion object {
        const val PUBLIC_A = "8f40c5adb68f25624ae5b214ea767a6ec94d829d3d7b5e1ad1ba6f3e2138285f"
        const val PUBLIC_B = "358072d6365880d1aeea329adf9121383851ed21a28e3b75e965d0d2cd166254"
        const val PAIR_KEY = "7cdf9de233ff09f4d0ea4ebdbb91650ed50e13cad6bb6a09a43e60c9650f196a"
    }
}
