package nook.core.storage.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

/**
 * The digest of one UTC day of covered messages (HISTORY_AND_RESTORE.md section 2.3, ADR-071): how many there are and
 * the XOR of their item hashes. A cache: any write to a message of the day drops the row (see [HISTORY_TRIGGERS]), and
 * a missing row is computed again from the messages. Empty days are stored too, so a range is known complete.
 */
@Entity(tableName = "history_day")
data class HistoryDayEntity(
    @PrimaryKey val day: Int,
    val count: Long,
    val hash: ByteArray,
) {
    override fun equals(other: Any?): Boolean =
        other is HistoryDayEntity && other.day == day && other.count == count && other.hash.contentEquals(hash)

    override fun hashCode(): Int = (31 * day + count.hashCode()) * 31 + hash.contentHashCode()
}

/**
 * The first seven characters of a message identifier written since the day digests were last brought up to date:
 * 33 bits of its time, about 33 seconds. Filled by [HISTORY_TRIGGERS] on every insert, delete and covering change, so
 * no write path can forget it; emptied as the digests catch up.
 */
@Entity(tableName = "history_dirty")
data class HistoryDirtyEntity(@PrimaryKey val prefix: String)

/** A covered message's identifier, who wrote it, and when the partner acknowledged it (own messages). */
data class HistoryIdRow(
    val id: String,
    val direction: Direction,
    @ColumnInfo(name = "delivered_at") val deliveredAt: Long? = null,
)

/** The pairing epoch (ADR-071): a counter in the setting table, advanced by every unpairing, read by SQL only. */
object HistoryKeys {
    const val PAIRING_EPOCH = "history.pairing_epoch"

    /**
     * The highest message rowid when the history migration ran: rows at or below it were kept from before pairing
     * epochs existed, so which pairing they belong to is not known for certain. They are compared, never repaired.
     */
    const val LEGACY_ROWID = "history.legacy_rowid"
}

/** Rows a repair may touch: written after pairing epochs existed (see [HistoryKeys.LEGACY_ROWID]). */
internal const val NOT_LEGACY =
    "rowid > COALESCE((SELECT CAST(value AS INTEGER) FROM setting WHERE `key` = '${HistoryKeys.LEGACY_ROWID}'), 0)"

/** The current pairing epoch, as SQL: 0 until the first unpairing. */
internal const val CURRENT_EPOCH =
    "COALESCE((SELECT CAST(value AS INTEGER) FROM setting WHERE `key` = '${HistoryKeys.PAIRING_EPOCH}'), 0)"

/** What repair needs to know about one of this phone's messages. */
data class HistoryMessageRow(
    val id: String,
    val direction: Direction,
    val kind: MessageKind,
    val state: MessageState,
    val deleted: Boolean,
    @ColumnInfo(name = "attachment_id") val attachmentId: String?,
)

/**
 * A sent attachment that repair may offer again: it needs its encrypted file still on this phone, in the vault, or
 * for a sticker in the sticker library ([vaultFileName] is then the library's file).
 */
data class HistoryAttachmentRow(
    val id: String,
    val kind: MessageKind,
    @ColumnInfo(name = "vault_file_name") val vaultFileName: String?,
)

/** At most this many dirty marks are kept; past it, every cached day is dropped instead (all are recomputed). */
const val HISTORY_MAX_DIRTY = 4096

/**
 * An upper bound on the dirty marks, O(log n): marks get increasing rowids and are only ever deleted, so the span of
 * rowids bounds their count (exact until the table empties out of order, never below it).
 */
const val HISTORY_DIRTY_BOUND = "(SELECT COALESCE(MAX(rowid) - MIN(rowid) + 1, 0) FROM `history_dirty`)"

/**
 * Marks [row]'s prefix dirty, bounded: while [HISTORY_MAX_DIRTY] marks may wait (checks cannot run, for example with
 * a partner whose app has none), the whole day cache is dropped instead, which no mark is then needed for. O(log n).
 */
private fun markDirty(row: String) =
    "DELETE FROM `history_day` WHERE $HISTORY_DIRTY_BOUND >= $HISTORY_MAX_DIRTY; " +
        // Never a conflict to resolve: an outer statement's conflict policy would override a trigger's OR IGNORE.
        "INSERT INTO `history_dirty` (`prefix`) SELECT substr($row.`id`, 1, 7) " +
        "WHERE $HISTORY_DIRTY_BOUND < $HISTORY_MAX_DIRTY AND NOT EXISTS " +
        "(SELECT 1 FROM `history_dirty` WHERE `prefix` = substr($row.`id`, 1, 7));"

/**
 * The message triggers (ADR-071), dropped and created again on every open (and by the migration), so a changed
 * definition always takes effect and every database, migrated or fresh, has them:
 * - a new message is stamped with the current pairing epoch, whatever code inserted it;
 * - every insert, delete and covering change marks its identifier's prefix dirty. A covering change is any column the
 *   digest's membership reads that can change (state, kind, view_once, disappear_after_seconds).
 */
val HISTORY_TRIGGERS = listOf(
    "DROP TRIGGER IF EXISTS `history_epoch_insert`",
    "CREATE TRIGGER `history_epoch_insert` AFTER INSERT ON `message` BEGIN " +
        "UPDATE `message` SET `pairing_epoch` = $CURRENT_EPOCH WHERE `id` = NEW.`id`; END",
    "DROP TRIGGER IF EXISTS `history_dirty_insert`",
    "CREATE TRIGGER `history_dirty_insert` AFTER INSERT ON `message` BEGIN ${markDirty("NEW")} END",
    "DROP TRIGGER IF EXISTS `history_dirty_delete`",
    "CREATE TRIGGER `history_dirty_delete` AFTER DELETE ON `message` BEGIN ${markDirty("OLD")} END",
    "DROP TRIGGER IF EXISTS `history_dirty_update`",
    // pairing_epoch is set only by the insert trigger, whose own mark already covers it.
    "CREATE TRIGGER `history_dirty_update` AFTER UPDATE OF `state`, `kind`, `view_once`, " +
        "`disappear_after_seconds` ON `message` BEGIN ${markDirty("NEW")} END",
)

/**
 * Covered messages (ADR-071): of the current pairing epoch only (stamped by this phone, never by a clock), not system
 * lines, view-once or disappearing messages; own messages only once the partner acknowledged them (Delivered or
 * Read). Deleted messages stay covered: a tombstone is held, so a partner's "Delete" is never taken for a loss and
 * its content is never sent again. Mirrored by both phones, so their digests agree. The unary + keeps every term off
 * the secondary indexes, so the read is always a primary-key range (HistoryDaoTest checks the plan).
 */
internal const val HISTORY_COVERED = "+pairing_epoch = $CURRENT_EPOCH AND +kind != 'System' AND +view_once = 0 " +
    "AND +disappear_after_seconds IS NULL AND (+direction = 'Incoming' OR +state IN ('Delivered', 'Read'))"

/** The covered read, one statement for the DAO and the query-plan test. */
internal const val HISTORY_COVERED_SELECT = "SELECT id, direction, delivered_at FROM message WHERE id >= :from " +
    "AND id > :after AND id < :before AND $HISTORY_COVERED ORDER BY id LIMIT :limit"

@Dao
interface HistoryDao {
    @Query("SELECT prefix FROM history_dirty ORDER BY prefix LIMIT :limit")
    fun dirty(limit: Int): List<String>

    /** An upper bound on the waiting dirty marks, O(log n). At [HISTORY_MAX_DIRTY], writes drop days unmarked. */
    @Query("SELECT $HISTORY_DIRTY_BOUND")
    fun dirtyBound(): Int

    @Query("DELETE FROM history_dirty WHERE prefix IN (:prefixes)")
    fun clearDirty(prefixes: List<String>)

    @Query("DELETE FROM history_day WHERE day IN (:days)")
    fun forgetDays(days: List<Int>)

    @Query("SELECT * FROM history_day WHERE day BETWEEN :from AND :to ORDER BY day")
    fun days(from: Int, to: Int): List<HistoryDayEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    fun putDays(rows: List<HistoryDayEntity>)

    /**
     * Covered messages with identifiers from [from] (inclusive) and after [after], before [before], in order: a
     * primary-key range read, O(limit + log n).
     */
    @Query(HISTORY_COVERED_SELECT)
    fun covered(from: String, after: String, before: String, limit: Int): List<HistoryIdRow>

    @Query(
        "SELECT id, direction, kind, state, deleted, attachment_id FROM message WHERE id IN (:ids)",
    )
    fun messages(ids: List<String>): List<HistoryMessageRow>

    /** A sticker's file is the library's (ADR-070): it is servable only while the library still holds it. */
    @Query(
        "SELECT a.id, a.kind, CASE WHEN a.kind = 'Sticker' THEN s.vault_file_name ELSE a.vault_file_name END " +
            "AS vault_file_name FROM attachment a " +
            "LEFT JOIN sticker s ON a.kind = 'Sticker' AND s.hash = a.content_hash " +
            "WHERE a.id IN (:ids) AND a.source = 'Sent'",
    )
    fun sentAttachments(ids: List<String>): List<HistoryAttachmentRow>

    /**
     * Own messages the partner does not hold go back in the outbox. The whole covered rule is checked again here, in
     * the repair's own transaction, and never a deleted one: a deletion is never undone by repair. O(k log n).
     */
    @Query(
        "UPDATE message SET state = 'Queued', retry_count = 0, next_attempt_at = :now, sent_at = NULL, " +
            "delivered_at = NULL, read_at = NULL WHERE id IN (:ids) AND direction = 'Outgoing' AND deleted = 0 " +
            "AND $HISTORY_COVERED AND $NOT_LEGACY",
    )
    fun requeue(ids: List<String>, now: Long): Int

    /**
     * An attachment offered again, under a fresh transfer key (the old one was dropped after Done, ADR-069): only
     * while its own message was just put back in the outbox by [requeue], so no key is minted for nothing.
     */
    @Query(
        "UPDATE attachment SET transfer_state = 'Pending', transfer_key = :key, bytes_transferred = 0, " +
            "failure_code = NULL WHERE id = :id AND source = 'Sent' AND EXISTS (SELECT 1 FROM message m " +
            "WHERE m.attachment_id = attachment.id AND m.direction = 'Outgoing' AND m.state = 'Queued' " +
            "AND m.deleted = 0)",
    )
    fun reoffer(id: String, key: ByteArray): Int

    /**
     * Own messages of this pairing the partner holds although no Delivered came back: delivered means stored
     * (FR-HIST-1). A deleted one too (its receipt was lost before the deletion): only the state changes, never the
     * deletion. A Failed message stays failed (its failure may be this phone's own refusal), and nothing a check
     * never covers changes.
     */
    @Query(
        "UPDATE message SET state = 'Delivered', delivered_at = :now, failure_code = NULL WHERE id IN (:ids) " +
            "AND direction = 'Outgoing' AND state IN ('Queued', 'Sending', 'Sent') " +
            "AND pairing_epoch = $CURRENT_EPOCH AND kind != 'System' AND view_once = 0 " +
            "AND disappear_after_seconds IS NULL AND $NOT_LEGACY",
    )
    fun markHeld(ids: List<String>, now: Long): Int
}
