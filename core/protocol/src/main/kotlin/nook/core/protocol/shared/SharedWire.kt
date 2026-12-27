package nook.core.protocol.shared

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireReader
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/**
 * Feature bits a phone announces in its session capabilities (PROTOCOL.md section 5, Caps), all 64 of them in one
 * Long. Bits 0 to 15 belong to video codec support; protocol features start at bit 16. Bits 0 to 31 travel in every
 * Caps; bits 32 to 63 only in the minor-2 Caps extension (ADR-107), so a partner on minor 1 or older never sees them
 * and a feature on one of them is simply absent there. Bit 32 is on-screen text (ADR-113), bit 33 location's mailbox
 * path and Find each other (ADR-117), bit 34 listen and look together (ADR-118) and bit 35 the call extras (ADR-119);
 * 36 to 63 are reserved here. A bit is only ever
 * acted on when the partner sent it, so an older partner (which never sets it, and ignores it) is never sent a
 * message type it would refuse.
 */
object ProtocolFeatures {
    /** Shared collections sync (PROTOCOL.md section 12) inside the chat ratchet (ADR-066). */
    const val SHARED_SYNC = 1L shl 16

    /** Attachments: chat types 8 to 10 and the transfer channel (PROTOCOL.md sections 6.2 and 7, ADR-068). */
    const val ATTACHMENTS = 1L shl 17

    /** Stickers: chat type 11 and hash-first transfer (PROTOCOL.md sections 6.2 and 13, ADR-070). Needs ATTACHMENTS. */
    const val STICKERS = 1L shl 18

    /** History mirror checks: chat type 12, digests and repair (PROTOCOL.md section 16, ADR-071). */
    const val HISTORY = 1L shl 19

    /** Partner-assisted restore: chat type 13, message pages from the source phone (PROTOCOL.md 16.2, ADR-072). */
    const val RESTORE = 1L shl 20

    /**
     * Restored media: attachment and sticker items in restore pages, MediaPlan and MediaDone (PROTOCOL.md 16.2,
     * ADR-073). Needs RESTORE and ATTACHMENTS; a source sends media items only to a partner that announced it.
     */
    const val RESTORE_MEDIA = 1L shl 21

    /** Watch Together, Sync mode: control message Watch (PROTOCOL.md section 5.1, ADR-075). */
    const val WATCH = 1L shl 22

    /** Watch Together in Stream mode: the stream channel and a Stream Propose (PROTOCOL.md section 8, ADR-076). */
    const val WATCH_STREAM = 1L shl 23

    /**
     * A choice, not an implementation: this phone's Companion Link is on now, so a mailbox Waiting reaches a
     * notification (PROTOCOL.md section 17.1, ADR-083). Announced per session; a partner sends Waiting only to a phone
     * whose last session announced it, so alerts never go out with nobody listening.
     */
    const val ALERTS = 1L shl 24

    /**
     * A choice, not code (ADR-086): announced only with [ALERTS] and while this person keeps "Receive short messages
     * while Nook is closed" on. A partner sends SmallChat only to a phone whose last session announced it.
     */
    const val SMALL_CHAT = 1L shl 25

    /**
     * Together signals: chat type 14, "thinking of you" pulses and "Can you talk?" with its answers (PROTOCOL.md
     * section 14.1, ADR-087).
     */
    const val TOGETHER = 1L shl 26

    /**
     * Live reactions on the overlay channel (PROTOCOL.md section 9, ADR-090). Both phones must announce it: an overlay
     * frame from a partner that did not is a security failure of the session, as for Watch. Bit 26 is held for
     * Together (ADR-087), so this takes 27: one bit, one meaning, on every build (ProtocolFeaturesTest pins them all).
     */
    const val OVERLAY = 1L shl 27

    /**
     * Capture notices: chat type 15, "your partner's phone noticed a screenshot or a screen recording" (PROTOCOL.md
     * section 6.2, ADR-101, FR-MEDIA-11). Bit 28 was reserved for Private calls and left unused by ADR-096.
     */
    const val CAPTURE_NOTICE = 1L shl 28

    /**
     * Restored collections, scope and delay: SharedPlan, SharedPage, SharedAck, SharedDone and Scope in restore
     * payloads (PROTOCOL.md 16.4, ADR-103). Needs RESTORE and SHARED_SYNC; a source sends these kinds only to a partner
     * that announced it, and a requester releases its shared hold only after SharedDone from such a partner.
     */
    const val RESTORE_SHARED = 1L shl 29

    /**
     * Buddy backup: chat type 16, the partner's phone keeps this phone's opaque encrypted backup blob and returns it
     * after re-pairing (PROTOCOL.md section 16.5, ADR-104). Needs ATTACHMENTS (the blob moves on the transfer
     * channel). One bit, one meaning (ProtocolFeaturesTest).
     */
    const val BUDDY = 1L shl 30

    /**
     * Live location on the location channel (PROTOCOL.md section 15.1, ADR-106): LocationUpdate, LocationRequest,
     * LocationAnswer and LocationStop. Both phones must announce it: a location frame from a partner that did not is a
     * security failure of the session, as for the overlay. The last bit of the u32 Caps field.
     */
    const val LOCATION = 1L shl 31

    /**
     * On-screen text over a film: overlay type 2 (PROTOCOL.md section 9.2, ADR-113). The first bit of the minor-2
     * extension (ADR-107), so a partner on minor 1 never sees it and is never sent type 2. Needs [OVERLAY]; a phone
     * sends type 2 only to a partner that announced both, and a type 2 from a partner that did not is malformed.
     */
    const val OVERLAY_TEXT = 1L shl 32

    /**
     * Live location, part 2 (PROTOCOL.md sections 15.2 and 17.1, ADR-117): location over the mailbox (kind 14,
     * Location) while the phones have no session, and Find each other (location types 5 and 6, update mode 3). Only
     * meaningful with [LOCATION]. Both phones must announce it: a phone never sends either to a partner whose Caps
     * lacked it (for the mailbox, the partner's last session), and a Find message from a partner that did not announce
     * it ends location for that session. Travels in the Caps extension (minor 2, ADR-107).
     */
    const val LOCATION_MAILBOX = 1L shl 33

    /**
     * Listen together and look at photos together (PROTOCOL.md section 5.1, ADR-118): watch types 12 to 17 inside
     * control type 7. Both phones must announce it, with WATCH: a watch type from 12 up from a partner that did not is
     * malformed and ends the watch session. Travels only in the minor-2 Caps extension (ADR-107).
     */
    const val LISTEN_VIEW = 1L shl 34

    /**
     * Call extras on the overlay channel (PROTOCOL.md section 9.3, ADR-119): overlay type 3 (the consented snapshot's
     * ask, answer and cancel, and hold hands) and type 4 (a sticker identity over video). Needs [OVERLAY]. A phone
     * never sends type 3 or 4 to a partner whose Caps of the session lacked it, and type 3 or 4 from such a partner
     * is malformed (the overlay goes off for that session). Bits 32 to 63 travel only in the Caps extension (ADR-107).
     */
    const val CALL_EXTRAS = 1L shl 35

    /** True when every bit of [feature] is set in [features]; works for all 64 bits, the sign bit (63) included. */
    fun has(features: Long, feature: Long): Boolean = features and feature == feature
}

/**
 * A shared collection (PROTOCOL.md section 12.1): a [type] registered by a feature and an [instance] (all zero for
 * a singleton such as "countdowns", otherwise the identifier of one list, pack or board). Text form, as stored:
 * four lowercase hex digits of the type, a dot, and the instance's 26-character identifier; text order is byte order.
 */
class CollectionId(val type: Int, instance: ByteArray) : Comparable<CollectionId> {
    private val raw: ByteArray = instance.copyOf()

    init {
        require(type in 1..MAX_TYPE) { "Invariant: collection type" }
        require(raw.size == INSTANCE_SIZE) { "Invariant: instance size" }
    }

    val instance: ByteArray get() = raw.copyOf()

    val text: String by lazy(LazyThreadSafetyMode.PUBLICATION) {
        "%04x".format(type) + SEPARATOR + checkNotNull(MessageId.fromBytes(raw)).text
    }

    override fun compareTo(other: CollectionId): Int = text.compareTo(other.text)

    override fun equals(other: Any?): Boolean = other is CollectionId && other.type == type &&
        other.raw.contentEquals(raw)

    override fun hashCode(): Int = type * HASH_PRIME + raw.contentHashCode()

    override fun toString(): String = "CollectionId($type)"

    companion object {
        const val MAX_TYPE = 0xFFFF
        const val INSTANCE_SIZE = MessageId.SIZE
        const val SIZE = 2 + INSTANCE_SIZE
        private const val SEPARATOR = '.'
        private const val TYPE_DIGITS = 4
        private const val HASH_PRIME = 31

        /** A collection with one instance per pairing. */
        fun singleton(type: Int): CollectionId = CollectionId(type, ByteArray(INSTANCE_SIZE))

        /** Strict: exactly the form [text] produces, else null. O(1). */
        fun parse(text: String): CollectionId? {
            if (text.length != TYPE_DIGITS + 1 + MessageId.TEXT_LENGTH || text[TYPE_DIGITS] != SEPARATOR) return null
            val digits = text.substring(0, TYPE_DIGITS)
            if (digits.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
            val type = digits.toInt(HEX)
            val instance = MessageId.parse(text.substring(TYPE_DIGITS + 1)) ?: return null
            return if (type in 1..MAX_TYPE) CollectionId(type, instance.bytes) else null
        }

        private const val HEX = 16
    }
}

/** What an operation does to its item (PROTOCOL.md section 12.1, ADR-066). */
enum class OpKind(val id: Int) {
    /** The item is present (add-wins). Carries the item's type, which never changes. */
    Add(1),

    /** Removes the item and clears every change that happened before this one (tombstone). */
    Remove(2),

    /** The item's value register (last writer wins). */
    SetValue(3),

    /** The item's ordering register: a fractional position key (last writer wins). */
    SetPosition(4),
}

/**
 * One operation as it travels (PROTOCOL.md section 12.4). The author is always the sender: a phone only ever sends the
 * operations it wrote, so it cannot speak for the partner. [counter] is the author's per-collection counter (from 1,
 * contiguous); [seen] is how many of the receiver's operations in the collection the author had applied when it wrote
 * this one (the causal context: two people need only these two numbers); [clock] is the collection's Lamport clock.
 */
class WireOp(
    val counter: Long,
    val seen: Long,
    val clock: Long,
    val kind: OpKind,
    item: ByteArray,
    /** [OpKind.Add] only. */
    val itemType: Int = 0,
    /** [OpKind.SetValue] only: up to [SharedCodec.MAX_VALUE] bytes. */
    value: ByteArray? = null,
    /** [OpKind.SetPosition] only: a valid [PositionKeys] key. */
    val position: String? = null,
) {
    private val itemBytes: ByteArray = item.copyOf()
    private val valueBytes: ByteArray? = value?.copyOf()

    init {
        require(counter in 1..SharedCodec.MAX_COUNTER && seen in 0..SharedCodec.MAX_COUNTER) { "Invariant: counters" }
        require(clock in 1..SharedCodec.MAX_CLOCK) { "Invariant: clock" }
        require(itemBytes.size == MessageId.SIZE) { "Invariant: item size" }
        require((kind == OpKind.Add) == (itemType != 0) && itemType in 0..SharedCodec.MAX_ITEM_TYPE) {
            "Invariant: item type"
        }
        require((kind == OpKind.SetValue) == (valueBytes != null)) { "Invariant: value" }
        require(valueBytes == null || valueBytes.size <= SharedCodec.MAX_VALUE) { "Invariant: value size" }
        require((kind == OpKind.SetPosition) == (position != null)) { "Invariant: position" }
        require(position == null || PositionKeys.isValid(position)) { "Invariant: position key" }
    }

    val item: ByteArray get() = itemBytes.copyOf()
    val value: ByteArray? get() = valueBytes?.copyOf()

    /** Encoded size; constant-time arithmetic. */
    val size: Int get() = FIXED + (valueBytes?.let { 2 + it.size } ?: 0) + (position?.let { 1 + it.length } ?: 0) +
        (if (kind == OpKind.Add) 1 else 0)

    /** Same operation, byte for byte (an honest re-send); anything else under the same identity is equivocation. */
    fun sameAs(other: WireOp): Boolean = other.counter == counter && other.seen == seen && other.clock == clock &&
        other.kind == kind && other.itemBytes.contentEquals(itemBytes) && other.itemType == itemType &&
        other.position == position && sameValue(other.valueBytes)

    private fun sameValue(other: ByteArray?): Boolean =
        if (valueBytes == null) other == null else other != null && other.contentEquals(valueBytes)

    override fun equals(other: Any?): Boolean = other is WireOp && sameAs(other)

    override fun hashCode(): Int = (counter * HASH_PRIME + clock).toInt()

    /** Values may be personal: never printed. */
    override fun toString(): String = "WireOp($kind, counter=$counter)"

    companion object {
        /** Counter, seen (u32 each), clock (i64), kind, item. */
        const val FIXED = 4 + 4 + 8 + 1 + MessageId.SIZE
        private const val HASH_PRIME = 31
    }
}

/** One collection's progress, from the sender's point of view (PROTOCOL.md section 12.2). */
data class SummaryEntry(
    val collection: CollectionId,
    /** The receiver's operations the sender holds: counters 1 to [held], contiguous. */
    val held: Long,
    /** The sender's own highest counter in the collection. */
    val own: Long,
) {
    init {
        require(held in 0..SharedCodec.MAX_COUNTER && own in 0..SharedCodec.MAX_COUNTER) { "Invariant: counters" }
    }
}

/** Shared sync messages, carried as the chat ratchet's Shared message (ADR-066, PROTOCOL.md section 12.4). */
sealed interface SharedMessage {
    /**
     * Part of this phone's summary. [types]: the collection types this phone's version knows (the partner sends only
     * those). [last] ends the summary; the receiver starts sending only after it. [answer] marks a summary sent in
     * answer to the partner's restart: a phone that already holds a complete summary restarts its own run and answers
     * a plain one, but never answers an answer, so two restarts that cross end after one exchange. [first] opens a
     * summary: the receiver drops any part it holds of an earlier one, and ignores later parts without a first.
     */
    data class Summary(
        val types: List<Int>,
        val entries: List<SummaryEntry>,
        val last: Boolean,
        val answer: Boolean = false,
        val first: Boolean = true,
    ) : SharedMessage {
        init {
            require(types.size <= SharedCodec.MAX_TYPES && types.all { it in 1..CollectionId.MAX_TYPE }) {
                "Invariant: types"
            }
            require(entries.size <= SharedCodec.MAX_SUMMARY_ENTRIES) { "Invariant: summary size" }
        }
    }

    /** Operations of one collection, in counter order without gaps. [batch] numbers the sender's batches. */
    class Ops(val batch: Long, val collection: CollectionId, val ops: List<WireOp>) : SharedMessage {
        init {
            require(batch in 0..SharedCodec.MAX_COUNTER) { "Invariant: batch" }
            require(ops.size in 1..SharedCodec.MAX_BATCH_OPS) { "Invariant: batch size" }
        }

        override fun equals(other: Any?): Boolean =
            other is Ops && other.batch == batch && other.collection == collection && other.ops == ops

        override fun hashCode(): Int = (batch * HASH_PRIME).toInt() + collection.hashCode()

        override fun toString(): String = "Ops(batch=$batch, ${ops.size})"

        private companion object {
            const val HASH_PRIME = 31
        }
    }

    /** Batch [batch] was applied (or refused); [entry] is the acknowledger's progress in that collection now. */
    data class Ack(val batch: Long, val entry: SummaryEntry) : SharedMessage {
        init {
            require(batch in 0..SharedCodec.MAX_COUNTER) { "Invariant: batch" }
        }
    }
}

/**
 * The shared sync codec. Total: any input gives a message or a typed error, every length is checked against a
 * constant before anything is allocated, and nothing may follow a message. Unknown message types are refused: the
 * feature bit says the partner speaks exactly this version of the format (a later format takes a new bit).
 */
object SharedCodec {
    /** The largest encoded message: it must fit one Shared chat message (ChatCodec.MAX_SHARED_BYTES). */
    const val MAX_MESSAGE = 8000
    const val MAX_VALUE = 2048
    const val MAX_BATCH_OPS = 64
    const val MAX_SUMMARY_ENTRIES = 256
    const val MAX_TYPES = 64
    const val MAX_ITEM_TYPE = 0xFF

    /** Counters and batch numbers stay within 31 bits, so they are safe as signed values everywhere. */
    const val MAX_COUNTER = 0x7FFF_FFFFL

    /** Lamport clocks stay within 2^48: far beyond any honest use, and never near overflow. */
    const val MAX_CLOCK = (1L shl 48) - 1

    private const val SUMMARY = 1
    private const val OPS = 2
    private const val ACK = 3
    private const val LAST = 1
    private const val ANSWER = 2
    private const val FIRST = 4
    private const val ENTRY_SIZE = CollectionId.SIZE + 4 + 4

    /** Type, batch, collection, operation count. */
    private const val OPS_HEADER = 1 + 4 + CollectionId.SIZE + 1
    private const val ACK_SIZE = 1 + 4 + ENTRY_SIZE

    fun encode(message: SharedMessage): ByteArray {
        val bytes = when (message) {
            is SharedMessage.Summary -> {
                val writer = WireWriter(1 + 1 + 1 + message.types.size * 2 + 2 + message.entries.size * ENTRY_SIZE)
                    .u8(SUMMARY).u8(message.flags())
                    .u8(message.types.size)
                message.types.forEach { writer.u16(it) }
                writer.u16(message.entries.size)
                message.entries.forEach { writer.entry(it) }
                writer.toByteArray()
            }
            is SharedMessage.Ops -> {
                val writer = WireWriter(OPS_HEADER + message.ops.sumOf { it.size })
                    .u8(OPS).u32(message.batch).collection(message.collection).u8(message.ops.size)
                message.ops.forEach { writer.op(it) }
                writer.toByteArray()
            }
            is SharedMessage.Ack -> WireWriter(ACK_SIZE).u8(ACK).u32(message.batch).entry(message.entry).toByteArray()
        }
        require(bytes.size <= MAX_MESSAGE) { "Invariant: shared message size" }
        return bytes
    }

    /** Bytes [ops] take inside an Ops message, to pack batches under [MAX_MESSAGE]. */
    fun opsOverhead(): Int = OPS_HEADER

    private fun WireWriter.collection(id: CollectionId): WireWriter = u16(id.type).bytes(id.instance)

    private fun WireWriter.entry(entry: SummaryEntry): WireWriter =
        collection(entry.collection).u32(entry.held).u32(entry.own)

    private fun WireWriter.op(op: WireOp) {
        u32(op.counter).u32(op.seen).i64(op.clock).u8(op.kind.id).bytes(op.item)
        when (op.kind) {
            OpKind.Add -> u8(op.itemType)
            OpKind.Remove -> Unit
            OpKind.SetValue -> op.value!!.let { u16(it.size).bytes(it) }
            OpKind.SetPosition -> op.position!!.let { u8(it.length).bytes(it.toByteArray(Charsets.US_ASCII)) }
        }
    }

    fun decode(bytes: ByteArray): Outcome<SharedMessage> {
        if (bytes.size > MAX_MESSAGE) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        return parseWire(bytes) { reader ->
            when (reader.u8()) {
                SUMMARY -> readSummary(reader)
                OPS -> {
                    val batch = reader.counter(allowZero = true)
                    val collection = reader.collection()
                    val count = reader.u8()
                    if (count !in 1..MAX_BATCH_OPS) throw fieldError()
                    SharedMessage.Ops(batch, collection, List(count) { reader.op() })
                }
                ACK -> SharedMessage.Ack(reader.counter(allowZero = true), reader.entry())
                else -> throw WireException(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
            }
        }
    }

    @Suppress("ThrowsCount") // A total parser: each bound is its own typed refusal.
    private fun readSummary(reader: WireReader): SharedMessage.Summary {
        val flags = reader.u8()
        if (flags and (LAST or ANSWER or FIRST).inv() != 0) throw fieldError()
        val typeCount = reader.u8()
        if (typeCount > MAX_TYPES) throw fieldError()
        val types = List(typeCount) { reader.u16().also { if (it == 0) throw fieldError() } }
        if (types.toSet().size != types.size) throw fieldError()
        val count = reader.u16()
        if (count > MAX_SUMMARY_ENTRIES) throw fieldError()
        val entries = List(count) { reader.entry() }
        if (entries.map { it.collection }.toSet().size != entries.size) throw fieldError()
        return SharedMessage.Summary(types, entries, flags and LAST != 0, flags and ANSWER != 0, flags and FIRST != 0)
    }

    private fun SharedMessage.Summary.flags(): Int {
        var flags = 0
        if (last) flags = flags or LAST
        if (answer) flags = flags or ANSWER
        if (first) flags = flags or FIRST
        return flags
    }

    private fun WireReader.collection(): CollectionId {
        val type = u16()
        if (type == 0) throw fieldError()
        return CollectionId(type, fixed(CollectionId.INSTANCE_SIZE))
    }

    private fun WireReader.entry(): SummaryEntry =
        SummaryEntry(collection(), counter(allowZero = true), counter(allowZero = true))

    private fun WireReader.counter(allowZero: Boolean): Long {
        val value = u32()
        if (value > MAX_COUNTER || (!allowZero && value == 0L)) throw fieldError()
        return value
    }

    @Suppress("ThrowsCount") // A total parser: each bound is its own typed refusal.
    private fun WireReader.op(): WireOp {
        val counter = counter(allowZero = false)
        val seen = counter(allowZero = true)
        val clock = i64()
        if (clock !in 1..MAX_CLOCK) throw fieldError()
        val kindId = u8()
        val kind = OpKind.entries.firstOrNull { it.id == kindId } ?: throw fieldError()
        val item = fixed(MessageId.SIZE)
        return when (kind) {
            OpKind.Add -> {
                val type = u8()
                if (type == 0) throw fieldError()
                WireOp(counter, seen, clock, kind, item, itemType = type)
            }
            OpKind.Remove -> WireOp(counter, seen, clock, kind, item)
            OpKind.SetValue -> WireOp(counter, seen, clock, kind, item, value = bytes(u16(), 0, MAX_VALUE))
            OpKind.SetPosition -> {
                val key = String(bytes(u8(), 1, PositionKeys.MAX_LENGTH), Charsets.US_ASCII)
                if (!PositionKeys.isValid(key)) throw fieldError()
                WireOp(counter, seen, clock, kind, item, position = key)
            }
        }
    }

    private fun fieldError() = WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
}
