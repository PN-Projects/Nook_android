package nook.core.protocol.history

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.AttachmentKind
import nook.core.protocol.chat.ChatCodec
import nook.core.protocol.chat.MessageId
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireReader
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/**
 * Partner-assisted restore (PROTOCOL.md section 16.2, ADR-072, ADR-073), carried as the payload of a Restore chat
 * message (type 13) inside the chat ratchet. The source phone sends; the restoring phone (the requester) acknowledges.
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

    /**
     * Source, before the first Plan of a round, to a partner that announced restored media (Caps bit 21, ADR-073),
     * when its grant opened: [items] attachments and stickers whose files this phone holds and serves, [bytes] their
     * total size, so the new phone can warn about space. Zero items carry zero bytes. Sent again each session while
     * pages remain; the new phone keeps the first horizon.
     */
    class MediaPlan(val items: Long, val bytes: Long) : RestoreMessage {
        override fun equals(other: Any?): Boolean = other is MediaPlan && other.items == items && other.bytes == bytes
        override fun hashCode(): Int = 31 * items.hashCode() + bytes.hashCode()
        override fun toString(): String = "MediaPlan"
    }

    /**
     * Requester, to a partner that announced restored media: every restored file is held or given up; [items] is the
     * count the MediaPlan stated. The source's media grant ends for good. Idempotent: sent in up to three sessions,
     * since one handed to a link that drops is lost.
     */
    class MediaDone(val items: Long) : RestoreMessage {
        override fun equals(other: Any?): Boolean = other is MediaDone && other.items == items
        override fun hashCode(): Int = items.hashCode()
        override fun toString(): String = "MediaDone"
    }

    /**
     * Source, to a partner that announced restored collections (Caps bit 29, ADR-103), before each round of the
     * collection phase, after every message page was acknowledged: [collections] the restore gives in all (for
     * progress), [rank] the requester's tie-break rank in this pairing (the opposite of the source's, so both phones
     * order equal clocks alike), and [seq] the next page's sequence number (as [Plan]).
     */
    class SharedPlan(val collections: Long, val rank: Int, val seq: Long) : RestoreMessage {
        override fun equals(other: Any?): Boolean =
            other is SharedPlan && other.collections == collections && other.rank == rank && other.seq == seq

        override fun hashCode(): Int = (31 * collections.hashCode() + rank) * 31 + seq.hashCode()

        override fun toString(): String = "SharedPlan"
    }

    /** Source: page [seq] of shared collection records, in the source's export order (ADR-103). */
    class SharedPage(val seq: Long, val records: List<SharedRecord>) : RestoreMessage {
        override fun equals(other: Any?): Boolean = other is SharedPage && other.seq == seq && other.records == records

        override fun hashCode(): Int = 31 * seq.hashCode() + records.hashCode()

        override fun toString(): String = "SharedPage(records=${records.size})"
    }

    /** Requester: shared page [seq] is stored. */
    class SharedAck(val seq: Long) : RestoreMessage {
        override fun equals(other: Any?): Boolean = other is SharedAck && other.seq == seq

        override fun hashCode(): Int = seq.hashCode()

        override fun toString(): String = "SharedAck"
    }

    /**
     * Source: every shared page was acknowledged; [collections] were given. Sent before Done in every round that ends
     * the restore, so a lost one comes again. Only after it may the requester release its shared hold.
     */
    class SharedDone(val collections: Long) : RestoreMessage {
        override fun equals(other: Any?): Boolean = other is SharedDone && other.collections == collections

        override fun hashCode(): Int = collections.hashCode()

        override fun toString(): String = "SharedDone"
    }

    /** Source, before each round's first Plan: what the person chose to give (ADR-103, section 3 step 5). */
    class Scope(val scope: RestoreScope) : RestoreMessage {
        override fun equals(other: Any?): Boolean = other is Scope && other.scope == scope

        override fun hashCode(): Int = scope.hashCode()

        override fun toString(): String = "Scope"
    }

    /**
     * Requester, just before its Done in a restore whose scope gives collections (ADR-103 amendment, security
     * re-review L-2): whether it [released] its shared hold, or kept it because its import was incomplete. The source
     * releases its own hold only after `released`, and keeps it otherwise, so the two phones never diverge. A requester
     * that finished already sends it again with its answer to a repeated Done.
     */
    class SharedReleased(val released: Boolean) : RestoreMessage {
        override fun equals(other: Any?): Boolean = other is SharedReleased && other.released == released

        override fun hashCode(): Int = released.hashCode()

        override fun toString(): String = "SharedReleased"
    }
}

/** The kinds a restore carries. Kinds after Text need Caps bit 21 (ADR-073); a new kind needs a new bit. */
enum class RestoreKind(val id: Int, val attachment: AttachmentKind?) {
    Text(1, null),
    Photo(2, AttachmentKind.Photo),
    Video(3, AttachmentKind.Video),
    VoiceNote(4, AttachmentKind.VoiceNote),
    File(5, AttachmentKind.File),
    Sticker(6, null),
    ;

    val media: Boolean get() = this != Text
}

/**
 * A restored attachment's file (ADR-073 item 1), as the chat's Attachment message describes it. [key] is the item's
 * transfer key, present only when the source holds the file; without it the new phone shows the item as not on the
 * partner's phone. Thumbnails are small and stay in the encrypted database; nothing here is ever printed.
 */
@Suppress("LongParameterList") // One parameter per wire field (PROTOCOL.md section 16.2).
class RestoreMedia(
    val size: Long,
    val mediaType: String,
    contentHash: ByteArray,
    val width: Int,
    val height: Int,
    val durationMillis: Long,
    thumbnail: ByteArray,
    val name: String,
    key: ByteArray?,
) {
    val contentHash: ByteArray = contentHash.copyOf()
    val thumbnail: ByteArray = thumbnail.copyOf()
    val key: ByteArray? = key?.copyOf()

    @Suppress("ComplexCondition") // Field-by-field equality, nothing more.
    override fun equals(other: Any?): Boolean = other is RestoreMedia && other.size == size &&
        other.mediaType == mediaType && other.contentHash.contentEquals(contentHash) && other.width == width &&
        other.height == height && other.durationMillis == durationMillis &&
        other.thumbnail.contentEquals(thumbnail) && other.name == name && other.key.contentEquals(key)

    override fun hashCode(): Int = contentHash.contentHashCode()

    override fun toString(): String = "RestoreMedia(redacted)"
}

/** A restored sticker's file (ADR-073 item 9), as the chat's Sticker message describes it; no tags, no pack. */
@Suppress("LongParameterList") // One parameter per wire field (PROTOCOL.md section 16.2).
class RestoreSticker(
    val animated: Boolean,
    val sensitive: Boolean,
    val size: Int,
    contentHash: ByteArray,
    val width: Int,
    val height: Int,
    val frames: Int,
    val durationMillis: Int,
    key: ByteArray?,
) {
    val contentHash: ByteArray = contentHash.copyOf()
    val key: ByteArray? = key?.copyOf()

    @Suppress("ComplexCondition") // Field-by-field equality, nothing more.
    override fun equals(other: Any?): Boolean = other is RestoreSticker && other.animated == animated &&
        other.sensitive == sensitive && other.size == size && other.contentHash.contentEquals(contentHash) &&
        other.width == width && other.height == height && other.frames == frames &&
        other.durationMillis == durationMillis && other.key.contentEquals(key)

    override fun hashCode(): Int = contentHash.contentHashCode()

    override fun toString(): String = "RestoreSticker(redacted)"
}

/**
 * One message as the requester will hold it. [mine]: the requester wrote it. [read]: for the requester's own message,
 * the partner read it; for the partner's, the requester had read it. [body] is the text, or an attachment's caption
 * (possibly empty); a sticker has none. Exactly one of [media] and [sticker] is set for the media kinds, neither for
 * text. Bodies are content and never printed.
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
    val media: RestoreMedia? = null,
    val sticker: RestoreSticker? = null,
) {
    /** The item's transfer key, if the source holds its file. */
    val key: ByteArray? get() = media?.key ?: sticker?.key

    @Suppress("ComplexCondition") // Field-by-field equality, nothing more.
    override fun equals(other: Any?): Boolean = other is RestoreItem && other.id == id && other.mine == mine &&
        other.read == read && other.kind == kind && other.createdAt == createdAt && other.editedAt == editedAt &&
        other.captureProtected == captureProtected && other.replyTo == replyTo && other.body == body &&
        other.media == media && other.sticker == sticker

    override fun hashCode(): Int = listOf(id, mine, read, kind, createdAt, editedAt, captureProtected, replyTo, body)
        .hashCode()

    override fun toString(): String = "RestoreItem($kind)"
}

/** Total codec for [RestoreMessage]: any input yields a message or a typed error (rule 6). */
object RestoreCodec {
    /** The largest encoded message: one maximum text, or one maximum media item, and its fields fit. */
    const val MAX_MESSAGE = 9000
    const val MAX_PAGE_ITEMS = 400
    const val MAX_BODY_BYTES = 8192
    const val MAX_COUNT = 0x7FFF_FFFFL
    const val MAX_SEQ = 0xFFFF_FFFFL

    /** The total size a MediaPlan may state: every item at the largest attachment size. */
    const val MAX_BYTES = MAX_COUNT * ChatCodec.MAX_ATTACHMENT_BYTES

    /** Times are milliseconds within the 48 bits a message identifier holds. */
    const val MAX_TIME = (1L shl 48) - 1

    /** The first byte of an encoded Page, so a receiver can bound pages apart from the rest before decoding. */
    const val PAGE_TYPE: Byte = 2

    /** The first byte of an encoded SharedPage (ADR-103), bounded with the pages. */
    const val SHARED_PAGE_TYPE: Byte = 9

    /** Records in one SharedPage at most. */
    const val MAX_SHARED_RECORDS = RestoreSharedCodec.MAX_RECORDS

    /** What a shared page holds before its records. */
    const val SHARED_PAGE_OVERHEAD = 1 + 4 + 2

    /** Whether [first] (an encoded message's first byte) starts a page of either kind. O(1). */
    fun isPage(first: Byte?): Boolean = first == PAGE_TYPE || first == SHARED_PAGE_TYPE

    /** The encoded size of [record] inside a shared page, so a sender can fill pages up to [MAX_MESSAGE]. O(value). */
    fun recordSize(record: SharedRecord): Int = RestoreSharedCodec.size(record)

    private const val PLAN = 1
    private const val PAGE = PAGE_TYPE.toInt()
    private const val ACK = 3
    private const val DONE = 4
    private const val CANCEL = 5
    private const val MEDIA_PLAN = 6
    private const val MEDIA_DONE = 7
    private const val SHARED_PLAN = 8
    private const val SHARED_PAGE = SHARED_PAGE_TYPE.toInt()
    private const val SHARED_ACK = 10
    private const val SHARED_DONE = 11
    private const val SCOPE = 12
    private const val SHARED_RELEASED = 13
    private const val SHARED_RELEASED_SIZE = 1 + 1
    private const val SHARED_PLAN_SIZE = 1 + 4 + 1 + 4
    private const val SEQ_SIZE = 1 + 4
    private const val MINE = 1
    private const val READ = 2
    private const val EDITED = 4
    private const val PROTECTED = 8
    private const val REPLY = 16
    private const val HELD = 32
    private const val SENSITIVE = 64
    private const val KNOWN_FLAGS = MINE or READ or EDITED or PROTECTED or REPLY or HELD or SENSITIVE
    private const val STATIC_FORMAT = 1
    private const val ANIMATED_FORMAT = 2
    private const val COUNT_SIZE = 1 + 4
    private const val PLAN_SIZE = 1 + 4 + 4
    private const val MEDIA_PLAN_SIZE = 1 + 4 + 8
    private const val ACK_SIZE = 1 + 4 + MessageId.SIZE
    private const val PAGE_HEADER = 1 + 4 + 2
    private const val TIME_SIZE = 8
    private const val LENGTH_SIZE = 2
    private const val KEY_SIZE = ChatCodec.TRANSFER_KEY_SIZE
    private const val HASH_SIZE = ChatCodec.HASH_SIZE

    /** Size, type length, hash, width, height, duration, thumbnail length and name length of a media item. */
    private const val MEDIA_FIXED = 8 + 1 + HASH_SIZE + 2 + 2 + 4 + 2 + 1

    /** Format, size, hash, width, height, frames and duration of a sticker item. */
    private const val STICKER_FIXED = 1 + 4 + HASH_SIZE + 2 + 2 + 2 + 4

    /** The encoded size of [item] inside a page, so a sender can fill pages up to [MAX_MESSAGE]. O(body). */
    fun itemSize(item: RestoreItem): Int = MessageId.SIZE + 1 + 1 + TIME_SIZE +
        (if (item.editedAt != null) TIME_SIZE else 0) + (if (item.replyTo != null) MessageId.SIZE else 0) +
        LENGTH_SIZE + item.body.toByteArray(Charsets.UTF_8).size + mediaSize(item)

    private fun mediaSize(item: RestoreItem): Int {
        val key = if (item.key != null) KEY_SIZE else 0
        item.media?.let { media ->
            return MEDIA_FIXED + media.mediaType.length + media.thumbnail.size +
                media.name.toByteArray(Charsets.UTF_8).size + key
        }
        return if (item.sticker != null) STICKER_FIXED + key else 0
    }

    /** What a page holds before its items. */
    const val PAGE_OVERHEAD = PAGE_HEADER

    /**
     * Whether [item] encodes: a sender checks each item it builds from stored rows, so a row outside the wire's bounds
     * is passed over, never a crash. O(item).
     */
    fun canEncode(item: RestoreItem): Boolean = try {
        writeItem(WireWriter(itemSize(item)), item)
        true
    } catch (_: IllegalArgumentException) {
        false
    }

    fun encode(message: RestoreMessage): ByteArray {
        val bytes = when (message) {
            is RestoreMessage.Plan -> WireWriter(PLAN_SIZE).u8(PLAN).u32(count(message.messages)).u32(seq(message.seq))
                .toByteArray()
            is RestoreMessage.Done -> WireWriter(COUNT_SIZE).u8(DONE).u32(count(message.messages)).toByteArray()
            is RestoreMessage.Ack -> WireWriter(ACK_SIZE).u8(ACK).u32(seq(message.seq)).bytes(message.oldest.bytes)
                .toByteArray()
            RestoreMessage.Cancel -> byteArrayOf(CANCEL.toByte())
            is RestoreMessage.Page -> encodePage(message)
            is RestoreMessage.MediaPlan -> WireWriter(MEDIA_PLAN_SIZE).u8(MEDIA_PLAN).u32(count(message.items))
                .i64(
                    message.bytes.also {
                        require(it in 0..MAX_BYTES && (message.items > 0 || it == 0L)) { "Invariant: bytes" }
                    },
                ).toByteArray()
            is RestoreMessage.MediaDone -> WireWriter(COUNT_SIZE).u8(MEDIA_DONE).u32(count(message.items))
                .toByteArray()
            is RestoreMessage.SharedPlan -> {
                require(message.rank in 0..1) { "Invariant: rank" }
                WireWriter(SHARED_PLAN_SIZE).u8(SHARED_PLAN).u32(count(message.collections)).u8(message.rank)
                    .u32(seq(message.seq)).toByteArray()
            }
            is RestoreMessage.SharedPage -> encodeSharedPage(message)
            is RestoreMessage.SharedAck -> WireWriter(SEQ_SIZE).u8(SHARED_ACK).u32(seq(message.seq)).toByteArray()
            is RestoreMessage.SharedDone -> WireWriter(COUNT_SIZE).u8(SHARED_DONE).u32(count(message.collections))
                .toByteArray()
            is RestoreMessage.Scope -> WireWriter(1 + RestoreSharedCodec.scopeSize(message.scope)).u8(SCOPE)
                .also { RestoreSharedCodec.writeScope(it, message.scope) }.toByteArray()
            is RestoreMessage.SharedReleased -> WireWriter(SHARED_RELEASED_SIZE).u8(SHARED_RELEASED)
                .u8(if (message.released) 1 else 0).toByteArray()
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
        page.items.forEach { item -> writeItem(writer, item) }
        return writer.toByteArray()
    }

    private fun encodeSharedPage(page: RestoreMessage.SharedPage): ByteArray {
        require(page.records.size in 1..MAX_SHARED_RECORDS) { "Invariant: shared page size" }
        val size = SHARED_PAGE_OVERHEAD + page.records.sumOf(RestoreSharedCodec::size)
        require(size <= MAX_MESSAGE) { "Invariant: restore message size" }
        val writer = WireWriter(size).u8(SHARED_PAGE).u32(seq(page.seq)).u16(page.records.size)
        page.records.forEach { RestoreSharedCodec.write(writer, it) }
        return writer.toByteArray()
    }

    private fun writeItem(writer: WireWriter, item: RestoreItem) {
        val body = item.body.toByteArray(Charsets.UTF_8)
        require(body.size in bodyRange(item.kind)) { "Invariant: body size" }
        require(item.createdAt in 0..MAX_TIME && (item.editedAt ?: 0) in 0..MAX_TIME) { "Invariant: times" }
        require((item.media != null) == (item.kind.attachment != null)) { "Invariant: media" }
        require((item.sticker != null) == (item.kind == RestoreKind.Sticker)) { "Invariant: sticker" }
        val sensitive = item.sticker?.sensitive == true
        require(!sensitive || item.captureProtected) { "Invariant: sensitive is protected" }
        val flags = (if (item.mine) MINE else 0) or (if (item.read) READ else 0) or
            (if (item.editedAt != null) EDITED else 0) or (if (item.captureProtected) PROTECTED else 0) or
            (if (item.replyTo != null) REPLY else 0) or (if (item.key != null) HELD else 0) or
            (if (sensitive) SENSITIVE else 0)
        writer.bytes(item.id.bytes).u8(flags).u8(item.kind.id).i64(item.createdAt)
        item.editedAt?.let { writer.i64(it) }
        item.replyTo?.let { writer.bytes(it.bytes) }
        writer.u16(body.size).bytes(body)
        item.media?.let { writeMedia(writer, it, item.kind.attachment!!) }
        item.sticker?.let { writeSticker(writer, it) }
    }

    private fun writeMedia(writer: WireWriter, media: RestoreMedia, kind: AttachmentKind) {
        valid { checkMedia(media, kind) }
        val type = ChatCodec.mediaType(media.mediaType)
        val name = ChatCodec.fileName(media.name, kind)
        writer.i64(media.size).u8(type.size).bytes(type).bytes(media.contentHash).u16(media.width).u16(media.height)
            .u32(media.durationMillis).u16(media.thumbnail.size).bytes(media.thumbnail).u8(name.size).bytes(name)
        media.key?.let { writer.bytes(it) }
    }

    private fun writeSticker(writer: WireWriter, sticker: RestoreSticker) {
        valid { checkSticker(sticker) }
        writer.u8(if (sticker.animated) ANIMATED_FORMAT else STATIC_FORMAT).u32(sticker.size.toLong())
            .bytes(sticker.contentHash).u16(sticker.width).u16(sticker.height).u16(sticker.frames)
            .u32(sticker.durationMillis.toLong())
        sticker.key?.let { writer.bytes(it) }
    }

    /** Encoding a value the decoder would refuse is a programming error, never a wire message. */
    private inline fun valid(block: () -> Unit) {
        try {
            block()
        } catch (invalid: WireException) {
            throw IllegalArgumentException("Invariant: restore media fields (${invalid.code})", invalid)
        }
    }

    private fun checkMedia(media: RestoreMedia, kind: AttachmentKind) {
        field(media.size in 1..ChatCodec.MAX_ATTACHMENT_BYTES)
        field(media.contentHash.size == HASH_SIZE && media.key?.size?.let { it != KEY_SIZE } != true)
        field(media.width in 0..U16 && media.height in 0..U16)
        field(media.durationMillis in 0..ChatCodec.MAX_DURATION_MILLIS)
        field(media.thumbnail.size <= ChatCodec.MAX_THUMBNAIL_BYTES)
        ChatCodec.mediaType(media.mediaType)
        ChatCodec.fileName(media.name, kind)
    }

    private fun checkSticker(sticker: RestoreSticker) {
        if (sticker.contentHash.size != HASH_SIZE || sticker.key?.size?.let { it != KEY_SIZE } == true) {
            throw fieldError()
        }
        ChatCodec.stickerShape(
            sticker.animated,
            sticker.size,
            sticker.width,
            sticker.height,
            sticker.frames,
            sticker.durationMillis,
        )
    }

    /** Text has 1 to 8,192 bytes; an attachment's caption 0 to 1,024; a sticker none. */
    private fun bodyRange(kind: RestoreKind): IntRange = when {
        kind == RestoreKind.Text -> 1..MAX_BODY_BYTES
        kind == RestoreKind.Sticker -> 0..0
        else -> 0..ChatCodec.MAX_CAPTION_BYTES
    }

    fun decode(bytes: ByteArray): Outcome<RestoreMessage> {
        if (bytes.size > MAX_MESSAGE) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        return parseWire(bytes) { reader ->
            when (val type = reader.u8()) {
                PLAN -> RestoreMessage.Plan(reader.count(), reader.u32())
                PAGE -> readPage(reader)
                ACK -> RestoreMessage.Ack(reader.u32(), reader.id())
                DONE -> RestoreMessage.Done(reader.count())
                CANCEL -> RestoreMessage.Cancel
                MEDIA_PLAN -> {
                    val items = reader.count()
                    val bytes = reader.i64()
                    // No files have no size (protocol review L7).
                    if (bytes !in 0..MAX_BYTES || items == 0L && bytes != 0L) throw fieldError()
                    RestoreMessage.MediaPlan(items, bytes)
                }
                MEDIA_DONE -> RestoreMessage.MediaDone(reader.count())
                else -> readShared(reader, type)
            }
        }
    }

    /** The collection phase and scope (Caps bit 29, ADR-103), and nothing else. */
    private fun readShared(reader: WireReader, type: Int): RestoreMessage = when (type) {
        SHARED_PLAN -> {
            val collections = reader.count()
            val rank = reader.u8()
            field(rank <= 1)
            RestoreMessage.SharedPlan(collections, rank, reader.u32())
        }
        SHARED_PAGE -> {
            val seq = reader.u32()
            val count = reader.u16()
            field(count in 1..MAX_SHARED_RECORDS)
            RestoreMessage.SharedPage(seq, List(count) { RestoreSharedCodec.read(reader) })
        }
        SHARED_ACK -> RestoreMessage.SharedAck(reader.u32())
        SHARED_DONE -> RestoreMessage.SharedDone(reader.count())
        SCOPE -> RestoreMessage.Scope(RestoreSharedCodec.readScope(reader))
        SHARED_RELEASED -> {
            val released = reader.u8()
            field(released <= 1)
            RestoreMessage.SharedReleased(released == 1)
        }
        else -> throw WireException(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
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
        field(flags and KNOWN_FLAGS.inv() == 0)
        val kindId = reader.u8()
        val kind = RestoreKind.entries.firstOrNull { it.id == kindId } ?: throw fieldError()
        val held = flags and HELD != 0
        val sensitive = flags and SENSITIVE != 0
        val protected = flags and PROTECTED != 0
        field(flagsFit(kind, held, sensitive, protected))
        val createdAt = reader.time()
        val editedAt = if (flags and EDITED != 0) reader.time() else null
        val replyTo = if (flags and REPLY != 0) reader.id() else null
        val range = bodyRange(kind)
        val body = if (range.last == 0) {
            field(reader.u16() == 0)
            ""
        } else {
            reader.utf8(reader.u16(), range.first, range.last)
        }
        val attachment = kind.attachment
        return RestoreItem(
            id = id,
            mine = flags and MINE != 0,
            read = flags and READ != 0,
            kind = kind,
            createdAt = createdAt,
            editedAt = editedAt,
            captureProtected = protected,
            replyTo = replyTo,
            body = body,
            media = attachment?.let { readMedia(reader, it, held) },
            sticker = if (kind == RestoreKind.Sticker) readSticker(reader, held, sensitive) else null,
        )
    }

    private fun readMedia(reader: WireReader, kind: AttachmentKind, held: Boolean): RestoreMedia {
        val size = reader.i64()
        if (size !in 1..ChatCodec.MAX_ATTACHMENT_BYTES) throw fieldError()
        val type = String(reader.bytes(reader.u8(), MIN_MEDIA_TYPE, ChatCodec.MAX_MEDIA_TYPE_BYTES), Charsets.US_ASCII)
        ChatCodec.mediaType(type)
        val hash = reader.fixed(HASH_SIZE)
        val width = reader.u16()
        val height = reader.u16()
        val duration = reader.u32()
        if (duration > ChatCodec.MAX_DURATION_MILLIS) throw fieldError()
        val thumbnail = reader.bytes(reader.u16(), 0, ChatCodec.MAX_THUMBNAIL_BYTES)
        val name = reader.utf8(reader.u8(), 0, ChatCodec.MAX_NAME_BYTES)
        ChatCodec.fileName(name, kind)
        val key = if (held) reader.fixed(KEY_SIZE) else null
        return RestoreMedia(size, type, hash, width, height, duration, thumbnail, name, key)
    }

    private fun readSticker(reader: WireReader, held: Boolean, sensitive: Boolean): RestoreSticker {
        val format = reader.u8()
        if (format != STATIC_FORMAT && format != ANIMATED_FORMAT) throw fieldError()
        val size = reader.u32()
        if (size > ChatCodec.MAX_STICKER_BYTES) throw WireException(ErrorCode.PROTOCOL_OVERSIZE)
        val hash = reader.fixed(HASH_SIZE)
        val width = reader.u16()
        val height = reader.u16()
        val frames = reader.u16()
        val duration = reader.u32()
        if (duration > ChatCodec.MAX_STICKER_MILLIS) throw fieldError()
        val animated = format == ANIMATED_FORMAT
        ChatCodec.stickerShape(animated, size.toInt(), width, height, frames, duration.toInt())
        val key = if (held) reader.fixed(KEY_SIZE) else null
        return RestoreSticker(animated, sensitive, size.toInt(), hash, width, height, frames, duration.toInt(), key)
    }

    private fun WireReader.id(): MessageId = MessageId.fromBytes(fixed(MessageId.SIZE)) ?: throw fieldError()

    private fun WireReader.time(): Long = i64().also { if (it !in 0..MAX_TIME) throw fieldError() }

    private fun WireReader.count(): Long = u32().also { if (it > MAX_COUNT) throw fieldError() }

    private fun count(value: Long): Long = value.also { require(it in 0..MAX_COUNT) { "Invariant: count" } }

    private fun seq(value: Long): Long = value.also { require(it in 0..MAX_SEQ) { "Invariant: sequence" } }

    private fun fieldError() = WireException(ErrorCode.PROTOCOL_INVALID_FIELD)

    private fun field(valid: Boolean) {
        if (!valid) throw fieldError()
    }

    /** A key only with a file; sensitivity only on a sticker, and only with capture protection. */
    private fun flagsFit(kind: RestoreKind, held: Boolean, sensitive: Boolean, protected: Boolean): Boolean =
        (!held || kind.media) && (!sensitive || kind == RestoreKind.Sticker && protected)

    private const val MIN_MEDIA_TYPE = 3
    private const val U16 = 0xFFFF
}
