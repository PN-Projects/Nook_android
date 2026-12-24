package nook.core.crypto.restore

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.Hkdf

/**
 * Restore transfer keys (ADR-073 item 2). The source of a restore holds one random secret; each restored item's
 * transfer key is HKDF-SHA256(secret, salt empty, info = L("nook/v1/restore/transfer-key") || message identifier).
 *
 * Derived, not random: a page sent again carries the same key, so the new phone never keeps a stale one, and deleting
 * the one secret destroys every key (crypto-shredding). A new restore draws a new secret, so a chunk index never
 * repeats under one key with other content. O(1) per item.
 */
object RestoreTransferKeys {
    const val SECRET_SIZE = 32
    const val KEY_SIZE = 32

    /** The 16 raw bytes of a message identifier (PROTOCOL.md section 6). */
    const val ID_SIZE = 16

    fun derive(secret: SecretBytes, messageId: ByteArray): Outcome<SecretBytes> {
        if (messageId.size != ID_SIZE) return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
        val info = DomainLabel.RestoreTransferKey.associatedData(messageId)
        return Hkdf.sha256(secret, EMPTY_SALT, info, KEY_SIZE)
    }

    private val EMPTY_SALT = ByteArray(0)
}
