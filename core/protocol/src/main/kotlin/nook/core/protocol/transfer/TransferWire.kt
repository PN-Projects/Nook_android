package nook.core.protocol.transfer

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.chat.MessageId
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireReader
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/** Why a transfer stopped (PROTOCOL.md section 7). */
enum class AbortReason(val id: Int) {
    Declined(1),
    Unavailable(2),
    Corrupt(3),
    Cancelled(4),
    NoSpace(5),
    ;

    companion object {
        fun fromId(id: Int): AbortReason? = entries.firstOrNull { it.id == id }
    }
}

/**
 * Transfer channel messages (PROTOCOL.md section 7, ADR-068). [id] is the attachment message's id. A chunk's bytes
 * are already sealed under the attachment's transfer key; this layer only frames them.
 */
sealed interface TransferMessage {
    val id: MessageId

    data class Request(override val id: MessageId, val firstChunk: Long) : TransferMessage

    class Chunk(override val id: MessageId, val index: Long, val last: Boolean, sealed: ByteArray) : TransferMessage {
        val sealed: ByteArray = sealed.copyOf()

        override fun equals(other: Any?): Boolean = other is Chunk && other.id == id && other.index == index &&
            other.last == last && other.sealed.contentEquals(sealed)

        override fun hashCode(): Int = id.hashCode() * HASH_PRIME + index.hashCode()

        override fun toString(): String = "Chunk(index=$index, last=$last, size=${sealed.size})"

        private companion object {
            const val HASH_PRIME = 31
        }
    }

    data class Ack(override val id: MessageId, val nextChunk: Long) : TransferMessage

    data class Done(override val id: MessageId) : TransferMessage

    data class Abort(override val id: MessageId, val reason: AbortReason) : TransferMessage
}

sealed interface DecodedTransfer {
    data class Message(val message: TransferMessage) : DecodedTransfer

    data class IgnoredUnknown(val typeId: Int) : DecodedTransfer
}

/** The transfer codec: total, bounded, no allocation from an unchecked length. */
object TransferCodec {
    /** A 16 KiB transfer frame less header, nonce and tag (PROTOCOL.md section 4). */
    const val MAX_PAYLOAD = 16 * 1024 - 12 - 24 - 16

    /** Plaintext bytes in every chunk but the last. */
    const val CHUNK_SIZE = 16_000
    const val TAG_SIZE = 16
    const val MAX_SEALED = CHUNK_SIZE + TAG_SIZE
    const val MIN_SEALED = 1 + TAG_SIZE

    /** The largest chunk index: a 2 GiB file is 134,218 chunks. */
    const val MAX_INDEX = 0xFFFF_FFFFL

    private const val REQUEST = 1
    private const val CHUNK = 2
    private const val ACK = 3
    private const val DONE = 4
    private const val ABORT = 5
    private const val LAST = 1
    private const val CHUNK_FIXED = 1 + MessageId.SIZE + Int.SIZE_BYTES + 1 + 2

    /** The number of chunks a file of [size] bytes is cut into; [size] must be positive. */
    fun chunkCount(size: Long): Long {
        require(size > 0) { "Invariant: an attachment is never empty" }
        return (size + CHUNK_SIZE - 1) / CHUNK_SIZE
    }

    /** The plaintext length of chunk [index] of a file of [size] bytes. */
    fun chunkLength(size: Long, index: Long): Int {
        val count = chunkCount(size)
        require(index in 0 until count) { "Invariant: chunk index inside the file" }
        return if (index == count - 1) (size - index * CHUNK_SIZE).toInt() else CHUNK_SIZE
    }

    fun encode(message: TransferMessage): Outcome<ByteArray> = try {
        Outcome.Success(encodeBody(message))
    } catch (invalid: WireException) {
        failure(invalid.code)
    }

    private fun encodeBody(message: TransferMessage): ByteArray = when (message) {
        is TransferMessage.Request -> indexed(REQUEST, message.id, message.firstChunk)
        is TransferMessage.Ack -> indexed(ACK, message.id, message.nextChunk)
        is TransferMessage.Done -> WireWriter(1 + MessageId.SIZE).u8(DONE).bytes(message.id.bytes).toByteArray()
        is TransferMessage.Abort -> WireWriter(1 + MessageId.SIZE + 1)
            .u8(ABORT).bytes(message.id.bytes).u8(message.reason.id).toByteArray()
        is TransferMessage.Chunk -> {
            if (message.index !in 0..MAX_INDEX) throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
            if (message.sealed.size !in MIN_SEALED..MAX_SEALED) throw WireException(ErrorCode.PROTOCOL_OVERSIZE)
            WireWriter(CHUNK_FIXED + message.sealed.size)
                .u8(CHUNK).bytes(message.id.bytes).u32(message.index).u8(if (message.last) LAST else 0)
                .u16(message.sealed.size).bytes(message.sealed)
                .toByteArray()
        }
    }

    private fun indexed(type: Int, id: MessageId, index: Long): ByteArray {
        if (index !in 0..MAX_INDEX) throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
        return WireWriter(1 + MessageId.SIZE + Int.SIZE_BYTES).u8(type).bytes(id.bytes).u32(index).toByteArray()
    }

    /** Total. Unknown types and flag bits are accepted only from a newer minor, which may also append fields. */
    fun decode(bytes: ByteArray, senderMinor: Int): Outcome<DecodedTransfer> {
        if (bytes.size > MAX_PAYLOAD) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        val newer = senderMinor > ProtocolVersion.MINOR
        return parseWire(bytes) { reader ->
            val decoded = when (val type = reader.u8()) {
                REQUEST -> message(TransferMessage.Request(reader.id(), reader.u32()))
                ACK -> message(TransferMessage.Ack(reader.id(), reader.u32()))
                DONE -> message(TransferMessage.Done(reader.id()))
                ABORT -> {
                    val id = reader.id()
                    val reason = AbortReason.fromId(reader.u8())
                    when {
                        reason != null -> message(TransferMessage.Abort(id, reason))
                        // A newer phone's reason is still an abort; it reads as cancelled here.
                        newer -> message(TransferMessage.Abort(id, AbortReason.Cancelled))
                        else -> throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
                    }
                }
                CHUNK -> message(readChunk(reader, newer))
                else -> {
                    if (!newer) throw WireException(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
                    DecodedTransfer.IgnoredUnknown(type)
                }
            }
            if (newer) reader.skip(reader.remaining)
            decoded
        }
    }

    private fun message(message: TransferMessage) = DecodedTransfer.Message(message)

    private fun readChunk(reader: WireReader, newer: Boolean): TransferMessage.Chunk {
        val id = reader.id()
        val index = reader.u32()
        val flags = reader.u8()
        if (!newer && flags and LAST.inv() != 0) throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
        val sealed = reader.bytes(reader.u16(), MIN_SEALED, MAX_SEALED)
        return TransferMessage.Chunk(id, index, flags and LAST != 0, sealed)
    }

    private fun WireReader.id(): MessageId = MessageId.fromBytes(fixed(MessageId.SIZE))!!
}
