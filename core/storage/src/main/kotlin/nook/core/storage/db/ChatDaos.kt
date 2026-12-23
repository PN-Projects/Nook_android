package nook.core.storage.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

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

    @Query("SELECT * FROM message WHERE id = :id")
    fun find(id: String): MessageEntity?

    /**
     * Every message at or after the cursor, newest first, with both reactions and the replied-to message (primary-key
     * lookups). O(window + log n): the cursor bounds the window, never the history size.
     */
    @Query(
        """
        SELECT m.*, rm.emoji AS my_reaction, rp.emoji AS partner_reaction, r.body AS reply_body,
            r.direction AS reply_direction, r.deleted AS reply_deleted, r.capture_protected AS reply_capture_protected
        FROM message m
        LEFT JOIN reaction rm ON rm.message_id = m.id AND rm.author = 'Me'
        LEFT JOIN reaction rp ON rp.message_id = m.id AND rp.author = 'Partner'
        LEFT JOIN message r ON r.id = m.reply_to
        WHERE m.created_at > :afterCreated OR (m.created_at = :afterCreated AND m.id >= :afterId)
        ORDER BY m.created_at DESC, m.id DESC
        LIMIT :cap
        """,
    )
    fun window(afterCreated: Long, afterId: String, cap: Int): Flow<List<ChatRow>>

    /** The cursor of the message [offset] places from the newest: O(offset + log n), offset bounded by the window. */
    @Query("SELECT created_at, id FROM message ORDER BY created_at DESC, id DESC LIMIT 1 OFFSET :offset")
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

    /** "Waiting for partner" count (UX_SPEC.md section 3.6): O(q + log n). */
    @Query(
        """
        SELECT COUNT(*) FROM message INDEXED BY index_message_state_direction_id
        WHERE state IN ('Queued', 'Sending', 'Sent') AND direction = 'Outgoing' AND deleted = 0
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
            AND created_at >= :since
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
        WHERE state = 'Delivered' AND direction = 'Outgoing' AND id <= :upTo AND created_at >= :since
        """,
    )
    fun markReadUpTo(upTo: String, at: Long, since: Long): Int

    /** The sender's own edit; only a newer edit than the last one applies, and never to a deleted message. */
    @Query(
        """
        UPDATE message SET body = :body, edited = 1, edited_at = :at
        WHERE id = :id AND direction = :direction AND deleted = 0 AND (edited_at IS NULL OR edited_at < :at)
        """,
    )
    fun edit(id: String, direction: Direction, body: String, at: Long): Int

    /**
     * Delete for both (FR-CHAT-2): the body is erased, a tombstone row stays so the conversation keeps its shape.
     * [at] is kept as the change time, so the request is sent to the partner like an edit.
     */
    @Query(
        """
        UPDATE message SET body = NULL, deleted = 1, reply_to = NULL, edited_at = :at
        WHERE id = :id AND direction = :direction AND deleted = 0
        """,
    )
    fun deleteForBoth(id: String, direction: Direction, at: Long): Int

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
        WHERE direction = 'Incoming' AND deleted = 0
            AND (created_at > :afterCreated OR (created_at = :afterCreated AND id > :afterId))
        """,
    )
    fun unreadAfter(afterCreated: Long, afterId: String): Flow<Int>

    /** The newest incoming message of the current pairing (stored no earlier than [since]): O(log n) on its index. */
    @Query(
        """
        SELECT id FROM message INDEXED BY index_message_direction_created_id
        WHERE direction = 'Incoming' AND created_at >= :since
        ORDER BY created_at DESC, id DESC LIMIT 1
        """,
    )
    fun newestIncomingId(since: Long): String?

    /**
     * The largest own identifier (identifiers stay increasing across restarts and clock steps). One index seek per
     * message state, O(s log n) for the s states: a single MAX over direction alone scanned every outgoing row (225 ms
     * at 500,000 messages). Lists every [MessageState]; a new state must be added here.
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
        SELECT MAX(id) AS top FROM message INDEXED BY index_message_state_direction_id
        WHERE state = 'Delivered' AND direction = 'Outgoing'
        UNION ALL
        SELECT MAX(id) AS top FROM message INDEXED BY index_message_state_direction_id
        WHERE state = 'Read' AND direction = 'Outgoing'
        UNION ALL
        SELECT MAX(id) AS top FROM message INDEXED BY index_message_state_direction_id
        WHERE state = 'Failed' AND direction = 'Outgoing'
        )
        """,
    )
    fun newestOutgoingId(): String?

    @Query("SELECT value FROM setting WHERE `key` = :key")
    fun setting(key: String): String?

    @Upsert
    fun putSetting(setting: SettingEntity)

    @Query("SELECT COUNT(*) FROM message")
    fun count(): Long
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
