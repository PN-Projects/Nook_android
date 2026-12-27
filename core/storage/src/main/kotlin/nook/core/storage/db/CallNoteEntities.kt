package nook.core.storage.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** Bounds of call notes (ADR-114; ENGINEERING_STANDARDS: nothing unbounded). */
object CallNoteLimits {
    /** Characters (Unicode code points) of one note. */
    const val MAX_CHARS = 2_000

    /** UTF-16 units of one note: [MAX_CHARS] code points of at most two units each. */
    const val MAX_UNITS = MAX_CHARS * 2

    /** Notes kept on this phone: the newest by creation; older ones go, with their chat lines. */
    const val MAX_NOTES = 200

    /** Chat lines written for finished notes in one pass (the rest wait for the next pass). */
    const val LINES_PER_PASS = 20

    /** Characters of a note identifier: 16 random bytes as lower-case hex. */
    const val ID_CHARS = 32
}

/**
 * A private note written during a call (ADR-114, schema 11): this phone only, never sent, never in history checks,
 * restore, buddy backup or export. [lineId] is the chat's local "Call note" line (an own System row with the body
 * [SystemLines.CALL_NOTE]) once the call ended; removing that line removes the note by cascade, so a chat line and its
 * note always go together. The body is personal: never logged, never in notifications; [toString] is redacted.
 */
@Entity(
    tableName = "call_note",
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["line_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        // One note per line, found by its line in O(log n) when the chat opens it.
        Index(value = ["line_id"], name = "index_call_note_line", unique = true),
        // The bound keeps the newest notes: ordered by creation without a sort of the table.
        Index(value = ["created_at", "id"], name = "index_call_note_created"),
    ],
)
data class CallNoteEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "updated_at") val updatedAt: Long,
    @ColumnInfo(name = "line_id") val lineId: String?,
    val body: String,
) {
    override fun toString(): String = "CallNoteEntity(redacted)"
}

/**
 * Call notes (ADR-114). Every query is by primary key, by the unique line index, or bounded by a limit; the prune is
 * O(k log k) for k ≤ [CallNoteLimits.MAX_NOTES] + 1 rows. Blocking: callers run them inside one transaction on the IO
 * dispatcher.
 */
@Dao
interface CallNoteDao {
    @Query("SELECT * FROM call_note WHERE id = :id")
    fun note(id: String): CallNoteEntity?

    /** The note behind a chat line, live: an edit or a deletion re-emits. Null when there is none. O(log n). */
    @Query("SELECT * FROM call_note WHERE line_id = :lineId")
    fun byLine(lineId: String): Flow<CallNoteEntity?>

    /** As [byLine], once, inside a transaction. */
    @Query("SELECT * FROM call_note WHERE line_id = :lineId")
    fun byLineNow(lineId: String): CallNoteEntity?

    /** Fails on a duplicate identifier (never overwrites a note). */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insert(note: CallNoteEntity)

    /** Rows changed: 0 when the note is gone. */
    @Query("UPDATE call_note SET body = :body, updated_at = :at WHERE id = :id")
    fun update(id: String, body: String, at: Long): Int

    @Query("SELECT COUNT(*) FROM call_note")
    fun count(): Int

    /**
     * The chat lines of every note older than the newest [keep] (removing a line removes its note by cascade). Only own
     * System rows with the call-note body are ever touched. O(k log k) for k notes.
     */
    @Query(
        """
        DELETE FROM message WHERE kind = 'System' AND direction = 'Outgoing' AND body = '${SystemLines.CALL_NOTE}'
        AND id IN (SELECT line_id FROM call_note WHERE line_id IS NOT NULL AND id NOT IN
            (SELECT id FROM call_note ORDER BY created_at DESC, id DESC LIMIT :keep))
        """,
    )
    fun deleteOldLines(keep: Int): Int

    /** Every note older than the newest [keep] (those without a line yet). O(k log k). */
    @Query(
        "DELETE FROM call_note WHERE id NOT IN " +
            "(SELECT id FROM call_note ORDER BY created_at DESC, id DESC LIMIT :keep)",
    )
    fun deleteOld(keep: Int): Int

    /** Notes whose call has no chat line yet, oldest first, at most [limit]. O(limit + log n). */
    @Query("SELECT id FROM call_note WHERE line_id IS NULL ORDER BY created_at, id LIMIT :limit")
    fun unlinked(limit: Int): List<String>

    /** Ties a note to its chat line once; 0 when it already has one or is gone. */
    @Query("UPDATE call_note SET line_id = :lineId WHERE id = :id AND line_id IS NULL")
    fun link(id: String, lineId: String): Int

    /** Removes a call-note line (its note goes by cascade). Nothing else in the chat can match. O(log n). */
    @Query(
        "DELETE FROM message WHERE id = :lineId AND kind = 'System' AND direction = 'Outgoing' " +
            "AND body = '${SystemLines.CALL_NOTE}'",
    )
    fun deleteLine(lineId: String): Int

    @Query("DELETE FROM call_note WHERE id = :id")
    fun delete(id: String): Int

    @Query("DELETE FROM call_note WHERE line_id = :lineId")
    fun deleteByLine(lineId: String): Int
}
