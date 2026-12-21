package nook.core.protocol.pairing

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.PaddingBuckets
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.WireBytes
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireReader
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/** Pairing message types (PROTOCOL.md section 2.8, ADR-042); ids are frozen wire values. */
enum class PairingType(val id: Int) {
    PairInit(16),
    PairResponse(17),
    PairConfirm(18),
    PairAbort(19),
    PairVerified(20),
    ;

    companion object {
        fun fromId(id: Int): PairingType? = entries.firstOrNull { it.id == id }
    }
}

enum class PairAbortReason(val id: Int) { SasMismatch(1), Expired(2), Cancelled(3), Failure(4) }

/** Pairing bodies: fixed-size fields only (PROTOCOL.md section 2.8; computations in section 2.8.1, ADR-043). */
sealed interface PairingMessage {
    val type: PairingType

    data class PairInit(
        val signingPublicKey: WireBytes,
        val agreementPublicKey: WireBytes,
        val ephemeralPublicKey: WireBytes,
        /** SHA-256 commitment to the invitee's nonce, revealed in [PairConfirm] (ADR-043 item 1). */
        val commitment: WireBytes,
    ) : PairingMessage {
        override val type get() = PairingType.PairInit
    }

    data class PairResponse(
        val ephemeralPublicKey: WireBytes,
        val nonce: WireBytes,
        val signature: WireBytes,
        val confirmation: WireBytes,
    ) : PairingMessage {
        override val type get() = PairingType.PairResponse
    }

    data class PairConfirm(val nonce: WireBytes, val signature: WireBytes, val confirmation: WireBytes) :
        PairingMessage {
        override val type get() = PairingType.PairConfirm
    }

    /**
     * [proof] is present only when the sender reached the safety-word comparison: K(abort label of the sender's role,
     * TH2), so a phone that is comparing accepts an abort only from its partner (ADR-047 item 2).
     */
    data class PairAbort(val reason: PairAbortReason, val proof: WireBytes? = null) : PairingMessage {
        override val type get() = PairingType.PairAbort
    }

    /** Sent when this phone's person tapped "It matches"; [token] proves the handshake secret (ADR-043 item 7). */
    data class PairVerified(val token: WireBytes) : PairingMessage {
        override val type get() = PairingType.PairVerified
    }
}

/** Pairing header fields. The message type is sealed inside, so every pairing frame looks alike (ADR-042). */
class PairingHeader(
    val counter: Long,
    val timestampMillis: Long,
    val major: Int = ProtocolVersion.MAJOR,
    val minor: Int = ProtocolVersion.MINOR,
) {
    init {
        require(major in 0..WireWriter.UBYTE_MAX && minor in 0..WireWriter.UBYTE_MAX) { "Invariant: version bytes" }
        require(counter >= 1 && timestampMillis in 1..PairingEnvelope.MAX_TIMESTAMP) { "Invariant: header ranges" }
    }

    override fun toString(): String = "PairingHeader(v$major.$minor, counter=$counter)"
}

class ParsedPairingFrame internal constructor(private val frame: ByteArray, val header: PairingHeader) {
    fun headerBytes(): ByteArray = frame.copyOfRange(0, PairingEnvelope.HEADER_SIZE)

    fun sealed(): ByteArray = frame.copyOfRange(PairingEnvelope.HEADER_SIZE, frame.size)
}

/** The fixed 317-byte pairing envelope and the pairing body codecs (PROTOCOL.md section 2.8). Total parsers. */
object PairingEnvelope {
    const val HEADER_SIZE = 21

    /** Byte 2 of every pairing frame; the message type travels sealed (ADR-042). */
    const val FRAME_KIND = 16
    const val KEY_SIZE = 32
    const val NONCE_SIZE = 32
    const val SIGNATURE_SIZE = 64
    const val CONFIRMATION_SIZE = 32
    const val SEAL_OVERHEAD = 40
    const val MAX_TIMESTAMP = 1L shl 53

    val padding = PaddingBuckets(256)
    val SEALED_SIZE = SEAL_OVERHEAD + padding.largest
    val FRAME_SIZE = HEADER_SIZE + SEALED_SIZE

    fun encodeHeader(header: PairingHeader): ByteArray = WireWriter(HEADER_SIZE)
        .u8(header.major)
        .u8(header.minor)
        .u8(FRAME_KIND)
        .i64(header.counter)
        .i64(header.timestampMillis)
        .u16(SEALED_SIZE)
        .toByteArray()

    fun assemble(header: ByteArray, sealed: ByteArray): ByteArray {
        require(header.size == HEADER_SIZE && sealed.size == SEALED_SIZE) { "Invariant: pairing part sizes" }
        return header + sealed
    }

    fun parse(frame: ByteArray): Outcome<ParsedPairingFrame> {
        if (frame.size > FRAME_SIZE) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        if (frame.isEmpty()) return failure(ErrorCode.PROTOCOL_TRUNCATED)
        if (frame[0].toInt() != ProtocolVersion.MAJOR) return failure(ErrorCode.PROTOCOL_UNSUPPORTED_VERSION)
        if (frame.size < FRAME_SIZE) return failure(ErrorCode.PROTOCOL_TRUNCATED)
        return parseWire(frame, requireEnd = false) { reader ->
            val major = reader.u8()
            val minor = reader.u8()
            if (reader.u8() != FRAME_KIND) throw WireException(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
            val counter = reader.i64()
            val timestamp = reader.i64()
            val sealedLength = reader.u16()
            if (counter < 1 || timestamp !in 1..MAX_TIMESTAMP || sealedLength != SEALED_SIZE) {
                throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
            }
            ParsedPairingFrame(frame, PairingHeader(counter, timestamp, major, minor))
        }
    }

    fun encodeBody(message: PairingMessage): Outcome<ByteArray> = when (message) {
        is PairingMessage.PairInit -> fixed(
            message.signingPublicKey to KEY_SIZE,
            message.agreementPublicKey to KEY_SIZE,
            message.ephemeralPublicKey to KEY_SIZE,
            message.commitment to NONCE_SIZE,
        )
        is PairingMessage.PairResponse -> fixed(
            message.ephemeralPublicKey to KEY_SIZE,
            message.nonce to NONCE_SIZE,
            message.signature to SIGNATURE_SIZE,
            message.confirmation to CONFIRMATION_SIZE,
        )
        is PairingMessage.PairConfirm -> fixed(
            message.nonce to NONCE_SIZE,
            message.signature to SIGNATURE_SIZE,
            message.confirmation to CONFIRMATION_SIZE,
        )
        is PairingMessage.PairAbort -> {
            val proof = message.proof
            when {
                proof == null -> Outcome.Success(byteArrayOf(message.reason.id.toByte()))
                proof.size != CONFIRMATION_SIZE -> failure(ErrorCode.PROTOCOL_INVALID_FIELD)
                else -> Outcome.Success(byteArrayOf(message.reason.id.toByte()) + proof.raw())
            }
        }
        is PairingMessage.PairVerified -> fixed(message.token to CONFIRMATION_SIZE)
    }

    /** The sealed plaintext body: the type id, then the fixed fields. */
    fun encodeTyped(message: PairingMessage): Outcome<ByteArray> = when (val body = encodeBody(message)) {
        is Outcome.Failure -> body
        is Outcome.Success -> try {
            Outcome.Success(byteArrayOf(message.type.id.toByte()) + body.value)
        } finally {
            body.value.fill(0)
        }
    }

    /** Inverse of [encodeTyped]. Total: an empty input is PROTOCOL_TRUNCATED. */
    fun decodeTyped(typed: ByteArray): Outcome<PairingMessage> {
        if (typed.isEmpty()) return failure(ErrorCode.PROTOCOL_TRUNCATED)
        val body = typed.copyOfRange(1, typed.size)
        return try {
            decodeBody(typed[0].toInt() and BYTE_MASK, body)
        } finally {
            body.fill(0)
        }
    }

    /** Pairing types are all defined in 1.0, so an unknown type is always PROTOCOL_UNKNOWN_TYPE. */
    fun decodeBody(typeId: Int, body: ByteArray): Outcome<PairingMessage> {
        val type = PairingType.fromId(typeId) ?: return failure(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
        return parseWire(body) { reader ->
            when (type) {
                PairingType.PairInit -> PairingMessage.PairInit(
                    reader.blob(KEY_SIZE),
                    reader.blob(KEY_SIZE),
                    reader.blob(KEY_SIZE),
                    reader.blob(NONCE_SIZE),
                )
                PairingType.PairResponse -> PairingMessage.PairResponse(
                    reader.blob(KEY_SIZE),
                    reader.blob(NONCE_SIZE),
                    reader.blob(SIGNATURE_SIZE),
                    reader.blob(CONFIRMATION_SIZE),
                )
                PairingType.PairConfirm -> PairingMessage.PairConfirm(
                    reader.blob(NONCE_SIZE),
                    reader.blob(SIGNATURE_SIZE),
                    reader.blob(CONFIRMATION_SIZE),
                )
                PairingType.PairVerified -> PairingMessage.PairVerified(reader.blob(CONFIRMATION_SIZE))
                PairingType.PairAbort -> {
                    val reasonId = reader.u8()
                    val reason = PairAbortReason.entries.firstOrNull { it.id == reasonId }
                        ?: throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
                    // Exactly 1 byte (no proof) or 33 (with proof); anything else fails expectEnd or the fixed read.
                    val proof = if (reader.remaining > 0) reader.blob(CONFIRMATION_SIZE) else null
                    PairingMessage.PairAbort(reason, proof)
                }
            }
        }
    }

    private const val BYTE_MASK = 0xFF

    private fun WireReader.blob(size: Int) = WireBytes.adopt(fixed(size))

    private fun fixed(vararg fields: Pair<WireBytes, Int>): Outcome<ByteArray> {
        if (fields.any { (value, size) -> value.size != size }) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val writer = WireWriter(fields.sumOf { it.second })
        fields.forEach { writer.bytes(it.first.raw()) }
        return Outcome.Success(writer.toByteArray())
    }
}
