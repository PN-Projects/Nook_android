package nook.core.protocol.signaling

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.PaddingBuckets
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.WireBytes
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/**
 * Header fields of a signaling envelope (PROTOCOL.md section 2.6). Construction enforces the layout bounds. The
 * message type, the session nonce and the counter are not here: they travel sealed, so a broker can neither tell
 * message types apart nor link frames of one session across days or networks, even after the sender's clock steps
 * backwards (ADR-039, ADR-040). [frameSalt] is fresh random bytes for every frame; it salts the per-frame seal key and
 * signature mask.
 */
class SignalingHeader(
    val senderTag: WireBytes,
    val timestampMillis: Long,
    val frameSalt: WireBytes,
    val sealedLength: Int,
    val major: Int = ProtocolVersion.MAJOR,
    val minor: Int = ProtocolVersion.MINOR,
) {
    init {
        require(major in 0..WireWriter.UBYTE_MAX && minor in 0..WireWriter.UBYTE_MAX) { "Invariant: version bytes" }
        require(senderTag.size == SignalingEnvelope.SENDER_TAG_SIZE) { "Invariant: sender tag size" }
        require(frameSalt.size == SignalingEnvelope.FRAME_SALT_SIZE) { "Invariant: frame salt size" }
        require(timestampMillis in 1..SignalingEnvelope.MAX_TIMESTAMP) { "Invariant: timestamp range" }
        require(SignalingEnvelope.isValidSealedLength(sealedLength)) { "Invariant: sealed length" }
    }

    override fun toString(): String = "SignalingHeader(v$major.$minor)"
}

/** A structurally valid frame. Nothing in it is authenticated yet: the caller verifies before trusting any field. */
class ParsedSignalingFrame internal constructor(private val frame: ByteArray, val header: SignalingHeader) {
    /** Header bytes, the AEAD associated data input. */
    fun headerBytes(): ByteArray = frame.copyOfRange(0, SignalingEnvelope.HEADER_SIZE)

    /** Everything the signature covers. */
    fun signedBytes(): ByteArray = frame.copyOfRange(0, signatureOffset())

    fun sealed(): ByteArray = frame.copyOfRange(SignalingEnvelope.HEADER_SIZE, signatureOffset())

    fun signature(): ByteArray = frame.copyOfRange(signatureOffset(), frame.size)

    private fun signatureOffset() = SignalingEnvelope.HEADER_SIZE + header.sealedLength

    override fun toString(): String = "ParsedSignalingFrame($header)"
}

/** Byte layout of signaling envelopes. Pure structure: sealing and signatures live in core:signaling. */
object SignalingEnvelope {
    const val HEADER_SIZE = 45

    /** Byte 2 of every signaling frame; the message type travels sealed (ADR-039). */
    const val FRAME_KIND = 1
    private const val KIND_OFFSET = 2
    const val SENDER_TAG_SIZE = 16
    const val FRAME_SALT_SIZE = 16

    /** Size of the session nonce at the start of the sealed plaintext (PROTOCOL.md section 2.6). */
    const val SESSION_NONCE_SIZE = 16
    const val SIGNATURE_SIZE = 64

    /** XChaCha20-Poly1305 nonce plus tag. */
    const val SEAL_OVERHEAD = 40
    const val MAX_TIMESTAMP = 1L shl 53

    val padding = PaddingBuckets(256, 1024, 4096, 12_288)

    /** 12,437 bytes: the bound every transport and parser enforces before touching a frame. */
    val MAX_FRAME_SIZE = HEADER_SIZE + SEAL_OVERHEAD + padding.largest + SIGNATURE_SIZE
    const val MIN_FRAME_SIZE = HEADER_SIZE + SEAL_OVERHEAD + 256 + SIGNATURE_SIZE

    fun isValidSealedLength(length: Int): Boolean = padding.isBucket(length - SEAL_OVERHEAD)

    fun encodeHeader(header: SignalingHeader): ByteArray = WireWriter(HEADER_SIZE)
        .u8(header.major)
        .u8(header.minor)
        .u8(FRAME_KIND)
        .bytes(header.senderTag.raw())
        .i64(header.timestampMillis)
        .bytes(header.frameSalt.raw())
        .u16(header.sealedLength)
        .toByteArray()

    fun assemble(header: ByteArray, sealed: ByteArray, signature: ByteArray): ByteArray {
        require(header.size == HEADER_SIZE && isValidSealedLength(sealed.size) && signature.size == SIGNATURE_SIZE) {
            "Invariant: envelope part sizes"
        }
        return header + sealed + signature
    }

    /**
     * Structural parse, in the order of PROTOCOL.md section 2.6: size bound first, then the major version, then each
     * field's range. O(frame size). Total.
     */
    fun parse(frame: ByteArray): Outcome<ParsedSignalingFrame> {
        if (frame.size > MAX_FRAME_SIZE) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        if (frame.isEmpty()) return failure(ErrorCode.PROTOCOL_TRUNCATED)
        if (frame[0].toInt() != ProtocolVersion.MAJOR) return failure(ErrorCode.PROTOCOL_UNSUPPORTED_VERSION)
        if (frame.size < MIN_FRAME_SIZE) return failure(ErrorCode.PROTOCOL_TRUNCATED)
        if (frame[KIND_OFFSET].toInt() != FRAME_KIND) return failure(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
        return parseWire(frame, requireEnd = false) { reader ->
            val major = reader.u8()
            val minor = reader.u8()
            reader.u8() // the frame kind, checked above
            val tag = WireBytes.adopt(reader.fixed(SENDER_TAG_SIZE))
            val timestamp = reader.i64()
            val salt = WireBytes.adopt(reader.fixed(FRAME_SALT_SIZE))
            val sealedLength = reader.u16()
            val fieldsValid = timestamp in 1..MAX_TIMESTAMP && isValidSealedLength(sealedLength)
            if (!fieldsValid) throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
            val expected = HEADER_SIZE + sealedLength + SIGNATURE_SIZE
            if (frame.size < expected) throw WireException(ErrorCode.PROTOCOL_TRUNCATED)
            if (frame.size > expected) throw WireException(ErrorCode.PROTOCOL_TRAILING_BYTES)
            ParsedSignalingFrame(
                frame,
                SignalingHeader(tag, timestamp, salt, sealedLength, major, minor)
            )
        }
    }
}
