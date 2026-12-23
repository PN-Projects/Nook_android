package nook.core.crypto.primitive

import nook.core.common.result.Outcome
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes

/**
 * Seals attachment chunks under an attachment's transfer key (PROTOCOL.md section 7, ADR-068).
 *
 * The nonce is 20 zero bytes then the chunk index: each transfer key encrypts exactly one file, and a chunk sent again
 * is the same plaintext at the same index, so a nonce never covers two different plaintexts. The associated data
 * binds the attachment id, the index and the last flag, so chunks cannot be moved between files or positions, and a
 * file cannot be cut short by dropping its tail. O(chunk) time and memory.
 */
object TransferChunks {
    const val KEY_SIZE = XChaCha20Poly1305.KEY_SIZE
    const val TAG_SIZE = XChaCha20Poly1305.TAG_SIZE
    private const val INDEX_BYTES = Int.SIZE_BYTES
    private const val MAX_INDEX = 0xFFFF_FFFFL
    private const val BYTE_BITS = 8
    private const val BYTE_MASK = 0xFFL

    fun seal(key: SecretBytes, id: ByteArray, index: Long, last: Boolean, plaintext: ByteArray): Outcome<ByteArray> =
        XChaCha20Poly1305.sealWithNonce(key, nonce(index), plaintext, associatedData(id, index, last))

    /** CRYPTO_AUTHENTICATION_FAILED for anything that is not exactly this chunk of this file under this key. */
    fun open(key: SecretBytes, id: ByteArray, index: Long, last: Boolean, sealed: ByteArray): Outcome<ByteArray> =
        XChaCha20Poly1305.openWithNonce(key, nonce(index), sealed, associatedData(id, index, last))

    private fun nonce(index: Long): ByteArray {
        require(index in 0..MAX_INDEX) { "Invariant: chunk index is a u32" }
        val nonce = ByteArray(XChaCha20Poly1305.NONCE_SIZE)
        writeIndex(nonce, nonce.size - INDEX_BYTES, index)
        return nonce
    }

    private fun associatedData(id: ByteArray, index: Long, last: Boolean): ByteArray {
        val context = ByteArray(id.size + INDEX_BYTES + 1)
        id.copyInto(context)
        writeIndex(context, id.size, index)
        context[context.size - 1] = if (last) 1 else 0
        return DomainLabel.TransferChunk.associatedData(context)
    }

    private fun writeIndex(target: ByteArray, at: Int, index: Long) {
        for (i in 0 until INDEX_BYTES) {
            target[at + i] = (index shr (BYTE_BITS * (INDEX_BYTES - 1 - i)) and BYTE_MASK).toByte()
        }
    }
}
