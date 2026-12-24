package nook.core.history.archive

import nook.core.common.error.ErrorCode
import nook.core.common.id.TimeSortableId
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.ChatCodec
import java.io.ByteArrayOutputStream

/** Bounds of the archive's records (ADR-082 item 3), each checked before anything is allocated from a length. */
object ArchiveLimits {
    const val CONTENT_VERSION = 1

    /** The largest record payload: a full chunk, or a message with the longest body and a thumbnail. */
    const val MAX_RECORD_BYTES = 128 * 1024

    /** File bytes travel in chunks of at most this size (one streaming segment). */
    const val CHUNK_BYTES = 64 * 1024
    const val MAX_FILE_BYTES = ChatCodec.MAX_ATTACHMENT_BYTES
    const val MAX_BODY_BYTES = ChatCodec.MAX_TEXT_BYTES

    /** ChatCodec's reaction bound (protocol review H1). */
    const val MAX_EMOJI_BYTES = 32
    const val MAX_NAME_BYTES = 1024
    const val MAX_MIME_BYTES = 255
    const val MAX_THUMBNAIL_BYTES = 64 * 1024

    /** The sticker library's thumbnail bound (StickerLimits). */
    const val MAX_STICKER_THUMBNAIL_BYTES = 16 * 1024
    const val MAX_FINGERPRINT_BYTES = 128
    const val MAX_LANGUAGE_BYTES = 35
    const val HASH_BYTES = 32
    const val ID_CHARS = 26

    /** An own attachment's identifier: 16 random bytes as lowercase hex (ChatEngine OWN_ATTACHMENT_ID). */
    const val HEX_ID_CHARS = 32

    /** Rows per export read and per import transaction, and the byte bound of one import transaction. */
    const val PAGE_ROWS = 200
    const val BATCH_BYTES = 1L shl 20
}

/** Record types (u8), frozen: a reader refuses any other (ADR-082 item 3). */
internal object RecordType {
    const val MANIFEST = 1
    const val MESSAGE = 2
    const val REACTION = 3
    const val ATTACHMENT = 4
    const val CHUNK = 5
    const val WATCH = 6
    const val END = 255
}

/** Frozen codes for the enumerations the archive carries; never the Kotlin ordinals. */
enum class ArchiveKind(val code: Int) { Text(0), Photo(1), Video(2), VoiceNote(3), File(4), Sticker(5) }

sealed interface ArchiveRecord {
    /** First record. [exporter]: the exporting phone's identity fingerprint, or empty when it had none. */
    class Manifest(val contentVersion: Int, val exportedAt: Long, val exporter: ByteArray) : ArchiveRecord {
        override fun toString(): String = "Manifest($contentVersion)"
    }

    /** A text or media message; [outgoing] is from the exporting phone's point of view. */
    data class Message(
        val id: String,
        val outgoing: Boolean,
        val kind: ArchiveKind,
        val body: String?,
        val replyTo: String?,
        val read: Boolean,
        val createdAt: Long,
        val sentAt: Long?,
        val deliveredAt: Long?,
        val readAt: Long?,
        val edited: Boolean,
        val editedAt: Long?,
        val captureProtected: Boolean,
        val attachmentId: String?,
    ) : ArchiveRecord {
        override fun toString(): String = "Message($kind)"
    }

    /** A reaction on the message before it; [mine]: by the exporting phone's person. */
    data class Reaction(val mine: Boolean, val emoji: String, val time: Long) : ArchiveRecord {
        override fun toString(): String = "Reaction(redacted)"
    }

    /**
     * The file of the message before it; its bytes follow as [Chunk] records. [contentHash] is the SHA-256 of those
     * bytes. A sticker also carries [animated], [frames] and [sensitive] (its library row); other kinds carry false,
     * null and false.
     */
    @Suppress("LongParameterList") // One field per wire field, in wire order.
    class Attachment(
        val id: String,
        val kind: ArchiveKind,
        val displayName: String?,
        val byteSize: Long,
        val mimeType: String,
        val contentHash: ByteArray,
        val thumbnail: ByteArray?,
        val width: Int?,
        val height: Int?,
        val durationMs: Long?,
        val createdAt: Long,
        val savedToVault: Boolean,
        val animated: Boolean = false,
        val frames: Int? = null,
        val sensitive: Boolean = false,
    ) : ArchiveRecord {
        override fun toString(): String = "Attachment($kind)"
    }

    class Chunk(val bytes: ByteArray) : ArchiveRecord {
        override fun toString(): String = "Chunk(${bytes.size})"
    }

    data class Watch(
        val fingerprint: String,
        val displayName: String,
        val lastPositionMs: Long,
        val durationMs: Long,
        val lastWatchedAt: Long,
        val audioLanguage: String?,
        val subtitleLanguage: String?,
    ) : ArchiveRecord {
        override fun toString(): String = "Watch(redacted)"
    }

    /** Last record: what came before it, so a reader can tell a whole archive from a cut one. */
    data class End(
        val messages: Long,
        val reactions: Long,
        val attachments: Long,
        val watch: Long,
        val fileBytes: Long,
    ) : ArchiveRecord
}

/**
 * Payload encoding (ADR-082 item 3): fixed field order, big-endian integers, strings as u32 length and UTF-8, optional
 * fields behind a presence byte (0 or 1, anything else refused). [decode] is total: any payload yields a record or
 * STORAGE_ARCHIVE_INVALID, and never allocates more than the payload's own size.
 */
internal object ArchiveCodec {
    private const val FLAG_EDITED = 1
    private const val FLAG_PROTECTED = 2
    private const val FLAGS = FLAG_EDITED or FLAG_PROTECTED
    private const val STICKER_ANIMATED = 1
    private const val STICKER_SENSITIVE = 2
    private const val STICKER_FLAGS = STICKER_ANIMATED or STICKER_SENSITIVE
    private val PRINTABLE = 0x21..0x7E
    private val HEX_ID = Regex("[0-9a-f]{32}")

    fun type(record: ArchiveRecord): Int = when (record) {
        is ArchiveRecord.Manifest -> RecordType.MANIFEST
        is ArchiveRecord.Message -> RecordType.MESSAGE
        is ArchiveRecord.Reaction -> RecordType.REACTION
        is ArchiveRecord.Attachment -> RecordType.ATTACHMENT
        is ArchiveRecord.Chunk -> RecordType.CHUNK
        is ArchiveRecord.Watch -> RecordType.WATCH
        is ArchiveRecord.End -> RecordType.END
    }

    // One branch per record type: splitting it would scatter the format.
    @Suppress("CyclomaticComplexMethod")
    fun encode(record: ArchiveRecord): ByteArray = Fields.Writer().apply {
        when (record) {
            is ArchiveRecord.Manifest -> {
                u16(record.contentVersion)
                i64(record.exportedAt)
                bytes(record.exporter)
            }
            is ArchiveRecord.Message -> with(record) {
                text(id)
                u8(if (outgoing) 1 else 0)
                u8(kind.code)
                optText(body)
                optText(replyTo)
                u8(if (read) 1 else 0)
                i64(createdAt)
                optI64(sentAt)
                optI64(deliveredAt)
                optI64(readAt)
                u8((if (edited) FLAG_EDITED else 0) or (if (captureProtected) FLAG_PROTECTED else 0))
                optI64(editedAt)
                optText(attachmentId)
            }
            is ArchiveRecord.Reaction -> {
                u8(if (record.mine) 1 else 0)
                text(record.emoji)
                i64(record.time)
            }
            is ArchiveRecord.Attachment -> with(record) {
                text(id)
                u8(kind.code)
                optText(displayName)
                i64(byteSize)
                text(mimeType)
                bytes(contentHash)
                optBytes(thumbnail)
                optI64(width?.toLong())
                optI64(height?.toLong())
                optI64(durationMs)
                i64(createdAt)
                u8(if (savedToVault) 1 else 0)
                u8((if (animated) STICKER_ANIMATED else 0) or (if (sensitive) STICKER_SENSITIVE else 0))
                optI64(frames?.toLong())
            }
            is ArchiveRecord.Chunk -> raw(record.bytes)
            is ArchiveRecord.Watch -> with(record) {
                text(fingerprint)
                text(displayName)
                i64(lastPositionMs)
                i64(durationMs)
                i64(lastWatchedAt)
                optText(audioLanguage)
                optText(subtitleLanguage)
            }
            is ArchiveRecord.End -> with(record) {
                i64(messages)
                i64(reactions)
                i64(attachments)
                i64(watch)
                i64(fileBytes)
            }
        }
    }.toByteArray()

    fun decode(type: Int, payload: ByteArray): Outcome<ArchiveRecord> = try {
        val reader = Fields.Reader(payload)
        val record = when (type) {
            RecordType.MANIFEST -> manifest(reader)
            RecordType.MESSAGE -> message(reader)
            RecordType.REACTION -> ArchiveRecord.Reaction(
                reader.bool(),
                reader.text(1, ArchiveLimits.MAX_EMOJI_BYTES),
                reader.i64()
            )
            RecordType.ATTACHMENT -> attachment(reader)
            RecordType.CHUNK -> chunk(payload)
            RecordType.WATCH -> watch(reader)
            RecordType.END -> ArchiveRecord.End(
                reader.count(),
                reader.count(),
                reader.count(),
                reader.count(),
                reader.count()
            )
            else -> throw Fields.Invalid()
        }
        // A later content version may add Manifest fields: its version alone is read, so it reports UNSUPPORTED.
        val later = record is ArchiveRecord.Manifest && record.contentVersion != ArchiveLimits.CONTENT_VERSION
        if (type != RecordType.CHUNK && !later) reader.expectEnd()
        Outcome.Success(record)
    } catch (_: Fields.Invalid) {
        failure(ErrorCode.STORAGE_ARCHIVE_INVALID)
    }

    private fun manifest(r: Fields.Reader): ArchiveRecord.Manifest {
        val version = r.u16()
        if (version != ArchiveLimits.CONTENT_VERSION) return ArchiveRecord.Manifest(version, 0, ByteArray(0))
        val at = r.i64()
        val exporter = r.bytes(0, ArchiveLimits.HASH_BYTES)
        if (exporter.isNotEmpty() && exporter.size != ArchiveLimits.HASH_BYTES) throw Fields.Invalid()
        return ArchiveRecord.Manifest(version, at, exporter)
    }

    private fun message(r: Fields.Reader): ArchiveRecord.Message {
        val id = r.id()
        val outgoing = r.bool()
        val kind = r.kind()
        val body = r.optText(0, ArchiveLimits.MAX_BODY_BYTES)
        val replyTo = r.optId()
        val read = r.bool()
        val createdAt = r.i64()
        val sentAt = r.optI64()
        val deliveredAt = r.optI64()
        val readAt = r.optI64()
        val flags = r.u8()
        if (flags and FLAGS.inv() != 0) throw Fields.Invalid()
        val editedAt = r.optI64()
        val attachmentId = if (r.bool()) r.attachmentId() else null
        // Text has a body and no file; media has a file. Anything else would import as an unreadable row.
        val shaped = if (kind == ArchiveKind.Text) body != null && attachmentId == null else attachmentId != null
        if (!shaped) throw Fields.Invalid()
        return ArchiveRecord.Message(
            id, outgoing, kind, body, replyTo, read, createdAt, sentAt, deliveredAt, readAt,
            edited = flags and FLAG_EDITED != 0, editedAt = editedAt, captureProtected = flags and FLAG_PROTECTED != 0,
            attachmentId = attachmentId,
        )
    }

    /**
     * ChatCodec's sticker shape: a canvas within 512 px; a still is one frame of no length; an animation 1 to 120
     * frames.
     */
    @Suppress("LongParameterList") // One parameter per field checked.
    private fun stickerShaped(
        animated: Boolean,
        size: Long,
        width: Int?,
        height: Int?,
        frames: Int?,
        duration: Long?
    ): Boolean {
        val side = 1..ChatCodec.MAX_STICKER_SIDE
        if (width !in side || height !in side || frames == null) return false
        return if (animated) {
            frames in 1..ChatCodec.MAX_STICKER_FRAMES && (duration ?: 0L) in 1..ChatCodec.MAX_STICKER_MILLIS &&
                size in 1..ChatCodec.MAX_STICKER_BYTES
        } else {
            frames == 1 && (duration == null || duration == 0L) && size in 1..ChatCodec.MAX_STATIC_STICKER_BYTES
        }
    }

    private fun attachment(r: Fields.Reader): ArchiveRecord.Attachment {
        val id = r.attachmentId()
        val kind = r.kind()
        val name = r.optText(0, ArchiveLimits.MAX_NAME_BYTES)
        val size = r.i64()
        val mime = r.text(1, ArchiveLimits.MAX_MIME_BYTES)
        val hash = r.bytes(ArchiveLimits.HASH_BYTES, ArchiveLimits.HASH_BYTES)
        val thumbnail = r.optBytes(ArchiveLimits.MAX_THUMBNAIL_BYTES)
        val width = r.optInt()
        val height = r.optInt()
        val duration = r.optI64()
        val createdAt = r.i64()
        val saved = r.bool()
        val sticker = r.u8()
        val frames = r.optInt()
        // A sticker meets exactly the live chat's sticker rules (protocol re-review M-1); other kinds never carry
        // sticker fields.
        val shaped = if (kind == ArchiveKind.Sticker) {
            stickerShaped(sticker and STICKER_ANIMATED != 0, size, width, height, frames, duration) &&
                (thumbnail?.size ?: 0) <= ArchiveLimits.MAX_STICKER_THUMBNAIL_BYTES
        } else {
            sticker == 0 && frames == null
        }
        val flagsKnown = sticker and STICKER_FLAGS.inv() == 0
        val known = kind != ArchiveKind.Text && size in 1..ArchiveLimits.MAX_FILE_BYTES && flagsKnown
        if (!known || !shaped) throw Fields.Invalid()
        return ArchiveRecord.Attachment(
            id, kind, name, size, mime, hash, thumbnail, width, height, duration, createdAt, saved,
            animated = sticker and STICKER_ANIMATED != 0,
            frames = frames,
            sensitive = sticker and STICKER_SENSITIVE != 0,
        )
    }

    private fun chunk(payload: ByteArray): ArchiveRecord.Chunk {
        if (payload.isEmpty() || payload.size > ArchiveLimits.CHUNK_BYTES) throw Fields.Invalid()
        return ArchiveRecord.Chunk(payload)
    }

    private fun watch(r: Fields.Reader) = ArchiveRecord.Watch(
        // Printable ASCII only: byte order (SQLite) and UTF-16 order (the walker) then agree (protocol review L7).
        fingerprint = r.text(1, ArchiveLimits.MAX_FINGERPRINT_BYTES).also { f ->
            if (f.any { it.code !in PRINTABLE }) throw Fields.Invalid()
        },
        displayName = r.text(0, ArchiveLimits.MAX_NAME_BYTES),
        lastPositionMs = r.i64(),
        durationMs = r.i64(),
        lastWatchedAt = r.i64(),
        audioLanguage = r.optText(1, ArchiveLimits.MAX_LANGUAGE_BYTES),
        subtitleLanguage = r.optText(1, ArchiveLimits.MAX_LANGUAGE_BYTES),
    )

    private fun Fields.Reader.kind(): ArchiveKind {
        val code = u8()
        return ArchiveKind.entries.firstOrNull { it.code == code } ?: throw Fields.Invalid()
    }

    /** A message identifier in its one canonical spelling, so string order and equality are identity (review M6). */
    private fun Fields.Reader.id(): String = text(ArchiveLimits.ID_CHARS, ArchiveLimits.ID_CHARS).also {
        if (!canonicalId(it)) throw Fields.Invalid()
    }

    /** A canonical time-sortable identifier, or an own attachment's 32 lowercase hex characters (review C1). */
    private fun Fields.Reader.attachmentId(): String = text(1, ArchiveLimits.HEX_ID_CHARS).also {
        if (!canonicalId(it) && !HEX_ID.matches(it)) throw Fields.Invalid()
    }

    private fun canonicalId(text: String): Boolean =
        text.length == ArchiveLimits.ID_CHARS &&
            (TimeSortableId.parse(text) as? Outcome.Success)?.value?.toString() == text

    private fun Fields.Reader.optId(): String? = if (bool()) id() else null

    private fun Fields.Reader.count(): Long = i64().also { if (it < 0) throw Fields.Invalid() }

    private fun Fields.Reader.optInt(): Int? = optI64()?.let {
        if (it !in 0..Int.MAX_VALUE) throw Fields.Invalid()
        it.toInt()
    }
}

/** The field primitives behind [ArchiveCodec]. */
internal object Fields {
    /** A malformed payload; never escapes [ArchiveCodec.decode]. No stack trace: it is control flow. */
    class Invalid : RuntimeException(null, null, false, false)

    class Writer {
        private val out = ByteArrayOutputStream()

        fun u8(value: Int) = out.write(value and BYTE_MASK)
        fun u16(value: Int) = repeat(Short.SIZE_BYTES) { u8(value ushr ((Short.SIZE_BYTES - 1 - it) * BYTE_BITS)) }
        fun u32(
            value: Long
        ) = repeat(Int.SIZE_BYTES) { u8((value ushr ((Int.SIZE_BYTES - 1 - it) * BYTE_BITS)).toInt()) }
        fun i64(
            value: Long
        ) = repeat(Long.SIZE_BYTES) { u8((value ushr ((Long.SIZE_BYTES - 1 - it) * BYTE_BITS)).toInt()) }
        fun raw(value: ByteArray) = out.write(value)

        fun bytes(value: ByteArray) {
            u32(value.size.toLong())
            raw(value)
        }

        fun text(value: String) = bytes(value.toByteArray(Charsets.UTF_8))
        fun optText(value: String?) = if (value == null) {
            u8(0)
        } else {
            u8(1)
            text(value)
        }
        fun optBytes(value: ByteArray?) = if (value == null) {
            u8(0)
        } else {
            u8(1)
            bytes(value)
        }
        fun optI64(value: Long?) = if (value == null) {
            u8(0)
        } else {
            u8(1)
            i64(value)
        }
        fun toByteArray(): ByteArray = out.toByteArray()
    }

    class Reader(private val buffer: ByteArray) {
        private var at = 0

        fun u8(): Int {
            if (at >= buffer.size) throw Invalid()
            return buffer[at++].toInt() and BYTE_MASK
        }

        fun u16(): Int = (u8() shl BYTE_BITS) or u8()

        fun u32(): Long {
            var value = 0L
            repeat(Int.SIZE_BYTES) { value = (value shl BYTE_BITS) or u8().toLong() }
            return value
        }

        fun i64(): Long {
            var value = 0L
            repeat(Long.SIZE_BYTES) { value = (value shl BYTE_BITS) or u8().toLong() }
            return value
        }

        fun bool(): Boolean = when (u8()) {
            0 -> false
            1 -> true
            else -> throw Invalid()
        }

        /** A length-prefixed field of [min]..[max] bytes; the length is checked against both before any copy. */
        fun bytes(min: Int, max: Int): ByteArray {
            val length = u32()
            if (length < min || length > max || length > buffer.size - at) throw Invalid()
            return buffer.copyOfRange(at, at + length.toInt()).also { at += length.toInt() }
        }

        /** UTF-8 that must decode without replacement. */
        fun text(min: Int, max: Int): String {
            val raw = bytes(min, max)
            val decoder = Charsets.UTF_8.newDecoder()
            return try {
                decoder.decode(java.nio.ByteBuffer.wrap(raw)).toString()
            } catch (_: java.nio.charset.CharacterCodingException) {
                throw Invalid()
            }
        }

        fun optText(min: Int, max: Int): String? = if (bool()) text(min, max) else null
        fun optBytes(max: Int): ByteArray? = if (bool()) bytes(1, max) else null
        fun optI64(): Long? = if (bool()) i64() else null

        fun expectEnd() {
            if (at != buffer.size) throw Invalid()
        }
    }

    private const val BYTE_BITS = 8
    private const val BYTE_MASK = 0xFF
}
