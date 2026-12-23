package nook.core.crypto

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.primitive.TransferChunks
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** Attachment chunk sealing (PROTOCOL.md section 7, ADR-068). */
class TransferChunksTest {
    private val id = ByteArray(16) { (it + 1).toByte() }
    private val plaintext = "nook chunk".toByteArray()

    /**
     * Computed independently by tools/vectors/transfer_m6.py (HChaCha20 from draft-irtf-cfrg-xchacha, checked on the
     * draft's vector, then the cryptography package's ChaCha20-Poly1305) from the PROTOCOL.md section 7 rules.
     */
    @Test
    fun `a chunk seals to the known answer`() {
        SecretBytes.copyOf(ByteArray(32) { 0x42 }).use { key ->
            val sealed = (TransferChunks.seal(key, id, 5, true, plaintext) as Outcome.Success).value
            assertEquals("ecf55c4af999d59f8f4578fd29c058901b15664ca993fe2c655d", sealed.toHexString())
            assertArrayEquals(plaintext, (TransferChunks.open(key, id, 5, true, sealed) as Outcome.Success).value)
        }
    }

    @Test
    fun `a chunk opens only as the same chunk of the same file under the same key`() {
        SecretBytes.copyOf(ByteArray(32) { 0x42 }).use { key ->
            val sealed = (TransferChunks.seal(key, id, 5, true, plaintext) as Outcome.Success).value
            val otherId = id.copyOf().also { it[0] = 9 }
            val tampered = sealed.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
            listOf(
                TransferChunks.open(key, id, 6, true, sealed),
                TransferChunks.open(key, id, 5, false, sealed),
                TransferChunks.open(key, otherId, 5, true, sealed),
                TransferChunks.open(key, id, 5, true, tampered),
                SecretBytes.copyOf(ByteArray(32) { 0x43 }).use { TransferChunks.open(it, id, 5, true, sealed) },
            ).forEach { assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, (it as Outcome.Failure).error.code) }
        }
    }

    @Test
    fun `an all-zero key never seals`() {
        SecretBytes.copyOf(ByteArray(32)).use { key ->
            val sealed = TransferChunks.seal(key, id, 0, false, plaintext)
            assertEquals(ErrorCode.CRYPTO_KEY_UNAVAILABLE, (sealed as Outcome.Failure).error.code)
        }
    }

    private fun ByteArray.toHexString() = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
