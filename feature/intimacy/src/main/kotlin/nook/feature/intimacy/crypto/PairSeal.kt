package nook.feature.intimacy.crypto

import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.Hkdf
import nook.core.crypto.primitive.X25519
import nook.core.crypto.primitive.XChaCha20Poly1305
import java.io.Closeable

/**
 * The pair key of Intimacy Mode (ADR-109 item 3). Each phone that turns the mode on makes an X25519 key pair whose
 * private half lives only in its Intimacy store. Once both phones have shared their public halves, each derives
 *
 *     K = HKDF-SHA256(ikm = X25519(mine, theirs), salt = lo || hi, info = "nook/v1/intimacy/pair-key", 32)
 *
 * where lo and hi are the two public keys in unsigned byte order, so both phones get the same key. No other module
 * holds either private half, so no other module can derive it; when either phone turns the mode off its private half
 * is destroyed and the key cannot be derived again.
 *
 * [seal] and [open] protect one shared value: `version (1) || XChaCha20-Poly1305(K, value, AD)` with
 * AD = `L("nook/v1/intimacy/value") || type (u16) || item type (u8) || the author's public key`. A value therefore
 * cannot be moved to another collection or item type, nor passed off as the other person's. O(value length).
 */
internal class PairSeal private constructor(
    private val key: SecretBytes,
    private val myPublic: ByteArray,
    private val partnerPublic: ByteArray,
) : Closeable {
    /** Seals [value] as this phone's own write to [type] / [itemType]. */
    fun seal(type: Int, itemType: Int, value: ByteArray, random: SecureRandomSource): Outcome<ByteArray> =
        when (val sealed = XChaCha20Poly1305.seal(key, value, ad(type, itemType, myPublic), random)) {
            is Outcome.Failure -> sealed
            is Outcome.Success -> Outcome.Success(byteArrayOf(VERSION) + sealed.value)
        }

    /**
     * Opens a value of [type] / [itemType]; [byPartner] says who wrote it (the engine's authenticated author). Any
     * other version, a wrong key or any tampering is CRYPTO_AUTHENTICATION_FAILED, and the value is never shown.
     */
    fun open(type: Int, itemType: Int, sealed: ByteArray, byPartner: Boolean): Outcome<ByteArray> {
        if (sealed.isEmpty() || sealed[0] != VERSION) return failure(ErrorCode.CRYPTO_AUTHENTICATION_FAILED)
        val body = sealed.copyOfRange(1, sealed.size)
        val author = if (byPartner) partnerPublic else myPublic
        return XChaCha20Poly1305.open(key, body, ad(type, itemType, author))
    }

    /** True when this seal was made for [partner]'s current public key. */
    fun isFor(partner: ByteArray): Boolean = partner.contentEquals(partnerPublic)

    override fun close() = key.close()

    override fun toString(): String = "PairSeal(redacted)"

    companion object {
        const val VERSION: Byte = 1

        /** Bytes [seal] adds to a value. */
        const val OVERHEAD = 1 + XChaCha20Poly1305.OVERHEAD

        /**
         * Derives the pair key from this phone's private half and the partner's public half.
         * CRYPTO_INVALID_KEY_MATERIAL for a low-order or malformed partner key. The caller keeps ownership of
         * [myPrivate].
         */
        fun derive(myPrivate: SecretBytes, myPublic: ByteArray, partnerPublic: ByteArray): Outcome<PairSeal> {
            if (partnerPublic.size != X25519.KEY_SIZE || partnerPublic.contentEquals(myPublic)) {
                return failure(ErrorCode.CRYPTO_INVALID_KEY_MATERIAL)
            }
            val shared = when (val agreed = X25519.agree(myPrivate, partnerPublic)) {
                is Outcome.Failure -> return agreed
                is Outcome.Success -> agreed.value
            }
            val (lo, hi) = ordered(myPublic, partnerPublic)
            val key = shared.use { Hkdf.sha256(it, lo + hi, DomainLabel.IntimacyPairKey.bytes, KEY_SIZE) }
            return when (key) {
                is Outcome.Failure -> key
                is Outcome.Success -> Outcome.Success(PairSeal(key.value, myPublic.copyOf(), partnerPublic.copyOf()))
            }
        }

        /** The two keys in unsigned byte order, so both phones build the same salt. */
        fun ordered(a: ByteArray, b: ByteArray): Pair<ByteArray, ByteArray> =
            if (compareUnsigned(a, b) <= 0) a to b else b to a

        private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
            for (i in 0 until minOf(a.size, b.size)) {
                val diff = (a[i].toInt() and BYTE_MASK) - (b[i].toInt() and BYTE_MASK)
                if (diff != 0) return diff
            }
            return a.size - b.size
        }

        private fun ad(type: Int, itemType: Int, author: ByteArray): ByteArray {
            val context = ByteArray(CONTEXT_HEADER + author.size)
            context[0] = (type ushr Byte.SIZE_BITS).toByte()
            context[1] = type.toByte()
            context[2] = itemType.toByte()
            author.copyInto(context, CONTEXT_HEADER)
            return DomainLabel.IntimacyValue.associatedData(context)
        }

        private const val KEY_SIZE = 32
        private const val CONTEXT_HEADER = 3
        private const val BYTE_MASK = 0xFF
    }
}
