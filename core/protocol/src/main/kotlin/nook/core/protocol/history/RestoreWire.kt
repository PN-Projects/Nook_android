package nook.core.protocol.history

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireReader
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/**
 * Partner-assisted restore (PROTOCOL.md section 16.2, ADR-072), carried as the payload of a Restore chat message
 * (type 13) inside the chat ratchet. The source phone sends; the restoring phone (the requester) acknowledges.
 */
sealed interface RestoreMessage {
    /**
     * Source: a round of pages starts; [messages] is how many messages this restore sends in all (for progress), and
     * [seq] is the next page's sequence number. A source that heard no Ack for a while starts a new round from its
     * stored cursor (ADR-072 amendment item 18); the requester then expects [seq] and forgets the old round.
     */
    class Plan(val messages: Long, val seq: Long = 0) : RestoreMessage {
        override fun equals(other: Any?): Boolean = other is Plan && other.messages == messages && other.seq == seq
        override fun hashCode(): Int = 31 * messages.hashCode() + seq.hashCode()
        override fun toString(): String = "Plan"
    }

    /** Source: page [seq] of messages, newest first; every identifier is below the previous page's oldest. */
    class Page(val seq: Long, val items: List<RestoreItem>) : RestoreMessage {
        override fun equals(other: Any?): Boolean = other is Page && other.seq == seq && other.items == items
        override fun hashCode(): Int = 31 * seq.hashCode() + items.hashCode()
        override fun toString(): String = "Page(items=${items.size})"
    }

    /** Requester: page [seq] is stored; [oldest] is its oldest identifier, where the next session resumes. */
    class Ack(val seq: Long, val oldest: MessageId) : RestoreMessage {
        override fun equals(other: Any?): Boolean = other is Ack && other.seq == seq && other.oldest == oldest
        override fun hashCode(): Int = 31 * seq.hashCode() + oldest.hashCode()
        override fun toString(): String = "Ack"
    }

    /** Source: every page was acknowledged; [messages] were restored in all. */
    class Done(val messages: Long) : RestoreMessage {
        override fun equals(other: Any?): Boolean = other is Done && other.messages == messages
        override fun hashCode(): Int = messages.hashCode()
        override fun toString(): String = "Done"
    }

    /** Either: the restore ends here; what was imported stays. */
    data object Cancel : RestoreMessage
}

/** The kinds a restore carries. Only text in this version; a new kind needs a new Caps bit (ADR-072). */
enum class RestoreKind(val id: Int) { Text(1) }

/**
 * One message as the requester will hold it. [mine]: the requester wrote it. [read]: for the requester's own message,
 * the partner read it; for the partner's, the requester had read it. Bodies are content and never printed.
 */
@Suppress("LongParameterList") // One parameter per wire field (PROTOCOL.md section 16.2).
class RestoreItem(
    val id: MessageId,
    val mine: Boolean,
    val read: Boolean,
    val kind: RestoreKind,
    val createdAt: Long,
    val editedAt: Long?,
    val captureProtected: Boolean,
    val replyTo: MessageId?,
    val body: String,
) {
    override fun equals(other: Any?): Boolean = other is RestoreItem && other.id == id && other.mine == mine &&
        other.read == read && other.kind == kind && other.createdAt == createdAt && other.editedAt == editedAt &&
        other.captureProtected == captureProtected && other.replyTo == replyTo && other.body == body

    override fun hashCode(): Int = listOf(id, mine, read, kind, createdAt, editedAt, captureProtected, replyTo, body)
        .hashCode()

    override fun toString(): String = "RestoreItem($kind)"
}

/** Total codec for [RestoreMessage]: any input yields a message or a typed error (rule 6). */
object RestoreCodec {
    /** The largest encoded message: one maximum text and its fields fit, under the chat's 10 KiB padding class. */
    const val MAX_MESSAGE = 9000
    const val MAX_PAGE_ITEMS = 400
    const val MAX_BODY_BYTES = 8192
    const val MAX_COUNT = 0x7FFF_FFFFL
    const val MAX_SEQ = 0xFFFF_FFFFL

    /** Times are milliseconds within the 48 bits a message identifier holds. */
    const val MAX_TIME = (1L shl 48) - 1

    /** The first byte of an encoded Page, so a receiver can bound pages apart from the rest before decoding. */
    const val PAGE_TYPE: Byte = 2

    private const val PLAN = 1
    private const val PAGE = PAGE_TYPE.toInt()
    private const val ACK = 3
    private const val DONE = 4
    private const val CANCEL = 5
    private const val MINE = 1
    private const val READ = 2
    private const val EDITED = 4
    private const val PROTECTED = 8
    private const val REPLY = 16
    private const val KNOWN_FLAGS = MINE or READ or EDITED or PROTECTED or REPLY
    private const val COUNT_SIZE = 1 + 4
    private const val PLAN_SIZE = 1 + 4 + 4
    private const val ACK_SIZE = 1 + 4 + MessageId.SIZE
    private const val PAGE_HEADER = 1 + 4 + 2
    private const val TIME_SIZE = 8
    private const val LENGTH_SIZE = 2

    /** The encoded size of [item] inside a page, so a sender can fill pages up to [MAX_MESSAGE]. O(body). */
    fun itemSize(item: RestoreItem): Int = MessageId.SIZE + 1 + 1 + TIME_SIZE +
        (if (item.editedAt != null) TIME_SIZE else 0) + (if (item.replyTo != null) MessageId.SIZE else 0) +
        LENGTH_SIZE + item.body.toByteArray(Charsets.UTF_8).size

    /** What a page holds before its items. */
    const val PAGE_OVERHEAD = PAGE_HEADER

    fun encode(message: RestoreMessage): ByteArray {
        val bytes = when (message) {
            is RestoreMessage.Plan -> WireWriter(PLAN_SIZE).u8(PLAN).u32(count(message.messages)).u32(seq(message.seq))
                .toByteArray()
            is RestoreMessage.Done -> WireWriter(COUNT_SIZE).u8(DONE).u32(count(message.messages)).toByteArray()
            is RestoreMessage.Ack -> WireWriter(ACK_SIZE).u8(ACK).u32(seq(message.seq)).bytes(message.oldest.bytes)
                .toByteArray()
            RestoreMessage.Cancel -> byteArrayOf(CANCEL.toByte())
            is RestoreMessage.Page -> encodePage(message)
        }
        require(bytes.size <= MAX_MESSAGE) { "Invariant: restore message size" }
        return bytes
    }

    private fun encodePage(page: RestoreMessage.Page): ByteArray {
        require(page.items.size in 1..MAX_PAGE_ITEMS) { "Invariant: page size" }
        require(page.items.zipWithNext().all { (a, b) -> a.id > b.id }) { "Invariant: newest first, distinct" }
        val size = PAGE_HEADER + page.items.sumOf(::itemSize)
        require(size <= MAX_MESSAGE) { "Invariant: restore message size" }
        val writer = WireWriter(size).u8(PAGE).u32(seq(page.seq)).u16(page.items.size)
        page.items.forEach { item ->
            val body = item.body.toByteArray(Charsets.UTF_8)
            require(body.size in 1..MAX_BODY_BYTES) { "Invariant: body size" }
            require(item.createdAt in 0..MAX_TIME && (item.editedAt ?: 0) in 0..MAX_TIME) { "Invariant: times" }
            val flags = (if (item.mine) MINE else 0) or (if (item.read) READ else 0) or
                (if (item.editedAt != null) EDITED else 0) or (if (item.captureProtected) PROTECTED else 0) or
                (if (item.replyTo != null) REPLY else 0)
            writer.bytes(item.id.bytes).u8(flags).u8(item.kind.id).i64(item.createdAt)
            item.editedAt?.let { writer.i64(it) }
            item.replyTo?.let { writer.bytes(it.bytes) }
            writer.u16(body.size).bytes(body)
        }
        return writer.toByteArray()
    }

    fun decode(bytes: ByteArray): Outcome<RestoreMessage> {
        if (bytes.size > MAX_MESSAGE) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        return parseWire(bytes) { reader ->
            when (reader.u8()) {
                PLAN -> RestoreMessage.Plan(reader.count(), reader.u32())
                PAGE -> readPage(reader)
                ACK -> RestoreMessage.Ack(reader.u32(), reader.id())
                DONE -> RestoreMessage.Done(reader.count())
                CANCEL -> RestoreMessage.Cancel
                else -> throw WireException(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
            }
        }
    }

    private fun readPage(reader: WireReader): RestoreMessage.Page {
        val seq = reader.u32()
        val count = reader.u16()
        if (count !in 1..MAX_PAGE_ITEMS) throw fieldError()
        var previous: MessageId? = null
        val items = List(count) {
            readItem(reader).also { item ->
                // Newest first and distinct: a page never holds one message twice.
                if (previous?.let { item.id < it } == false) throw fieldError()
                previous = item.id
            }
        }
        return RestoreMessage.Page(seq, items)
    }

    private fun readItem(reader: WireReader): RestoreItem {
        val id = reader.id()
        val flags = reader.u8()
        if (flags and KNOWN_FLAGS.inv() != 0) throw fieldError()
        val kindId = reader.u8()
        val kind = RestoreKind.entries.firstOrNull { it.id == kindId } ?: throw fieldError()
        val createdAt = reader.time()
        val editedAt = if (flags and EDITED != 0) reader.time() else null
        val replyTo = if (flags and REPLY != 0) reader.id() else null
        val body = reader.utf8(reader.u16(), 1, MAX_BODY_BYTES)
        return RestoreItem(
            id = id,
            mine = flags and MINE != 0,
            read = flags and READ != 0,
            kind = kind,
            createdAt = createdAt,
            editedAt = editedAt,
            captureProtected = flags and PROTECTED != 0,
            replyTo = replyTo,
            body = body,
        )
    }

    private fun WireReader.id(): MessageId = MessageId.fromBytes(fixed(MessageId.SIZE)) ?: throw fieldError()

    private fun WireReader.time(): Long = i64().also { if (it !in 0..MAX_TIME) throw fieldError() }

    private fun WireReader.count(): Long = u32().also { if (it > MAX_COUNT) throw fieldError() }

    private fun count(value: Long): Long = value.also { require(it in 0..MAX_COUNT) { "Invariant: count" } }

    private fun seq(value: Long): Long = value.also { require(it in 0..MAX_SEQ) { "Invariant: sequence" } }

    private fun fieldError() = WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
}
