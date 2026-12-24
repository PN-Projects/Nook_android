package nook.core.protocol.watch

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireReader
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/** How soon the guest needs a range (PROTOCOL.md section 8): the host serves a lower value first. */
enum class StreamPriority(val id: Int) {
    /** The player is waiting on these bytes now. */
    Urgent(0),

    /** Read-ahead. */
    Normal(1),

    /** Index or end-of-file metadata the player may want later. */
    Background(2),
    ;

    companion object {
        private val byId = entries.associateBy { it.id }

        fun fromId(id: Int): StreamPriority? = byId[id]
    }
}

/** Why the host did not serve a range. */
enum class StreamRefusal(val id: Int) {
    /** The range does not lie inside the proposed file. */
    OutOfBounds(1),

    /** The host cannot read its file any more (gone, replaced, permission lost). Final for the session. */
    Unavailable(2),

    /** Too many ranges asked at once: an advisory to slow the read-ahead, not an error. */
    Throttled(3),
    ;

    companion object {
        private val byId = entries.associateBy { it.id }

        fun fromId(id: Int): StreamRefusal? = byId[id]
    }
}

/**
 * Stream channel messages (PROTOCOL.md section 8, ADR-076), all bound to one watch session [id]. The guest asks for
 * byte ranges of the host's file; the host answers each with Data chunks in order (the channel is ordered) ending
 * with one marked last, or with a Refused. Requests are numbered by the guest, from 0, as unsigned 32-bit values.
 */
sealed interface StreamMessage {
    val id: WatchId

    /** Guest to host: the [length] bytes at [offset], at most [StreamCodec.MAX_RANGE]. */
    data class Request(
        override val id: WatchId,
        val request: Long,
        val offset: Long,
        val length: Int,
        val priority: StreamPriority,
    ) : StreamMessage

    /** Guest to host: [request] is no longer wanted; the host drops it, queued or half sent. */
    data class Cancel(override val id: WatchId, val request: Long) : StreamMessage

    /** Host to guest: [bytes] at [at] within [request]'s range; [last] closes the request. */
    class Data(
        override val id: WatchId,
        val request: Long,
        val at: Int,
        val last: Boolean,
        bytes: ByteArray,
    ) : StreamMessage {
        val bytes: ByteArray = bytes.copyOf()

        override fun equals(other: Any?): Boolean = other is Data && other.id == id && other.request == request &&
            other.at == at && other.last == last && other.bytes.contentEquals(bytes)

        override fun hashCode(): Int = (id.hashCode() * HASH_PRIME + request.hashCode()) * HASH_PRIME + at

        // The film's bytes never reach a log line.
        override fun toString(): String = "Data(request=$request, at=$at, size=${bytes.size}, last=$last)"

        private companion object {
            const val HASH_PRIME = 31
        }
    }

    /** Host to guest: [request] will not be served, because of [reason]. */
    data class Refused(override val id: WatchId, val request: Long, val reason: StreamRefusal) : StreamMessage
}

/** Encoder and total decoder of [StreamMessage]. Not padded: data chunks are near one size and carry the film. */
object StreamCodec {
    /** The largest range one request may ask for, and the guest's block size: 256 KiB. */
    const val MAX_RANGE = 256 * 1024

    /**
     * The largest data chunk: 16 000 bytes, so a Data message (18 bytes of fields) fits a 16 KiB stream frame with its
     * header, nonce and tag (16 332 bytes of payload). A full block is 17 chunks.
     */
    const val MAX_CHUNK = 16_000

    /** Files of up to 1 TiB, like a Propose ([WatchCodec.MAX_SIZE]). */
    const val MAX_OFFSET = WatchCodec.MAX_SIZE
    const val MAX_REQUEST = 0xFFFF_FFFFL

    /** The fields before a Data message's bytes: type, session, request, offset in the range, last flag. */
    const val DATA_OVERHEAD = 1 + WatchId.SIZE + Int.SIZE_BYTES + Int.SIZE_BYTES + 1

    private const val REQUEST = 1
    private const val CANCEL = 2
    private const val DATA = 3
    private const val REFUSED = 4
    private const val LAST = 1
    private const val ID = WatchId.SIZE
    private const val U32 = Int.SIZE_BYTES
    private const val LONG = Long.SIZE_BYTES

    fun encode(message: StreamMessage): Outcome<ByteArray> = try {
        Outcome.Success(encodeBody(message))
    } catch (invalid: WireException) {
        failure(invalid.code)
    }

    private fun encodeBody(message: StreamMessage): ByteArray = when (message) {
        is StreamMessage.Request -> {
            check(message.request in 0..MAX_REQUEST && message.length in 1..MAX_RANGE)
            check(message.offset in 0 until MAX_OFFSET)
            WireWriter(1 + ID + U32 + LONG + U32 + 1).u8(REQUEST).bytes(message.id.bytes).u32(message.request)
                .i64(message.offset).u32(message.length.toLong()).u8(message.priority.id).toByteArray()
        }
        is StreamMessage.Cancel -> {
            check(message.request in 0..MAX_REQUEST)
            WireWriter(1 + ID + U32).u8(CANCEL).bytes(message.id.bytes).u32(message.request).toByteArray()
        }
        is StreamMessage.Data -> {
            check(message.request in 0..MAX_REQUEST && message.bytes.size in 1..MAX_CHUNK)
            check(message.at >= 0 && message.at.toLong() + message.bytes.size <= MAX_RANGE)
            WireWriter(DATA_OVERHEAD + message.bytes.size).u8(DATA).bytes(message.id.bytes).u32(message.request)
                .u32(message.at.toLong()).u8(if (message.last) LAST else 0).bytes(message.bytes).toByteArray()
        }
        is StreamMessage.Refused -> {
            check(message.request in 0..MAX_REQUEST)
            WireWriter(1 + ID + U32 + 1).u8(REFUSED).bytes(message.id.bytes).u32(message.request)
                .u8(message.reason.id).toByteArray()
        }
    }

    /** Total: any input yields a message or a typed error; trailing bytes are refused. O(n) in the input. */
    fun decode(bytes: ByteArray): Outcome<StreamMessage> = parseWire(bytes) { reader ->
        when (reader.u8()) {
            REQUEST -> {
                val id = id(reader)
                val request = reader.u32()
                val offset = reader.i64()
                if (offset !in 0 until MAX_OFFSET) invalid()
                val length = reader.u32()
                if (length !in 1..MAX_RANGE.toLong()) invalid()
                val priority = StreamPriority.fromId(reader.u8()) ?: invalid()
                StreamMessage.Request(id, request, offset, length.toInt(), priority)
            }
            CANCEL -> StreamMessage.Cancel(id(reader), reader.u32())
            DATA -> decodeData(reader)
            REFUSED -> StreamMessage.Refused(id(reader), reader.u32(), StreamRefusal.fromId(reader.u8()) ?: invalid())
            else -> throw WireException(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
        }
    }

    private fun decodeData(reader: WireReader): StreamMessage.Data {
        val id = id(reader)
        val request = reader.u32()
        val at = reader.u32()
        if (at >= MAX_RANGE) invalid()
        val last = when (reader.u8()) {
            0 -> false
            LAST -> true
            else -> invalid()
        }
        val bytes = reader.bytes(reader.remaining, 1, MAX_CHUNK)
        if (at + bytes.size > MAX_RANGE) invalid()
        return StreamMessage.Data(id, request, at.toInt(), last, bytes)
    }

    private fun id(reader: WireReader) = WatchId(reader.fixed(WatchId.SIZE))

    private fun check(valid: Boolean) {
        if (!valid) throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
    }

    private fun invalid(): Nothing = throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
}
