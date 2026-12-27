package nook.core.storage.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * A message of the current pairing (ADR-072 amendment item 13): of the current pairing epoch, and either created at
 * or after the pairing time [since] (as before), or written after pairing epochs existed. The second arm admits
 * messages a restore imported, whose times predate the restore pairing, while an earlier partner's messages (an
 * older epoch, or legacy rows from before epochs) still never qualify. Needs the `:since` parameter.
 */
internal const val OF_THIS_PAIRING = "pairing_epoch = $CURRENT_EPOCH AND (created_at >= :since OR $NOT_LEGACY)"

/**
 * Chat reads and writes (M5, DATA_MODEL.md section 2). The blocking functions are for the chat engine's single
 * writer, which runs them inside one transaction with the ratchet records (a decryption and the message it carried
 * commit together); the flows are for the screen. State changes are monotonic: each update names the states it may
 * leave, so a late or repeated event can never move a message backwards.
 */
// One DAO for the message table's chat queries: the engine's transaction needs them together.
@Suppress("TooManyFunctions")
@Dao
interface ChatDao {
    /** O(log n). Returns -1 when the identifier exists (a duplicate): the caller acknowledges, never re-applies. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun insertIgnoring(message: MessageEntity): Long

    /**
     * Removes an archive-imported copy of message [id] so the live one takes its place (ADR-082): an imported row never
     * hides a message of the current pairing. Its attachment row goes with it; the vault sweep shreds the file.
     * O(log n).
     */
    @Query("DELETE FROM message WHERE id = :id AND pairing_epoch = $ARCHIVE_EPOCH")
    fun dropArchived(id: String): Int

    @Query("SELECT * FROM message WHERE id = :id")
    fun find(id: String): MessageEntity?

    /**
     * Every message at or after the cursor, newest first, with both reactions, the replied-to message and the
     * attachment (primary-key lookups). O(window + log n): the cursor bounds the window, never the history size.
     */
    @Query(
        """
        SELECT m.*, rm.emoji AS my_reaction, rp.emoji AS partner_reaction, r.body AS reply_body,
            r.direction AS reply_direction, r.deleted AS reply_deleted, r.capture_protected AS reply_capture_protected,
            a.transfer_state AS att_state, a.byte_size AS att_size, a.bytes_transferred AS att_done,
            a.thumbnail AS att_thumbnail, a.accepted AS att_accepted, a.failure_code AS att_failure,
            a.mime_type AS att_type, a.display_name AS att_name, a.vault_file_name AS att_file,
            a.wrapped_file_key AS att_key, a.duration_ms AS att_duration, a.content_hash AS att_hash,
            a.source AS att_source, a.width AS att_width, a.height AS att_height, s.animated AS sticker_animated,
            s.sensitive AS sticker_sensitive, s.vault_file_name IS NOT NULL AS sticker_ready,
            $M_OF_THIS_PAIRING AS this_pairing
        FROM message m INDEXED BY index_message_archived_created_id
        LEFT JOIN reaction rm ON rm.message_id = m.id AND rm.author = 'Me'
        LEFT JOIN reaction rp ON rp.message_id = m.id AND rp.author = 'Partner'
        LEFT JOIN message r ON r.id = m.reply_to AND r.pairing_epoch != $ARCHIVE_EPOCH
        LEFT JOIN attachment a ON a.id = m.attachment_id
        LEFT JOIN sticker s ON m.kind = 'Sticker' AND s.hash = a.content_hash
        WHERE m.archived = 0
            AND (m.created_at > :afterCreated OR (m.created_at = :afterCreated AND m.id >= :afterId))
        ORDER BY m.created_at DESC, m.id DESC
        LIMIT :cap
        """,
    )
    fun window(afterCreated: Long, afterId: String, cap: Int): Flow<List<ChatRow>>

    /** The cursor of the message [offset] places from the newest: O(offset + log n), offset bounded by the window. */
    @Query(
        "SELECT created_at, id FROM message INDEXED BY index_message_archived_created_id WHERE archived = 0 " +
            "ORDER BY created_at DESC, id DESC LIMIT 1 OFFSET :offset",
    )
    suspend fun cursorAt(offset: Int): ChatCursor?

    /**
     * Outgoing messages not yet stored by the partner after [afterId], in identifier order (this phone's identifiers
     * are strictly increasing): O(q + log n) on the state index. The cursor lets the outbox walk past messages it
     * already handed to this session.
     */
    @Query(
        """
        SELECT * FROM message INDEXED BY index_message_state_direction_id
        WHERE state IN ('Queued', 'Sending', 'Sent') AND direction = 'Outgoing' AND deleted = 0 AND id > :afterId
        ORDER BY id LIMIT :limit
        """,
    )
    fun undelivered(afterId: String, limit: Int): List<MessageEntity>

    /**
     * How many own messages the partner has not stored (ADR-084, the delivery hold's probe): a count on the state
     * index, so no message body is read while the lock screen shows. O(log n + k) for k undelivered. Unlike
     * [waitingCount] (a Flow for the screen) it is read once per probe, and rows kept from an earlier pairing never
     * count, so they cannot start a hold on every departure (protocol review round 3, L4). Capture notices (System
     * rows, ADR-101) never count: they are best effort, not something the person wrote, and one waiting for a partner
     * whose build cannot take it must not start a hold on every departure.
     */
    @Query(
        """
        SELECT COUNT(*) FROM message INDEXED BY index_message_state_direction_id
        WHERE state IN ('Queued', 'Sending', 'Sent') AND direction = 'Outgoing' AND deleted = 0
            AND kind != 'System' AND pairing_epoch != $ARCHIVE_EPOCH
        """,
    )
    fun undeliveredCount(): Int

    /**
     * Whether an own capture notice with [code] (SystemLines.CAPTURE_*) still waits for the partner to store it
     * (ADR-101): a new one of the same kind is then not queued, so at most one per kind waits. O(q + log n) on the
     * state index, q the undelivered own messages.
     */
    @Query(
        """
        SELECT EXISTS(SELECT 1 FROM message INDEXED BY index_message_state_direction_id
        WHERE state IN ('Queued', 'Sending', 'Sent') AND direction = 'Outgoing' AND kind = 'System' AND body = :code
            AND deleted = 0)
        """,
    )
    fun noticeWaiting(code: String): Boolean

    /** "Waiting for partner" count (UX_SPEC.md section 3.6), capture notices (ADR-101) left out: O(q + log n). */
    @Query(
        """
        SELECT COUNT(*) FROM message INDEXED BY index_message_state_direction_id
        WHERE state IN ('Queued', 'Sending', 'Sent') AND direction = 'Outgoing' AND deleted = 0
            AND kind != 'System'
        """,
    )
    fun waitingCount(): Flow<Int>

    /** After process death nothing is mid-send: O(q + log n). */
    @Query("UPDATE message SET state = 'Queued' WHERE state = 'Sending'")
    fun requeueSending(): Int

    /** Handed to the confirmed session; a re-send keeps the first sent time and counts the attempt. */
    @Query(
        """
        UPDATE message SET state = 'Sent', sent_at = COALESCE(sent_at, :at), retry_count = retry_count + 1
        WHERE id = :id AND direction = 'Outgoing' AND state IN ('Queued', 'Sending', 'Sent')
        """,
    )
    fun markSent(id: String, at: Long): Int

    /** An own message that can never be sent: out of the outbox with its reason. O(log n). */
    @Query(
        """
        UPDATE message SET state = 'Failed', failure_code = :code
        WHERE id = :id AND direction = 'Outgoing' AND state IN ('Queued', 'Sending', 'Sent')
        """,
    )
    fun markFailed(id: String, code: Int): Int

    /** The partner stored these: O(k log n). Messages already Delivered or Read are left as they are. */
    @Query(
        """
        UPDATE message SET state = 'Delivered', delivered_at = :at
        WHERE id IN (:ids) AND direction = 'Outgoing' AND state IN ('Queued', 'Sending', 'Sent')
            AND $OF_THIS_PAIRING
        """,
    )
    fun markDelivered(ids: List<String>, at: Long, since: Long): Int

    /**
     * Cumulative read receipt: every outgoing message up to [upTo] that the partner confirmed storing is read. Only
     * Delivered rows move: a read marker never promotes a message the partner has not acknowledged (Delivered means
     * persisted on the partner's phone, CLAUDE.md rule 17). O(r + log n) on the state index.
     */
    @Query(
        """
        UPDATE message INDEXED BY index_message_state_direction_id SET state = 'Read', read_at = :at
        WHERE state = 'Delivered' AND direction = 'Outgoing' AND id <= :upTo AND $OF_THIS_PAIRING
        """,
    )
    fun markReadUpTo(upTo: String, at: Long, since: Long): Int

    /** The message exists and belongs to the current pairing ([OF_THIS_PAIRING]): O(log n). */
    @Query("SELECT EXISTS(SELECT 1 FROM message WHERE id = :id AND $OF_THIS_PAIRING)")
    fun ofThisPairing(id: String, since: Long): Boolean

    /**
     * The sender's own edit; only a newer edit than the last one applies, and never to a deleted message. System lines
     * are immutable (ADR-101): a partner's capture notice is an incoming System row under an id the partner chose, and
     * an edit must never turn it into another line, such as a restore or safety-code line.
     */
    @Query(
        """
        UPDATE message SET body = :body, edited = 1, edited_at = :at
        WHERE id = :id AND direction = :direction AND deleted = 0 AND view_once = 0 AND kind != 'System'
            AND (edited_at IS NULL OR edited_at < :at)
        """,
    )
    fun edit(id: String, direction: Direction, body: String, at: Long): Int

    /**
     * Delete for both (FR-CHAT-2): the body is erased, a tombstone row stays so the conversation keeps its shape.
     * [at] is kept as the change time, so the request is sent to the partner like an edit. Never a System line
     * (ADR-101): a partner cannot withdraw the notice that their phone captured Nook.
     */
    @Query(
        """
        UPDATE message SET body = NULL, deleted = 1, reply_to = NULL, edited_at = :at
        WHERE id = :id AND direction = :direction AND deleted = 0 AND kind != 'System'
        """,
    )
    fun deleteForBoth(id: String, direction: Direction, at: Long): Int

    /**
     * ADR-086: the chat ratchet's copy of a partner's text wins over an early copy of the same id (a SmallChat that
     * reached a closed Nook first): its body, reply, send time, capture protection and timer. Never over an edit, a
     * deletion or a view-once, which came later from the sender, and only over a row an early copy could have made
     * (no capture protection, no timer), so nothing can lift a protection the ratchet set (security review round 2,
     * M-1). O(log n); 0 when nothing differed.
     */
    @Query(
        """
        UPDATE message SET body = :body, reply_to = :replyTo, sent_at = :sentAt, capture_protected = :protect,
            disappear_after_seconds = :seconds, disappear_deadline = :deadline
        WHERE id = :id AND direction = 'Incoming' AND kind = 'Text' AND attachment_id IS NULL AND deleted = 0
            AND edited = 0 AND view_once = 0 AND capture_protected = 0 AND disappear_after_seconds IS NULL
            AND (body IS NOT :body OR reply_to IS NOT :replyTo OR sent_at IS NOT :sentAt
                OR capture_protected != :protect OR disappear_after_seconds IS NOT :seconds)
        """,
    )
    @Suppress("LongParameterList") // One column each.
    fun confirmIncomingText(
        id: String,
        body: String?,
        replyTo: String?,
        sentAt: Long?,
        protect: Boolean,
        seconds: Int?,
        deadline: Long?,
    ): Int

    /** This phone's own edits and deletions after [at], oldest first (sent to the partner): O(k) over own rows. */
    @Query(
        """
        SELECT * FROM message INDEXED BY index_message_edited_at
        WHERE direction = 'Outgoing' AND edited_at > :at ORDER BY edited_at LIMIT :limit
        """,
    )
    fun changedSince(at: Long, limit: Int): List<MessageEntity>

    /** Incoming messages after the read marker: O(k + log n) on the (created, id) index. */
    @Query(
        """
        SELECT COUNT(*) FROM message
        WHERE direction = 'Incoming' AND deleted = 0 AND pairing_epoch != $ARCHIVE_EPOCH
            AND (created_at > :afterCreated OR (created_at = :afterCreated AND id > :afterId))
        """,
    )
    fun unreadAfter(afterCreated: Long, afterId: String): Flow<Int>

    /** The newest incoming message of the current pairing (stored no earlier than [since]): O(log n) on its index. */
    @Query(
        """
        SELECT id FROM message INDEXED BY index_message_direction_created_id
        WHERE direction = 'Incoming' AND created_at >= :since AND pairing_epoch != $ARCHIVE_EPOCH
        ORDER BY created_at DESC, id DESC LIMIT 1
        """,
    )
    fun newestIncomingId(since: Long): String?

    /**
     * The largest own identifier (identifiers stay increasing across restarts and clock steps). One index seek per
     * message state, O(s log n) for the s states: a single MAX over direction alone scanned every outgoing row (225 ms
     * at 500,000 messages). Lists every [MessageState]; a new state must be added here. Archive-imported rows (ADR-082)
     * are only ever Delivered or Read and never count: those two branches walk the index down from the top and stop at
     * the first row of a live pairing, O(a + log n) for the a imported rows above it (usually none, as imports are
     * older history).
     */
    @Query(
        """
        SELECT MAX(top) FROM (
        SELECT MAX(id) AS top FROM message INDEXED BY index_message_state_direction_id
        WHERE state = 'Queued' AND direction = 'Outgoing'
        UNION ALL
        SELECT MAX(id) AS top FROM message INDEXED BY index_message_state_direction_id
        WHERE state = 'Sending' AND direction = 'Outgoing'
        UNION ALL
        SELECT MAX(id) AS top FROM message INDEXED BY index_message_state_direction_id
        WHERE state = 'Sent' AND direction = 'Outgoing'
        UNION ALL
        SELECT * FROM (SELECT id AS top FROM message INDEXED BY index_message_state_direction_id
        WHERE state = 'Delivered' AND direction = 'Outgoing' AND pairing_epoch != $ARCHIVE_EPOCH
        ORDER BY id DESC LIMIT 1)
        UNION ALL
        SELECT * FROM (SELECT id AS top FROM message INDEXED BY index_message_state_direction_id
        WHERE state = 'Read' AND direction = 'Outgoing' AND pairing_epoch != $ARCHIVE_EPOCH
        ORDER BY id DESC LIMIT 1)
        UNION ALL
        SELECT MAX(id) AS top FROM message INDEXED BY index_message_state_direction_id
        WHERE state = 'Failed' AND direction = 'Outgoing'
        )
        """,
    )
    fun newestOutgoingId(): String?

    /**
     * A view-once item was opened (FR-MEDIA-7): the caption goes with it. On the phone that opened it the change time
     * is kept in edited_at, so the notice is sent to the partner like an edit (M6). O(log n).
     */
    @Query(
        """
        UPDATE message SET view_once_consumed = 1, body = NULL,
            edited_at = CASE WHEN direction = 'Incoming' THEN :at ELSE edited_at END
        WHERE id = :id AND direction = :direction AND view_once = 1 AND view_once_consumed = 0
        """,
    )
    fun consumeViewOnce(id: String, direction: Direction, at: Long): Int

    /** View-once items this phone opened after [at], oldest first (the notices to send): O(k) on the edit index. */
    @Query(
        """
        SELECT * FROM message INDEXED BY index_message_edited_at
        WHERE direction = 'Incoming' AND view_once_consumed = 1 AND edited_at > :at ORDER BY edited_at LIMIT :limit
        """,
    )
    fun consumedSince(at: Long, limit: Int): List<MessageEntity>

    /** Disappearing messages past their deadline, in bounded batches: O(k + log n) on the deadline index. */
    @Query(
        """
        SELECT * FROM message INDEXED BY index_message_disappear_deadline
        WHERE disappear_deadline IS NOT NULL AND disappear_deadline <= :now ORDER BY disappear_deadline LIMIT :limit
        """,
    )
    fun expired(now: Long, limit: Int): List<MessageEntity>

    /** The earliest disappearing deadline, for the sweeper's one timer: O(log n) on the deadline index. */
    @Query("SELECT MIN(disappear_deadline) FROM message WHERE disappear_deadline IS NOT NULL")
    fun nextDeadline(): Long?

    /** Removes a message and, by cascade, its reactions; its attachment is shredded by the caller first. */
    @Query("DELETE FROM message WHERE id = :id")
    fun remove(id: String): Int

    @Query("SELECT value FROM setting WHERE `key` = :key")
    fun setting(key: String): String?

    @Upsert
    fun putSetting(setting: SettingEntity)

    @Query("SELECT COUNT(*) FROM message")
    fun count(): Long

    /**
     * ADR-108 amendment (review L1): [item] is present (not removed) in the shared [collection], for the disappearing
     * sweep to note a pinned message it removes. O(log n) on the primary key.
     */
    @Query("SELECT EXISTS(SELECT 1 FROM shared_item WHERE collection = :collection AND item = :item AND deleted = 0)")
    fun sharedItemPresent(collection: String, item: String): Boolean
}

/** Reactions (one per person per message, DATA_MODEL.md): blocking, for the chat engine's single writer. */
@Dao
interface ReactionDao {
    @Query("DELETE FROM reaction WHERE message_id = :messageId")
    fun clear(messageId: String)

    @Query("SELECT * FROM reaction WHERE message_id = :messageId AND author = :author")
    fun find(messageId: String, author: Author): ReactionEntity?

    @Upsert
    fun put(reaction: ReactionEntity)

    @Query("DELETE FROM reaction WHERE message_id = :messageId AND author = :author")
    fun remove(messageId: String, author: Author)

    /** This phone's reactions changed after [at], oldest first (an empty emoji is a removal still to send). */
    @Query("SELECT * FROM reaction WHERE author = 'Me' AND time > :at ORDER BY time LIMIT :limit")
    fun mineSince(at: Long, limit: Int): List<ReactionEntity>
}

/** Ratchet records (ADR-064): blocking, called from the chat engine's single writer inside its transactions. */
@Dao
interface RatchetDao {
    @Query("SELECT record FROM ratchet_record WHERE kind = :kind AND id = :id")
    fun get(kind: Int, id: Int): ByteArray?

    @Upsert
    fun put(row: RatchetRecordEntity)

    @Query("DELETE FROM ratchet_record WHERE kind = :kind AND id = :id")
    fun delete(kind: Int, id: Int)

    @Query("SELECT id FROM ratchet_record WHERE kind = :kind ORDER BY id")
    fun ids(kind: Int): List<Int>

    @Query("DELETE FROM ratchet_record")
    fun clear()
}

/** A restored row's source once its file is held: by its message's direction (ADR-073 item 3); others keep theirs. */
private const val SETTLED_SOURCE = "CASE WHEN source = 'Restored' THEN (SELECT CASE m.direction " +
    "WHEN 'Outgoing' THEN 'Sent' ELSE 'Received' END FROM message m WHERE m.id = attachment.message_id) " +
    "ELSE source END"

/**
 * Attachment offers and transfers (M6, ADR-068): blocking, for the chat and transfer engines' single writers, inside
 * their transactions. Transfer state only moves forward: each update names the states it may leave.
 */
// One DAO for the attachment table's transfer queries: the engines' transactions need them together.
@Suppress("TooManyFunctions")
@Dao
interface TransferDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insert(attachment: AttachmentEntity)

    @Query("SELECT * FROM attachment WHERE id = :id")
    fun find(id: String): AttachmentEntity?

    /**
     * Accepted incoming items still to fetch, in the order PROTOCOL.md section 7 gives: stickers (tiny, shown inline),
     * voice notes, photos, videos, files, oldest first. A range on the transfer index, then a sort of the p waiting
     * items: O(p log p + log n).
     */
    @Query(
        """
        SELECT * FROM attachment INDEXED BY index_attachment_transfer
        WHERE transfer_state IN ('Pending', 'Transferring') AND source = 'Received' AND accepted = 1
        ORDER BY CASE kind WHEN 'Sticker' THEN 0 WHEN 'VoiceNote' THEN 1 WHEN 'Photo' THEN 2 WHEN 'Video' THEN 3
            ELSE 4 END, created_at, id
        LIMIT :limit
        """,
    )
    fun waitingIncoming(limit: Int): List<AttachmentEntity>

    /**
     * Accepted restored items still to fetch (ADR-073 item 7), newest first, after any live item: a backward range on
     * the restored index (schema 8), O(log n + limit). Accepted restored rows are only ever Pending or Transferring
     * (fetched rows settle, failed ones are unaccepted); the state test is a guard.
     */
    @Query(
        """
        SELECT * FROM attachment INDEXED BY index_attachment_restored
        WHERE source = 'Restored' AND accepted = 1 AND transfer_state IN ('Pending', 'Transferring')
        ORDER BY created_at DESC, id DESC
        LIMIT :limit
        """,
    )
    fun waitingRestored(limit: Int): List<AttachmentEntity>

    /**
     * Restored items given up while their partial file existed (ADR-073: Cancel, or past the horizon): the transfer
     * engine shreds each file and then clears its name. At most [limit]; O(log n + p) on the partial-file index, for
     * the p items that have a partial file (only those in transfer, plus the given-up ones not shredded yet).
     */
    @Query(
        """
        SELECT * FROM attachment INDEXED BY index_attachment_partial
        WHERE partial_file_name IS NOT NULL AND source = 'Restored' AND accepted = 0 AND transfer_state = 'Failed'
        LIMIT :limit
        """,
    )
    fun abandonedPartials(limit: Int): List<AttachmentEntity>

    /** The partial file of failed item [id] was shredded. */
    @Query("UPDATE attachment SET partial_file_name = NULL WHERE id = :id AND transfer_state = 'Failed'")
    fun clearPartial(id: String): Int

    /** The person accepted an offer (or it was accepted automatically). */
    @Query(
        """
        UPDATE attachment SET accepted = 1, failure_code = NULL
        WHERE id = :id AND source IN ('Received', 'Restored') AND transfer_state IN ('Pending', 'Transferring')
        """,
    )
    fun accept(id: String): Int

    /**
     * The partial file this incoming transfer appends to, with the transfer key now sealed under the vault key, in one
     * statement: whenever partial_file_name is set, transfer_key holds only the sealed form (ADR-069 point 9).
     */
    @Query(
        """
        UPDATE attachment SET partial_file_name = :name, transfer_key = :sealedKey, transfer_state = 'Transferring',
            failure_code = NULL
        WHERE id = :id AND source IN ('Received', 'Restored') AND transfer_state IN ('Pending', 'Transferring')
        """,
    )
    fun startIncoming(id: String, name: String, sealedKey: ByteArray): Int

    /** Progress, for the screen; the partial file itself is the record a resume reads. */
    @Query(
        """
        UPDATE attachment SET bytes_transferred = :bytes, transfer_state = 'Transferring'
        WHERE id = :id AND transfer_state IN ('Pending', 'Transferring')
        """,
    )
    fun progress(id: String, bytes: Long): Int

    /** Why an item waits (for example no space); it stays waiting and is tried again on the next session. */
    @Query(
        "UPDATE attachment SET failure_code = :code WHERE id = :id AND transfer_state IN ('Pending', 'Transferring')"
    )
    fun waiting(id: String, code: Int): Int

    /**
     * A received file is in the vault: the transfer key and the partial file's name are dropped in the same statement
     * (the caller shreds the partial file after this commits; a crash in between leaves an orphan the sweeper takes).
     * A restored item becomes Sent or Received by its message's direction (ADR-073 item 3).
     */
    @Query(
        """
        UPDATE attachment SET vault_file_name = :fileName, wrapped_file_key = :wrappedFileKey, transfer_key = NULL,
            partial_file_name = NULL, transfer_state = 'Complete', bytes_transferred = byte_size, failure_code = NULL,
            saved_to_vault = 1, source = $SETTLED_SOURCE
        WHERE id = :id AND source IN ('Received', 'Restored') AND transfer_state IN ('Pending', 'Transferring')
        """,
    )
    fun completeIncoming(id: String, fileName: String, wrappedFileKey: ByteArray): Int

    /**
     * A received sticker is in the sticker library (ADR-070): its file belongs to the sticker row, named by content
     * hash, so this row keeps no file; the transfer key and the partial file's name go as in [completeIncoming].
     */
    @Query(
        """
        UPDATE attachment SET transfer_key = NULL, partial_file_name = NULL, transfer_state = 'Complete',
            bytes_transferred = byte_size, failure_code = NULL, source = $SETTLED_SOURCE
        WHERE id = :id AND source IN ('Received', 'Restored') AND kind = 'Sticker'
            AND transfer_state IN ('Pending', 'Transferring')
        """,
    )
    fun completeSticker(id: String): Int

    /** The partner stored the file: this phone's copy of the transfer key is dropped. */
    @Query(
        """
        UPDATE attachment SET transfer_key = NULL, transfer_state = 'Complete', bytes_transferred = byte_size,
            failure_code = NULL
        WHERE id = :id AND source = 'Sent' AND transfer_state IN ('Pending', 'Transferring')
        """,
    )
    fun completeOutgoing(id: String): Int

    /**
     * A transfer that ended without the file: the transfer key and the partial file's name go in the same statement
     * (the caller shreds the partial file afterwards). A declined offer loses its thumbnail too (PROTOCOL.md section
     * 7).
     */
    @Query(
        """
        UPDATE attachment SET transfer_state = 'Failed', failure_code = :code, transfer_key = NULL,
            partial_file_name = NULL, accepted = 0,
            thumbnail = CASE WHEN :dropThumbnail THEN NULL ELSE thumbnail END
        WHERE id = :id AND transfer_state IN ('Pending', 'Transferring')
        """,
    )
    fun fail(id: String, code: Int, dropThumbnail: Boolean): Int
}
