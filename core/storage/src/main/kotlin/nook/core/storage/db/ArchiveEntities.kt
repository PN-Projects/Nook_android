package nook.core.storage.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * The pairing epoch of messages imported from an encrypted archive (ADR-082 item 7). Never the current epoch (that is
 * 0 or more), so imported messages are never covered by history digests, repaired, offered to a restore, or shown in
 * the chat of the current pairing; they appear only in the read-only earlier history.
 */
const val ARCHIVE_EPOCH = -2L

/** When the current pairing began; with no partner, later than any message, so only non-legacy rows qualify. */
internal const val SINCE = "COALESCE((SELECT paired_at FROM partner LIMIT 1), 9223372036854775807)"

/**
 * [OF_THIS_PAIRING] for the message table aliased as m, with the pairing time read from the partner row ([SINCE]), as
 * a boolean expression: for reads that do not run in the chat engine, which knows the pairing (ADR-108 item 5).
 */
internal const val M_OF_THIS_PAIRING =
    "(m.pairing_epoch = $CURRENT_EPOCH AND (m.created_at >= $SINCE OR m.$NOT_LEGACY))"

/**
 * Messages an archive carries (ADR-082 item 4): those the chat of the current pairing shows (the same rule as
 * OF_THIS_PAIRING) and earlier imported ones; not deleted, view-once, disappearing or system lines; own messages only
 * once Delivered or Read; text with a body, or media whose file this phone holds (the sticker library's file for a
 * sticker). For the message table aliased as m.
 */
private const val EXPORTABLE = "($M_OF_THIS_PAIRING " +
    "OR m.pairing_epoch = $ARCHIVE_EPOCH) " +
    "AND m.deleted = 0 AND m.view_once = 0 AND m.disappear_after_seconds IS NULL " +
    "AND (m.direction = 'Incoming' OR m.state IN ('Delivered', 'Read')) " +
    "AND ((m.kind = 'Text' AND m.attachment_id IS NULL AND m.body IS NOT NULL) " +
    "OR (m.kind IN ('Photo', 'Video', 'VoiceNote', 'File') AND EXISTS (SELECT 1 FROM attachment a " +
    "WHERE a.id = m.attachment_id AND a.transfer_state = 'Complete' AND a.vault_file_name IS NOT NULL " +
    "AND a.wrapped_file_key IS NOT NULL)) " +
    "OR (m.kind = 'Sticker' AND EXISTS (SELECT 1 FROM attachment a JOIN sticker s ON s.hash = a.content_hash " +
    "WHERE a.id = m.attachment_id AND s.file_id IS NOT NULL AND s.vault_file_name IS NOT NULL " +
    "AND s.wrapped_file_key IS NOT NULL)))"

/** Totals for an export's progress. */
data class ArchiveCount(val messages: Long, val bytes: Long?)

/**
 * Archive export and import (ADR-082). Export reads are keyset pages on the primary key; imports insert with IGNORE,
 * so a row already here is kept as it is and an import applies at most once.
 */
@Dao
interface ArchiveDao {
    /** O(k + s + log n) for k rows returned and s rows skipped by the filter. */
    @Query("SELECT m.* FROM message m WHERE m.id > :after AND $EXPORTABLE ORDER BY m.id LIMIT :limit")
    fun exportPage(after: String, limit: Int): List<MessageEntity>

    /** One pass over the history, once per export. File bytes count a sticker's attachment size. */
    @Query(
        "SELECT COUNT(*) AS messages, SUM((SELECT a.byte_size FROM attachment a WHERE a.id = m.attachment_id)) " +
            "AS bytes FROM message m WHERE $EXPORTABLE",
    )
    fun count(): ArchiveCount

    @Query("SELECT * FROM reaction WHERE message_id IN (:ids)")
    fun reactions(ids: List<String>): List<ReactionEntity>

    @Query("SELECT * FROM attachment WHERE id IN (:ids)")
    fun attachments(ids: List<String>): List<AttachmentEntity>

    @Query("SELECT * FROM sticker WHERE hash = :hash")
    fun sticker(hash: ByteArray): StickerEntity?

    @Query("SELECT * FROM watch_progress WHERE fingerprint > :after ORDER BY fingerprint LIMIT :limit")
    fun watchPage(after: String, limit: Int): List<WatchProgressEntity>

    /** The message or the attachment identifier is already used. O(log n). */
    @Query(
        "SELECT EXISTS(SELECT 1 FROM message WHERE id = :id) " +
            "OR EXISTS(SELECT 1 FROM attachment WHERE id = :attachmentId)",
    )
    fun present(id: String, attachmentId: String?): Boolean

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertMessages(rows: List<MessageEntity>): List<Long>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertAttachments(rows: List<AttachmentEntity>): List<Long>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertReactions(rows: List<ReactionEntity>): List<Long>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertSticker(row: StickerEntity): Long

    /** Gives a sticker row without a file the file an import wrote, with its size; 0 when it already had one. */
    @Query(
        "UPDATE sticker SET file_id = :fileId, vault_file_name = :fileName, wrapped_file_key = :wrappedKey, " +
            "byte_size = :byteSize, animated = :animated, width = :width, height = :height, frames = :frames, " +
            "duration_ms = :durationMs WHERE hash = :hash AND vault_file_name IS NULL",
    )
    @Suppress("LongParameterList")
    fun attachStickerFile(
        hash: ByteArray,
        fileId: String,
        fileName: String,
        wrappedKey: ByteArray,
        byteSize: Int,
        animated: Boolean,
        width: Int,
        height: Int,
        frames: Int,
        durationMs: Int,
    ): Int

    /** Takes back messages of this import whose attachment identifier turned out to be taken. */
    @Query("DELETE FROM message WHERE id IN (:ids) AND pairing_epoch != $ARCHIVE_EPOCH")
    fun dropUnattached(ids: List<String>): Int

    /** Sticky, as everywhere (STICKERS.md section 5 rule 2). */
    @Query("UPDATE sticker SET sensitive = 1 WHERE hash = :hash")
    fun markStickerSensitive(hash: ByteArray): Int

    /** Moves just-inserted messages to the archive epoch (the insert trigger stamped the current one). */
    @Query("UPDATE message SET pairing_epoch = $ARCHIVE_EPOCH, archived = 1 WHERE id IN (:ids)")
    fun markArchived(ids: List<String>): Int

    /** When the current pairing began; null when unpaired. */
    @Query("SELECT paired_at FROM partner LIMIT 1")
    fun pairedAt(): Long?

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertWatch(rows: List<WatchProgressEntity>): List<Long>

    /**
     * The earlier history, newest first, before the cursor ([beforeCreated], [beforeId]) exclusive: a seek on the
     * archived half of the chat index, O(k + log n).
     */
    @Query(
        "SELECT * FROM message INDEXED BY index_message_archived_created_id WHERE archived = 1 AND deleted = 0 " +
            "AND (created_at, id) < (:beforeCreated, :beforeId) " +
            "ORDER BY created_at DESC, id DESC LIMIT :limit",
    )
    suspend fun earlierPage(beforeCreated: Long, beforeId: String, limit: Int): List<MessageEntity>

    /** O(a) for the a imported rows: the index finds them, and each row is read once for its deleted flag. */
    @Query(
        "SELECT COUNT(*) FROM message INDEXED BY index_message_archived_created_id WHERE archived = 1 AND deleted = 0"
    )
    suspend fun earlierCount(): Long
}
