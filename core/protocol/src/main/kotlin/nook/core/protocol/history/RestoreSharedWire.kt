package nook.core.protocol.history

import nook.core.common.error.ErrorCode
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.CollectionId
import nook.core.protocol.shared.OpKind
import nook.core.protocol.shared.PositionKeys
import nook.core.protocol.shared.SharedCodec
import nook.core.protocol.shared.WireOp
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireReader
import nook.core.protocol.wire.WireWriter

/**
 * One row of a shared collection inside a restore (PROTOCOL.md section 16.4, ADR-103), already as the requester will
 * hold it: the source turned its authors round, so "mine" here means the requester's. A collection travels as its
 * [CollectionRecord] first (which starts it afresh on the requester), then its [ItemRecord]s and [OpRecord]s: the
 * compacted state with the operations it still keeps, never more than the source holds. Values are content and are
 * never printed.
 */
sealed interface SharedRecord {
    val collection: CollectionId
}

/**
 * A collection's counters (DATA_MODEL.md SharedCollection) for the requester: its own highest counter, the source's
 * operations it holds (1 to [held]), the causal context and clock of the source's latest operation, what the source
 * holds of the requester's ([acked]), and the Lamport [clock]. Counts and sizes are not sent: the requester counts what
 * it stores.
 */
data class CollectionRecord(
    override val collection: CollectionId,
    val originMine: Boolean,
    val ownCounter: Long,
    val held: Long,
    val partnerSeen: Long,
    val acked: Long,
    val clock: Long,
    val partnerClock: Long,
) : SharedRecord {
    init {
        require(listOf(ownCounter, held, partnerSeen, acked).all { it in 0..SharedCodec.MAX_COUNTER }) {
            "Invariant: counters"
        }
        require(clock in 0..SharedCodec.MAX_CLOCK && partnerClock in 0..clock) { "Invariant: clocks" }
        require(acked <= ownCounter && partnerSeen <= ownCounter) { "Invariant: causal context" }
    }
}

/** One item's materialized state (DATA_MODEL.md SharedItem) for the requester; registers keep their writer. */
@Suppress("LongParameterList") // One parameter per wire field (PROTOCOL.md section 16.4).
class ItemRecord(
    override val collection: CollectionId,
    val item: MessageId,
    val type: Int,
    value: ByteArray?,
    val valueClock: Long,
    val valueMine: Boolean,
    val position: String?,
    val positionClock: Long,
    val positionMine: Boolean,
    val addMine: Long,
    val addPartner: Long,
    val clearedMine: Long,
    val clearedPartner: Long,
    val deleted: Boolean,
    val gcPending: Boolean,
    val ops: Int,
) : SharedRecord {
    private val valueBytes: ByteArray? = value?.copyOf()

    val value: ByteArray? get() = valueBytes?.copyOf()

    /** The value's length, without a copy; -1 when there is none. */
    val valueSize: Int get() = valueBytes?.size ?: -1

    init {
        require(type in 0..SharedCodec.MAX_ITEM_TYPE) { "Invariant: item type" }
        require(valueBytes == null || valueBytes.size <= SharedCodec.MAX_VALUE) { "Invariant: value size" }
        require(position == null || PositionKeys.isValid(position)) { "Invariant: position key" }
        require(valueClock in 0..SharedCodec.MAX_CLOCK && positionClock in 0..SharedCodec.MAX_CLOCK) {
            "Invariant: clocks"
        }
        require(listOf(addMine, addPartner, clearedMine, clearedPartner).all { it in 0..SharedCodec.MAX_COUNTER }) {
            "Invariant: counters"
        }
        require(ops in 0..RestoreSharedCodec.MAX_ITEM_OPS) { "Invariant: operation count" }
    }

    @Suppress("ComplexCondition") // Field-by-field equality, nothing more.
    override fun equals(other: Any?): Boolean = other is ItemRecord && other.collection == collection &&
        other.item == item && other.type == type && other.valueBytes.contentEquals(valueBytes) &&
        other.valueClock == valueClock && other.valueMine == valueMine && other.position == position &&
        other.positionClock == positionClock && other.positionMine == positionMine && other.addMine == addMine &&
        other.addPartner == addPartner && other.clearedMine == clearedMine &&
        other.clearedPartner == clearedPartner && other.deleted == deleted && other.gcPending == gcPending &&
        other.ops == ops

    override fun hashCode(): Int = 31 * collection.hashCode() + item.hashCode()

    override fun toString(): String = "ItemRecord(redacted)"
}

/** One stored operation; [mine]: the requester wrote it (the source's partner operations become the requester's). */
class OpRecord(override val collection: CollectionId, val mine: Boolean, val op: WireOp) : SharedRecord {
    override fun equals(other: Any?): Boolean =
        other is OpRecord && other.collection == collection && other.mine == mine && other.op.sameAs(op)

    override fun hashCode(): Int = 31 * collection.hashCode() + op.hashCode()

    override fun toString(): String = "OpRecord(${op.kind})"
}

/**
 * What the source gives in this restore (HISTORY_AND_RESTORE.md section 3 step 5, ADR-103): messages always (within
 * [from] to [to], epoch milliseconds inclusive, when set), and photos, videos, voice notes and files ([media]),
 * stickers ([stickers]) and shared collections ([collections]) as chosen. Everything is the default.
 */
data class RestoreScope(
    val media: Boolean = true,
    val stickers: Boolean = true,
    val collections: Boolean = true,
    val from: Long? = null,
    val to: Long? = null,
) {
    init {
        require((from ?: 0) in 0..RestoreCodec.MAX_TIME && (to ?: 0) in 0..RestoreCodec.MAX_TIME) { "Invariant: time" }
        require(from == null || to == null || from <= to) { "Invariant: range" }
    }

    /** Whether a message created at [createdAt] is inside the date range. O(1). */
    fun covers(createdAt: Long): Boolean = (from == null || createdAt >= from) && (to == null || createdAt <= to)

    val everything: Boolean get() = this == EVERYTHING

    companion object {
        val EVERYTHING = RestoreScope()

        /** "Chat only": text messages, nothing else. */
        val CHAT_ONLY = RestoreScope(media = false, stickers = false, collections = false)
    }
}

/** The wire form of [SharedRecord]s and [RestoreScope] (PROTOCOL.md section 16.4). Total, like [RestoreCodec]. */
internal object RestoreSharedCodec {
    /** Per item: the partner's headroom over this phone's own bound (SharedLimits.MAX_ITEM_OPS times two). */
    const val MAX_ITEM_OPS = 512

    /** Records in one SharedPage; each is at least 52 bytes, so a full page is far below the message bound. */
    const val MAX_RECORDS = 160

    private const val COLLECTION = 1
    private const val ITEM = 2
    private const val OP = 3
    private const val ORIGIN_MINE = 1
    private const val OP_MINE = 1
    private const val DELETED = 1
    private const val GC_PENDING = 2
    private const val HAS_VALUE = 4
    private const val HAS_POSITION = 8
    private const val VALUE_MINE = 16
    private const val POSITION_MINE = 32
    private const val ITEM_FLAGS = DELETED or GC_PENDING or HAS_VALUE or HAS_POSITION or VALUE_MINE or POSITION_MINE
    private const val SCOPE_MEDIA = 1
    private const val SCOPE_STICKERS = 2
    private const val SCOPE_COLLECTIONS = 4
    private const val SCOPE_FROM = 8
    private const val SCOPE_TO = 16
    private const val TIME_SIZE = 8
    private const val SCOPE_FLAGS = SCOPE_MEDIA or SCOPE_STICKERS or SCOPE_COLLECTIONS or SCOPE_FROM or SCOPE_TO

    /** Kind and collection identifier. */
    private const val HEAD = 1 + CollectionId.SIZE

    /** Origin, four counters, two clocks. */
    private const val COLLECTION_BODY = 1 + 4 * 4 + 8 + 8

    /** Identifier, type, flags, two clocks, four counters, operation count. */
    private const val ITEM_BODY = MessageId.SIZE + 1 + 1 + 8 + 8 + 4 * 4 + 2

    /** Encoded size of [record]. O(value). */
    fun size(record: SharedRecord): Int = HEAD + when (record) {
        is CollectionRecord -> COLLECTION_BODY
        is ItemRecord -> ITEM_BODY + (if (record.valueSize >= 0) 2 + record.valueSize else 0) +
            (record.position?.let { 1 + it.length } ?: 0)
        is OpRecord -> 1 + record.op.size
    }

    fun write(writer: WireWriter, record: SharedRecord) {
        val kind = when (record) {
            is CollectionRecord -> COLLECTION
            is ItemRecord -> ITEM
            is OpRecord -> OP
        }
        writer.u8(kind).u16(record.collection.type).bytes(record.collection.instance)
        when (record) {
            is CollectionRecord -> writer.u8(if (record.originMine) ORIGIN_MINE else 0).u32(record.ownCounter)
                .u32(record.held).u32(record.partnerSeen).u32(record.acked).i64(record.clock).i64(record.partnerClock)
            is ItemRecord -> writeItem(writer, record)
            is OpRecord -> writeOp(writer.u8(if (record.mine) OP_MINE else 0), record.op)
        }
    }

    private fun writeItem(writer: WireWriter, item: ItemRecord) {
        val value = item.value
        val flags = (if (item.deleted) DELETED else 0) or (if (item.gcPending) GC_PENDING else 0) or
            (if (value != null) HAS_VALUE else 0) or (if (item.position != null) HAS_POSITION else 0) or
            (if (item.valueMine) VALUE_MINE else 0) or (if (item.positionMine) POSITION_MINE else 0)
        writer.bytes(item.item.bytes).u8(item.type).u8(flags).i64(item.valueClock).i64(item.positionClock)
            .u32(item.addMine).u32(item.addPartner).u32(item.clearedMine).u32(item.clearedPartner).u16(item.ops)
        value?.let { writer.u16(it.size).bytes(it) }
        item.position?.let { writer.u8(it.length).bytes(it.toByteArray(Charsets.US_ASCII)) }
    }

    private fun writeOp(writer: WireWriter, op: WireOp) {
        writer.u32(op.counter).u32(op.seen).i64(op.clock).u8(op.kind.id).bytes(op.item)
        when (op.kind) {
            OpKind.Add -> writer.u8(op.itemType)
            OpKind.Remove -> Unit
            OpKind.SetValue -> op.value!!.let { writer.u16(it.size).bytes(it) }
            OpKind.SetPosition -> op.position!!.let { writer.u8(it.length).bytes(it.toByteArray(Charsets.US_ASCII)) }
        }
    }

    fun read(reader: WireReader): SharedRecord {
        val kind = reader.u8()
        val type = reader.u16()
        if (type == 0) throw fieldError()
        val collection = CollectionId(type, reader.fixed(CollectionId.INSTANCE_SIZE))
        return when (kind) {
            COLLECTION -> readCollection(reader, collection)
            ITEM -> readItem(reader, collection)
            OP -> {
                val flags = reader.u8()
                if (flags and OP_MINE.inv() != 0) throw fieldError()
                OpRecord(collection, flags == OP_MINE, readOp(reader))
            }
            else -> throw fieldError()
        }
    }

    private fun readCollection(reader: WireReader, collection: CollectionId): CollectionRecord {
        val origin = reader.u8()
        if (origin and ORIGIN_MINE.inv() != 0) throw fieldError()
        val own = reader.counter()
        val held = reader.counter()
        val seen = reader.counter()
        val acked = reader.counter()
        val clock = reader.clock()
        val partnerClock = reader.clock()
        if (acked > own || seen > own || partnerClock > clock) throw fieldError()
        return CollectionRecord(collection, origin == ORIGIN_MINE, own, held, seen, acked, clock, partnerClock)
    }

    private fun readItem(reader: WireReader, collection: CollectionId): ItemRecord {
        val item = MessageId.fromBytes(reader.fixed(MessageId.SIZE)) ?: throw fieldError()
        val type = reader.u8()
        val flags = reader.u8()
        if (flags and ITEM_FLAGS.inv() != 0) throw fieldError()
        val valueClock = reader.clock()
        val positionClock = reader.clock()
        val addMine = reader.counter()
        val addPartner = reader.counter()
        val clearedMine = reader.counter()
        val clearedPartner = reader.counter()
        val ops = reader.u16()
        if (ops > MAX_ITEM_OPS) throw fieldError()
        val value = if (flags and HAS_VALUE != 0) reader.bytes(reader.u16(), 0, SharedCodec.MAX_VALUE) else null
        val position = if (flags and HAS_POSITION != 0) readPosition(reader) else null
        return ItemRecord(
            collection, item, type, value, valueClock, flags and VALUE_MINE != 0, position, positionClock,
            flags and POSITION_MINE != 0, addMine, addPartner, clearedMine, clearedPartner, flags and DELETED != 0,
            flags and GC_PENDING != 0, ops,
        )
    }

    private fun readOp(reader: WireReader): WireOp {
        val counter = reader.counter()
        val seen = reader.counter()
        val clock = reader.clock()
        if (counter == 0L || clock == 0L) throw fieldError()
        val kindId = reader.u8()
        val kind = OpKind.entries.firstOrNull { it.id == kindId } ?: throw fieldError()
        val item = reader.fixed(MessageId.SIZE)
        return when (kind) {
            OpKind.Add -> {
                val itemType = reader.u8()
                if (itemType == 0) throw fieldError()
                WireOp(counter, seen, clock, kind, item, itemType = itemType)
            }
            OpKind.Remove -> WireOp(counter, seen, clock, kind, item)
            OpKind.SetValue -> {
                val value = reader.bytes(reader.u16(), 0, SharedCodec.MAX_VALUE)
                WireOp(counter, seen, clock, kind, item, value = value)
            }
            OpKind.SetPosition -> WireOp(counter, seen, clock, kind, item, position = readPosition(reader))
        }
    }

    private fun readPosition(reader: WireReader): String {
        val key = String(reader.bytes(reader.u8(), 1, PositionKeys.MAX_LENGTH), Charsets.US_ASCII)
        if (!PositionKeys.isValid(key)) throw fieldError()
        return key
    }

    /** Flags, then the range bounds that are set. */
    fun scopeSize(scope: RestoreScope): Int =
        1 + (if (scope.from != null) TIME_SIZE else 0) + (if (scope.to != null) TIME_SIZE else 0)

    fun writeScope(writer: WireWriter, scope: RestoreScope) {
        val flags = (if (scope.media) SCOPE_MEDIA else 0) or (if (scope.stickers) SCOPE_STICKERS else 0) or
            (if (scope.collections) SCOPE_COLLECTIONS else 0) or (if (scope.from != null) SCOPE_FROM else 0) or
            (if (scope.to != null) SCOPE_TO else 0)
        writer.u8(flags)
        scope.from?.let { writer.i64(it) }
        scope.to?.let { writer.i64(it) }
    }

    fun readScope(reader: WireReader): RestoreScope {
        val flags = reader.u8()
        if (flags and SCOPE_FLAGS.inv() != 0) throw fieldError()
        val from = if (flags and SCOPE_FROM != 0) reader.time() else null
        val to = if (flags and SCOPE_TO != 0) reader.time() else null
        if (from != null && to != null && from > to) throw fieldError()
        return RestoreScope(
            media = flags and SCOPE_MEDIA != 0,
            stickers = flags and SCOPE_STICKERS != 0,
            collections = flags and SCOPE_COLLECTIONS != 0,
            from = from,
            to = to,
        )
    }

    private fun WireReader.counter(): Long = u32().also { if (it > SharedCodec.MAX_COUNTER) throw fieldError() }

    private fun WireReader.clock(): Long = i64().also { if (it !in 0..SharedCodec.MAX_CLOCK) throw fieldError() }

    private fun WireReader.time(): Long = i64().also { if (it !in 0..RestoreCodec.MAX_TIME) throw fieldError() }

    private fun fieldError() = WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
}
