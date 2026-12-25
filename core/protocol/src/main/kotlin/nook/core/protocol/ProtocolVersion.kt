package nook.core.protocol

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.wire.WireWriter

/**
 * Protocol version (PROTOCOL.md sections 1 and 10). A major change breaks compatibility; minors add optional types.
 * Minor 1 (M5, ADR-065) added RoomHello and the chat channel; minor 2 (ADR-107) adds the Caps extension that carries
 * feature bits 32 to 63, sent only to a partner whose authenticated handshake minor is at least 2.
 */
object ProtocolVersion {
    const val MAJOR = 1
    const val MINOR = 2
}

/**
 * Fixed-size binary value from the wire (keys, nonces, tags, signatures, fingerprints). Immutable: the array is
 * copied in and out. Content equality; redacted toString, because even public keys and tags are correlatable.
 */
class WireBytes private constructor(private val value: ByteArray) {
    val size: Int get() = value.size

    fun toByteArray(): ByteArray = value.copyOf()

    /** Read-only access without a copy for encoders in this module. */
    internal fun raw(): ByteArray = value

    override fun equals(other: Any?): Boolean = other is WireBytes && value.contentEquals(other.value)

    override fun hashCode(): Int = value.contentHashCode()

    override fun toString(): String = "WireBytes(size=${value.size}, redacted)"

    companion object {
        fun of(bytes: ByteArray): WireBytes = WireBytes(bytes.copyOf())

        internal fun adopt(bytes: ByteArray): WireBytes = WireBytes(bytes)
    }
}

/**
 * Plaintext padding to bucket sizes (SECURITY_AND_THREAT_MODEL.md section 11 item 9): a u16 body length, the body,
 * then zeros up to the smallest bucket that fits. Unpadding is strict: the plaintext size must be a bucket, the
 * length must fit, and every padding byte must be zero.
 */
class PaddingBuckets(vararg sizes: Int) {
    private val buckets = sizes.sorted()

    init {
        require(buckets.isNotEmpty() && buckets.first() > LENGTH_PREFIX) { "Invariant: bucket sizes" }
        require(buckets.last() <= WireWriter.USHORT_MAX + LENGTH_PREFIX) { "Invariant: bucket sizes" }
    }

    val largest: Int get() = buckets.last()

    /** The largest body that fits. */
    val maxBody: Int get() = largest - LENGTH_PREFIX

    fun isBucket(size: Int): Boolean = buckets.binarySearch(size) >= 0

    /** O(body + bucket). PROTOCOL_OVERSIZE when no bucket fits. */
    fun pad(body: ByteArray): Outcome<ByteArray> {
        val bucket = buckets.firstOrNull { body.size + LENGTH_PREFIX <= it }
            ?: return failure(ErrorCode.PROTOCOL_OVERSIZE)
        val out = ByteArray(bucket)
        out[0] = (body.size ushr BYTE_BITS).toByte()
        out[1] = body.size.toByte()
        body.copyInto(out, LENGTH_PREFIX)
        return Outcome.Success(out)
    }

    /**
     * O(bucket). Total. The length and the zero padding are checked on [plaintext] itself before the body is copied,
     * so a rejected plaintext leaves no copy behind for the caller to zero.
     */
    fun unpad(plaintext: ByteArray): Outcome<ByteArray> {
        if (!isBucket(plaintext.size)) return failure(ErrorCode.PROTOCOL_MALFORMED)
        val length = ((plaintext[0].toInt() and BYTE_MASK) shl BYTE_BITS) or (plaintext[1].toInt() and BYTE_MASK)
        if (length > plaintext.size - LENGTH_PREFIX) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        for (i in LENGTH_PREFIX + length until plaintext.size) {
            if (plaintext[i].toInt() != 0) return failure(ErrorCode.PROTOCOL_MALFORMED)
        }
        return Outcome.Success(plaintext.copyOfRange(LENGTH_PREFIX, LENGTH_PREFIX + length))
    }

    private companion object {
        const val LENGTH_PREFIX = 2
        const val BYTE_BITS = 8
        const val BYTE_MASK = 0xFF
    }
}
