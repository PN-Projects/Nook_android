package nook.core.history

import nook.core.common.error.ErrorCode
import nook.core.protocol.chat.ChatCodec
import nook.core.protocol.chat.MessageId
import nook.core.protocol.history.RestoreCodec
import nook.core.protocol.history.RestoreItem
import nook.core.protocol.history.RestoreKind
import nook.core.protocol.history.RestoreMedia
import nook.core.protocol.history.RestoreScope
import nook.core.protocol.history.RestoreSticker
import nook.core.storage.db.AttachmentEntity
import nook.core.storage.db.AttachmentSource
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.RestoreRow
import nook.core.storage.db.StickerEntity
import nook.core.storage.db.StickerSource
import nook.core.storage.db.TransferState

/**
 * How a restore turns the source's rows into items, and items into the requester's rows (ADR-072 item 8, ADR-073).
 * Pure: no storage, no network. Every function is O(item).
 */
internal object RestoreItems {
    /** Stickers travel as canonical WebP (ADR-070). */
    const val STICKER_TYPE = "image/webp"

    /**
     * Whether [row] is inside the source's chosen [scope] (ADR-103): its creation time in the date range, and
     * photos, videos, voice notes and files only with media, stickers only with stickers. O(1).
     */
    fun inScope(row: RestoreRow, scope: RestoreScope): Boolean = scope.covers(row.createdAt) && when (row.kind) {
        MessageKind.Sticker -> scope.stickers
        MessageKind.Photo, MessageKind.Video, MessageKind.VoiceNote, MessageKind.File -> scope.media
        else -> true
    }

    /**
     * One row as the requester will hold it: the direction turns around and read state is conservative. [key] gives
     * the item's transfer key when the source holds its file (ADR-073 item 2). Null for a row no page can carry.
     */
    fun item(row: RestoreRow, marker: String, key: (RestoreRow) -> ByteArray?): RestoreItem? {
        val id = MessageId.parse(row.id) ?: return null
        val kind = kindOf(row.kind) ?: return null
        val requesterWrote = row.direction == Direction.Incoming
        val read = if (requesterWrote) row.id <= marker else row.state == MessageState.Read
        // A row edited before edit times were kept still shows as edited, at its creation time.
        val editedAt = if (row.edited) row.editedAt ?: row.createdAt else null
        val sticker = if (kind == RestoreKind.Sticker) stickerOf(row, key) ?: return null else null
        val media = if (kind.attachment != null) mediaOf(row, kind, key) ?: return null else null
        val item = RestoreItem(
            id = id,
            mine = requesterWrote,
            read = read,
            kind = kind,
            createdAt = row.createdAt.coerceIn(0, RestoreCodec.MAX_TIME),
            editedAt = editedAt?.coerceIn(0, RestoreCodec.MAX_TIME),
            // A sensitive sticker is always shown under the secure window (STICKERS.md section 5).
            captureProtected = row.captureProtected || sticker?.sensitive == true,
            replyTo = row.replyTo?.let(MessageId::parse),
            body = bodyOf(row, kind),
            media = media,
            sticker = sticker,
        )
        return item.takeIf(RestoreCodec::canEncode)
    }

    private fun kindOf(kind: MessageKind): RestoreKind? = when (kind) {
        MessageKind.Text -> RestoreKind.Text
        MessageKind.Photo -> RestoreKind.Photo
        MessageKind.Video -> RestoreKind.Video
        MessageKind.VoiceNote -> RestoreKind.VoiceNote
        MessageKind.File -> RestoreKind.File
        MessageKind.Sticker -> RestoreKind.Sticker
        MessageKind.System -> null
    }

    private fun messageKindOf(kind: RestoreKind): MessageKind = when (kind) {
        RestoreKind.Text -> MessageKind.Text
        RestoreKind.Photo -> MessageKind.Photo
        RestoreKind.Video -> MessageKind.Video
        RestoreKind.VoiceNote -> MessageKind.VoiceNote
        RestoreKind.File -> MessageKind.File
        RestoreKind.Sticker -> MessageKind.Sticker
    }

    /** Text as it is; a caption that would not fit is dropped rather than the item; a sticker has none. */
    private fun bodyOf(row: RestoreRow, kind: RestoreKind): String {
        val body = row.body.orEmpty()
        return when (kind) {
            RestoreKind.Text -> body
            RestoreKind.Sticker -> ""
            else -> body.takeIf { it.toByteArray(Charsets.UTF_8).size <= ChatCodec.MAX_CAPTION_BYTES }.orEmpty()
        }
    }

    private fun mediaOf(row: RestoreRow, kind: RestoreKind, key: (RestoreRow) -> ByteArray?): RestoreMedia? {
        val hash = row.contentHash?.takeIf { it.size == ChatCodec.HASH_SIZE } ?: return null
        return RestoreMedia(
            size = row.attachmentSize ?: return null,
            mediaType = row.mediaType ?: return null,
            contentHash = hash,
            width = row.width?.takeIf { it in 0..U16 } ?: 0,
            height = row.height?.takeIf { it in 0..U16 } ?: 0,
            durationMillis = row.durationMs?.takeIf { it in 0..ChatCodec.MAX_DURATION_MILLIS } ?: 0,
            // A thumbnail too large for the wire is left out; the item still restores.
            thumbnail = row.thumbnail?.takeIf { it.size <= ChatCodec.MAX_THUMBNAIL_BYTES } ?: EMPTY,
            name = if (kind == RestoreKind.File) fileName(row.displayName) else "",
            key = key(row),
        )
    }

    private fun stickerOf(row: RestoreRow, key: (RestoreRow) -> ByteArray?): RestoreSticker? {
        val hash = row.contentHash?.takeIf { it.size == ChatCodec.HASH_SIZE } ?: return null
        val animated = row.stickerAnimated ?: return null
        return RestoreSticker(
            animated = animated,
            sensitive = row.stickerSensitive == true,
            size = row.stickerSize ?: row.attachmentSize?.toInt() ?: return null,
            contentHash = hash,
            width = row.stickerWidth ?: return null,
            height = row.stickerHeight ?: return null,
            frames = row.stickerFrames ?: return null,
            durationMillis = row.stickerDurationMs ?: return null,
            key = key(row),
        )
    }

    /**
     * A file's shown name as the wire allows it: no path separators, no format, control or line-breaking characters
     * (they can disguise an extension), at most [ChatCodec.MAX_NAME_BYTES] bytes cut at a code point.
     */
    fun fileName(name: String?): String {
        val kept = StringBuilder()
        var bytes = 0
        var at = 0
        val text = name.orEmpty()
        var full = false
        while (at < text.length && !full) {
            val point = text.codePointAt(at)
            at += Character.charCount(point)
            val shown = point != '/'.code && point != '\\'.code && Character.getType(point) !in HIDDEN_TYPES
            val size = String(Character.toChars(point)).toByteArray(Charsets.UTF_8).size
            full = shown && bytes + size > ChatCodec.MAX_NAME_BYTES
            if (shown && !full) {
                bytes += size
                kept.appendCodePoint(point)
            }
        }
        return kept.toString()
    }

    /**
     * The requester's message row: own messages keep no edit time, so chat never sends their edits again; the
     * partner's keep theirs, so a stale edit stays ignored. A media item points at its attachment row, named by the
     * message identifier as for a live offer.
     */
    fun message(item: RestoreItem, now: Long): MessageEntity {
        val state = if (item.mine && item.read) MessageState.Read else MessageState.Delivered
        return MessageEntity(
            id = item.id.text,
            direction = if (item.mine) Direction.Outgoing else Direction.Incoming,
            kind = messageKindOf(item.kind),
            body = item.body.ifEmpty { null },
            replyTo = item.replyTo?.text,
            state = state,
            failureCode = null,
            createdAt = item.createdAt,
            sentAt = if (item.mine) item.createdAt else null,
            deliveredAt = if (item.mine) item.createdAt else now,
            readAt = if (!item.mine && item.read) now else null,
            disappearAfterSeconds = null,
            disappearDeadline = null,
            viewOnce = false,
            viewOnceConsumed = false,
            edited = item.editedAt != null,
            deleted = false,
            attachmentId = item.id.text.takeIf { item.kind.media },
            retryCount = 0,
            nextAttemptAt = null,
            captureProtected = item.captureProtected,
            editedAt = if (item.mine) null else item.editedAt,
        )
    }

    /**
     * The requester's attachment row (ADR-073 items 3, 4 and 8): Restored, not accepted until the person chooses, with
     * the item's transfer key; without a key the source no longer holds the file, and the row says so at once.
     */
    fun attachment(item: RestoreItem): AttachmentEntity? {
        val media = item.media
        val sticker = item.sticker
        if (media == null && sticker == null) return null
        val key = item.key
        return AttachmentEntity(
            id = item.id.text,
            messageId = item.id.text,
            kind = messageKindOf(item.kind),
            vaultFileName = null,
            // The partner's name is shown without invisible formatting, as a live one is (security review L4).
            displayName = media?.name?.let(::shownName),
            byteSize = media?.size ?: sticker!!.size.toLong(),
            mimeType = media?.mediaType ?: STICKER_TYPE,
            contentHash = media?.contentHash ?: sticker!!.contentHash,
            wrappedFileKey = null,
            thumbnail = media?.thumbnail?.takeIf { it.isNotEmpty() },
            width = (media?.width ?: sticker?.width)?.takeIf { it > 0 },
            height = (media?.height ?: sticker?.height)?.takeIf { it > 0 },
            durationMs = (media?.durationMillis ?: sticker?.durationMillis?.toLong())?.takeIf { it > 0 },
            transferState = if (key == null) TransferState.Failed else TransferState.Pending,
            bytesTransferred = 0,
            source = AttachmentSource.Restored,
            savedToVault = false,
            exported = false,
            createdAt = item.createdAt,
            transferKey = key,
            accepted = false,
            failureCode = if (key == null) ErrorCode.MEDIA_FILE_UNAVAILABLE.stableId else null,
        )
    }

    /** The requester's sticker library row for a restored sticker, as for a live offer (ADR-073 item 9). */
    fun sticker(item: RestoreItem, now: Long): StickerEntity? {
        val sticker = item.sticker ?: return null
        return StickerEntity(
            hash = sticker.contentHash,
            fileId = null,
            vaultFileName = null,
            wrappedFileKey = null,
            animated = sticker.animated,
            width = sticker.width,
            height = sticker.height,
            frames = sticker.frames,
            durationMs = sticker.durationMillis,
            byteSize = sticker.size,
            sensitive = sticker.sensitive,
            source = StickerSource.Received,
            createdAt = now,
        )
    }

    private const val U16 = 0xFFFF
    private val EMPTY = ByteArray(0)

    /** Character types never kept in a file name: they can hide or reorder what the name shows. */
    /** [name] without format, control and separator characters (a right-to-left override hides an extension). */
    internal fun shownName(name: String): String? {
        val kept = StringBuilder(name.length)
        var at = 0
        while (at < name.length) {
            val point = name.codePointAt(at)
            if (Character.getType(point) !in HIDDEN_TYPES) kept.appendCodePoint(point)
            at += Character.charCount(point)
        }
        return kept.toString().ifEmpty { null }
    }

    private val HIDDEN_TYPES = setOf(
        Character.FORMAT.toInt(),
        Character.CONTROL.toInt(),
        Character.LINE_SEPARATOR.toInt(),
        Character.PARAGRAPH_SEPARATOR.toInt(),
    )
}
