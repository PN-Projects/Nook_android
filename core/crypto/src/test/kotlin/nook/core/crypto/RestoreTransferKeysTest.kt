package nook.core.crypto

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.crypto.restore.RestoreTransferKeys
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

/** Restore transfer keys (ADR-073 item 2). */
class RestoreTransferKeysTest {
    private val secret = ByteArray(32) { it.toByte() }
    private val id = ByteArray(16) { (0xA0 + it).toByte() }

    private fun derive(secret: ByteArray, id: ByteArray): String = SecretBytes.copyOf(secret).use { s ->
        val key = (RestoreTransferKeys.derive(s, id) as Outcome.Success).value
        key.use { k -> k.readIfOpen { it.toHexString() }!! }
    }

    /** Computed independently by tools/vectors/restore_media_m6b.py (stdlib HKDF, checked on RFC 5869 A.3). */
    @Test
    fun `a restore transfer key derives to the known answer`() {
        assertEquals("c34ac254745a39de2714fbc70708f4bd0865de6da7851c9a5cc641c59bbfe23d", derive(secret, id))
    }

    @Test
    fun `each item and each restore secret gives its own key, and the same inputs the same key`() {
        val otherId = id.copyOf().also { it[15] = 0 }
        val otherSecret = secret.copyOf().also { it[0] = 9 }
        assertEquals(derive(secret, id), derive(secret, id))
        assertNotEquals(derive(secret, id), derive(secret, otherId))
        assertNotEquals(derive(secret, id), derive(otherSecret, id))
    }

    @Test
    fun `an identifier of the wrong size is refused`() {
        SecretBytes.copyOf(secret).use { s ->
            listOf(ByteArray(0), ByteArray(15), ByteArray(17)).forEach {
                val outcome = RestoreTransferKeys.derive(s, it) as Outcome.Failure
                assertEquals(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL, outcome.error.code)
            }
        }
    }
}
