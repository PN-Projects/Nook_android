package nook.core.storage.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/**
 * A message this person starred (ADR-108, schema 10): kept on this phone only and never sent. The row names the
 * message and holds nothing of it; removing the message removes the star by cascade, so a disappearing or shredded
 * message never leaves a star behind. Bounded by the caller (at most 1,000 rows, ADR-108 item 6).
 */
@Entity(
    tableName = "starred_message",
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["message_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class StarredMessageEntity(
    @PrimaryKey @ColumnInfo(name = "message_id") val messageId: String,
    @ColumnInfo(name = "starred_at") val starredAt: Long,
)

/**
 * What a pin or a star needs to know about its message (ADR-108): enough to decide whether a preview may show, never
 * the attachment or its keys. Bodies never appear in string conversion.
 */
data class MarkedMessage(
    val id: String,
    val direction: Direction,
    val kind: MessageKind,
    val body: String?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    val deleted: Boolean,
    @ColumnInfo(name = "capture_protected") val captureProtected: Boolean,
    @ColumnInfo(name = "view_once") val viewOnce: Boolean,
    @ColumnInfo(name = "disappear_after_seconds") val disappearAfterSeconds: Int?,
    val archived: Boolean,
    /**
     * The message belongs to the current pairing (OF_THIS_PAIRING, with the pairing time of the partner row): never
     * one kept from an earlier partner, whose identifier would tell the partner when it was written (ADR-108 item 5).
     */
    @ColumnInfo(name = "this_pairing") val thisPairing: Boolean,
) {
    override fun toString(): String = "MarkedMessage($kind, redacted)"
}

/** One row of the Starred page: the message and when it was starred. */
data class StarredRow(
    @Embedded val message: MarkedMessage,
    @ColumnInfo(name = "starred_at") val starredAt: Long,
) {
    override fun toString(): String = "StarredRow(redacted)"
}

/** The columns [MarkedMessage] reads, for the message table aliased as m. */
private const val MARKED_COLUMNS = "m.id, m.direction, m.kind, m.body, m.created_at, m.deleted, m.capture_protected, " +
    "m.view_once, m.disappear_after_seconds, m.archived, $M_OF_THIS_PAIRING AS this_pairing"

/**
 * Pins and stars over the message table (ADR-108). Every read is by primary key or bounded by a limit: O(k log n) for
 * k identifiers, never the history size.
 */
@Dao
interface MarkDao {
    /** The messages behind up to a few dozen pins, live: an edit or a deletion re-emits. O(k log n). */
    @Query("SELECT $MARKED_COLUMNS FROM message m WHERE m.id IN (:ids)")
    fun messages(ids: List<String>): Flow<List<MarkedMessage>>

    /** As [messages], once, for a transaction. O(k log n). */
    @Query("SELECT $MARKED_COLUMNS FROM message m WHERE m.id IN (:ids)")
    fun messagesNow(ids: List<String>): List<MarkedMessage>

    @Query("SELECT COUNT(*) FROM starred_message")
    fun starCount(): Int

    @Query("SELECT EXISTS(SELECT 1 FROM starred_message WHERE message_id = :id)")
    fun isStarred(id: String): Boolean

    /** -1 when the message is starred already. O(log n). */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun star(star: StarredMessageEntity): Long

    @Query("DELETE FROM starred_message WHERE message_id IN (:ids)")
    fun unstar(ids: List<String>): Int

    /** A setting, live (ADR-108 amendment: the pins still to forget). O(1) per emission. */
    @Query("SELECT value FROM setting WHERE `key` = :key")
    fun settingFlow(key: String): Flow<String?>

    @Query("SELECT value FROM setting WHERE `key` = :key")
    fun setting(key: String): String?

    @Upsert
    fun putSetting(setting: SettingEntity)

    @Query("DELETE FROM setting WHERE `key` = :key")
    fun deleteSetting(key: String): Int

    /** The starred identifiers, at most [limit], for the action card's Star or Unstar. O(limit). */
    @Query("SELECT message_id FROM starred_message LIMIT :limit")
    fun starredIds(limit: Int): Flow<List<String>>

    /**
     * The Starred page: starred messages of this pairing not deleted, newest message first. O(s log s) for s stars (at
     * most 1,000): a sort of the bounded star table joined by primary key, never a scan of the history. An unpairing
     * deletes every star; the pairing filter keeps an earlier partner's message from ever being listed under the
     * current partner's name (ADR-108 item 9 amendment, review L5).
     */
    @Query(
        """
        SELECT $MARKED_COLUMNS, s.starred_at FROM starred_message s
        JOIN message m ON m.id = s.message_id
        WHERE m.deleted = 0 AND $M_OF_THIS_PAIRING
        ORDER BY m.created_at DESC, m.id DESC
        LIMIT :limit
        """,
    )
    fun starred(limit: Int): Flow<List<StarredRow>>

    /**
     * How many messages of the chat window come after [id] (created later, or at the same time with a larger
     * identifier), counting at most [cap]: the window size that shows it. Null when the message is not in the live
     * chat. O(min(k, cap) + log n) on the window's index.
     */
    @Query(
        """
        SELECT CASE WHEN EXISTS(SELECT 1 FROM message WHERE id = :id AND archived = 0)
        THEN (SELECT COUNT(*) FROM (SELECT 1 FROM message m INDEXED BY index_message_archived_created_id
            WHERE m.archived = 0 AND (m.created_at > (SELECT created_at FROM message WHERE id = :id)
            OR (m.created_at = (SELECT created_at FROM message WHERE id = :id) AND m.id > :id)) LIMIT :cap))
        ELSE NULL END
        """,
    )
    suspend fun newerThan(id: String, cap: Int): Int?
}
