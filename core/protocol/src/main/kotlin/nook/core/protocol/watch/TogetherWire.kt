package nook.core.protocol.watch

import nook.core.common.error.ErrorCode
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireReader
import nook.core.protocol.wire.WireWriter

/**
 * Listen together (ADR-118): the track of a shared playlist a Propose carries. [set] is 8 random bytes chosen by the
 * leader for the whole playlist, so the partner's phone, having joined once, takes the next track of the same set
 * without asking again. [index] is 0-based and below [count]; [count] is 1 to [TogetherWire.MAX_TRACKS].
 */
data class ListenTrack(val set: WatchId, val index: Int, val count: Int)

/** Which way a follower asks the leader to move in the playlist (ADR-118). */
enum class ListenStep(val id: Int) {
    Next(1),
    Previous(2),
    ;

    companion object {
        fun fromId(id: Int): ListenStep? = entries.firstOrNull { it.id == id }
    }
}

/** The partner's answer to a photo set offered for looking together (ADR-118). */
enum class ViewAnswer(val id: Int) {
    Join(1),
    NotNow(2),
    ;

    companion object {
        fun fromId(id: Int): ViewAnswer? = entries.firstOrNull { it.id == id }
    }
}

/**
 * The bit-34 messages of control type 7 (PROTOCOL.md section 5.1, ADR-118): watch types 13 to 17. (Type 12 is a
 * [WatchMessage.Propose] with a [ListenTrack].) They are never handed to the watch session's state machine; the
 * coordinator routes them. Decoded only when the partner announced Caps bit 34.
 */
sealed interface TogetherMessage : WatchMessage

/** A follower asks the leader for the next or previous track of the playlist of session [id]. */
data class ListenSkip(val id: WatchId, val step: ListenStep) : TogetherMessage

/**
 * One piece of the photo set [view] offers: [total] photos in all (1 to [TogetherWire.MAX_PHOTOS]); this piece holds
 * [ids] (each a 16-byte attachment identifier both phones share for media sent in the chat) from [offset]. Pieces are
 * sent in order; a set of 30 takes two.
 */
class ViewPhotos(val view: WatchId, val total: Int, val offset: Int, ids: List<ByteArray>) : TogetherMessage {
    val ids: List<ByteArray> = ids.map { it.copyOf() }

    override fun equals(other: Any?): Boolean = other is ViewPhotos && other.view == view && other.total == total &&
        other.offset == offset && other.ids.size == ids.size &&
        other.ids.indices.all { other.ids[it].contentEquals(ids[it]) }

    override fun hashCode(): Int = view.hashCode() * HASH + offset

    override fun toString(): String = "ViewPhotos(total=$total, offset=$offset, ids=${ids.size})"

    private companion object {
        const val HASH = 31
    }
}

/** The partner joined the photo set [view], or not now. */
data class ViewReply(val view: WatchId, val answer: ViewAnswer) : TogetherMessage

/**
 * What the leader of [view] shows, latest wins by [seq]: photo [index], zoom in per mille (1,000 to 5,000), and the
 * pan as a fraction of the furthest the picture may move at that zoom, per ten thousand (-10,000 to 10,000 each way).
 */
data class ViewFrame(
    val view: WatchId,
    val seq: Long,
    val index: Int,
    val zoomPermille: Int,
    val panX: Int,
    val panY: Int,
) : TogetherMessage

/** Looking together at [view] ends (either phone). */
data class ViewEnd(val view: WatchId) : TogetherMessage

/** Bit-34 encoders and decoders, used by [WatchCodec]. Total and bounded like it; O(n) in the input. */
object TogetherWire {
    const val MAX_TRACKS = 50
    const val MAX_PHOTOS = 30

    /** Photos per [ViewPhotos] piece: 16 × 16 bytes keeps a piece inside the padded watch payload. */
    const val PHOTOS_PER_PIECE = 16
    const val PHOTO_ID_SIZE = 16
    const val MIN_ZOOM = 1_000
    const val MAX_ZOOM = 5_000
    const val MAX_PAN = 10_000

    internal const val LISTEN_PROPOSE = 12
    internal const val LISTEN_SKIP = 13
    internal const val VIEW_PHOTOS = 14
    internal const val VIEW_REPLY = 15
    internal const val VIEW_FRAME = 16
    internal const val VIEW_END = 17

    private const val ID = WatchId.SIZE
    private const val STREAM = 1

    /**
     * Whether a watch body's first byte [type] is one of the photo-viewing types 14 to 17, so the coordinator can end
     * only the photo set when such a message is malformed (security review L). O(1).
     */
    fun isViewing(type: Int): Boolean = type in VIEW_PHOTOS..VIEW_END

    /** The bytes a listen track appends to a Propose body: mode, set, index, count. */
    internal const val LISTEN_TAIL = 1 + ID + 1 + 1

    internal fun writeListenTail(writer: WireWriter, stream: Boolean, track: ListenTrack): WireWriter {
        valid(track.count in 1..MAX_TRACKS && track.index in 0 until track.count)
        return writer.u8(if (stream) STREAM else 0).bytes(track.set.bytes).u8(track.index).u8(track.count)
    }

    /** Reads the tail of a type-12 Propose: (stream, track). */
    internal fun readListenTail(reader: WireReader): Pair<Boolean, ListenTrack> {
        val stream = when (reader.u8()) {
            0 -> false
            STREAM -> true
            else -> invalid()
        }
        val set = WatchId(reader.fixed(ID))
        val index = reader.u8()
        val count = reader.u8()
        valid(count in 1..MAX_TRACKS && index < count)
        return stream to ListenTrack(set, index, count)
    }

    internal fun encode(message: TogetherMessage): ByteArray = when (message) {
        is ListenSkip -> WireWriter(1 + ID + 1).u8(LISTEN_SKIP).bytes(message.id.bytes).u8(message.step.id)
            .toByteArray()
        is ViewPhotos -> {
            val count = message.ids.size
            valid(message.total in 1..MAX_PHOTOS && count in 1..PHOTOS_PER_PIECE)
            valid(message.offset in 0 until message.total && message.offset + count <= message.total)
            valid(message.ids.all { it.size == PHOTO_ID_SIZE })
            val writer = WireWriter(1 + ID + 1 + 1 + 1 + count * PHOTO_ID_SIZE)
                .u8(VIEW_PHOTOS).bytes(message.view.bytes).u8(message.total).u8(message.offset).u8(count)
            message.ids.forEach { writer.bytes(it) }
            writer.toByteArray()
        }
        is ViewReply -> WireWriter(1 + ID + 1).u8(VIEW_REPLY).bytes(message.view.bytes).u8(message.answer.id)
            .toByteArray()
        is ViewFrame -> {
            valid(message.seq in 0..WatchCodec.MAX_SEQ && message.index in 0 until MAX_PHOTOS)
            valid(message.zoomPermille in MIN_ZOOM..MAX_ZOOM)
            valid(message.panX in -MAX_PAN..MAX_PAN && message.panY in -MAX_PAN..MAX_PAN)
            WireWriter(1 + ID + Int.SIZE_BYTES + 1 + 2 + 2 + 2)
                .u8(VIEW_FRAME).bytes(message.view.bytes).u32(message.seq).u8(message.index).u16(message.zoomPermille)
                .u16(message.panX + MAX_PAN).u16(message.panY + MAX_PAN).toByteArray()
        }
        is ViewEnd -> WireWriter(1 + ID).u8(VIEW_END).bytes(message.view.bytes).toByteArray()
    }

    /** The body after the type byte of bit-34 types 13 to 17; null for any other type. */
    internal fun decode(type: Int, reader: WireReader): TogetherMessage? = when (type) {
        LISTEN_SKIP -> ListenSkip(id(reader), ListenStep.fromId(reader.u8()) ?: invalid())
        VIEW_PHOTOS -> {
            val view = id(reader)
            val total = reader.u8()
            val offset = reader.u8()
            val count = reader.u8()
            valid(total in 1..MAX_PHOTOS && count in 1..PHOTOS_PER_PIECE)
            valid(offset < total && offset + count <= total)
            ViewPhotos(view, total, offset, List(count) { reader.fixed(PHOTO_ID_SIZE) })
        }
        VIEW_REPLY -> ViewReply(id(reader), ViewAnswer.fromId(reader.u8()) ?: invalid())
        VIEW_FRAME -> {
            val view = id(reader)
            val seq = reader.u32()
            val index = reader.u8()
            val zoom = reader.u16()
            val panX = reader.u16() - MAX_PAN
            val panY = reader.u16() - MAX_PAN
            valid(index < MAX_PHOTOS && zoom in MIN_ZOOM..MAX_ZOOM)
            valid(panX in -MAX_PAN..MAX_PAN && panY in -MAX_PAN..MAX_PAN)
            ViewFrame(view, seq, index, zoom, panX, panY)
        }
        VIEW_END -> ViewEnd(id(reader))
        else -> null
    }

    private fun id(reader: WireReader) = WatchId(reader.fixed(ID))

    private fun valid(condition: Boolean) {
        if (!condition) invalid()
    }

    private fun invalid(): Nothing = throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
}
