package nook.core.storage.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Upsert

/**
 * Partner-assisted restore state (HISTORY_AND_RESTORE.md section 3, ADR-072), kept in the setting table. Every key is
 * pairing-scoped: an unpairing deletes them all ([PAIRING_SCOPED]).
 */
object RestoreKeys {
    /** Source: the identity hash of the partner this phone approved a restore for. */
    const val SOURCE = "restore.source"

    /** Source: the oldest message identifier the requester acknowledged; the next page starts below it. */
    const val SOURCE_CURSOR = "restore.source_cursor"

    /** Source: messages the requester acknowledged so far, for Done. */
    const val SOURCE_SENT = "restore.source_sent"

    /** Source: chat's read position when the identities were swapped; restored read state is derived from it. */
    const val SOURCE_READ_MARKER = "restore.source_read_marker"

    /** Source: when the identities were swapped; the changes made since are sent again once the restore ends. */
    const val SOURCE_SWAPPED_AT = "restore.source_swapped_at"

    /** Either: a Cancel this phone owes the partner, sent when they are next linked (ADR-072 amendment item 19). */
    const val CANCEL_OWED = "restore.cancel_owed"

    /** Requester: the identity hash of the partner this phone expects a restore from. */
    const val REQUESTER = "restore.requester"

    /** Requester: how many messages the source said it will send, and how many arrived. */
    const val REQUESTER_TOTAL = "restore.requester_total"
    const val REQUESTER_DONE = "restore.requester_done"

    /**
     * Both: shared collections are not synced after a restore until shared restore exists (ADR-072 item 10): the
     * restored phone's counters would collide with its old operations.
     */
    const val SHARED_HOLD = "restore.shared_hold"

    val PAIRING_SCOPED = listOf(
        SOURCE,
        SOURCE_CURSOR,
        SOURCE_SENT,
        SOURCE_READ_MARKER,
        SOURCE_SWAPPED_AT,
        CANCEL_OWED,
        REQUESTER,
        REQUESTER_TOTAL,
        REQUESTER_DONE,
        SHARED_HOLD,
    )

    /** The restore's own state on either side, ended by Done or Cancel; the shared hold is released by part 2c. */
    val SESSION = PAIRING_SCOPED - SHARED_HOLD

    /**
     * Source: the mailbox must be crypto-shredded, because its keys were agreed with the lost phone (ADR-072
     * amendment item 15). Not pairing-scoped: an unpairing wipes the mailbox anyway, and the debt must outlive any
     * reset until the wipe is done.
     */
    const val MAILBOX_WIPE_OWED = "restore.mailbox_wipe_owed"
}

/** Stable codes stored as a System message's body; the chat screen shows each in the reader's language. */
object SystemLines {
    /** Source: "Safety code changed: your partner restored their history" (permanent, ADR-072 item 4). */
    const val RESTORE_IDENTITY_CHANGED = "restore.identity_changed"

    /** Both: "History restored". */
    const val RESTORE_DONE = "restore.done"

    /** Both: "Restore cancelled". */
    const val RESTORE_CANCELLED = "restore.cancelled"
}

/** The current pairing epoch, as SQL (ADR-071 item 2): 0 until the first unpairing. */
private const val RESTORE_EPOCH =
    "COALESCE((SELECT CAST(value AS INTEGER) FROM setting WHERE `key` = '${HistoryKeys.PAIRING_EPOCH}'), 0)"

/**
 * Messages a restore sends (ADR-072 item 9): of the current pairing only, text, not deleted (for both, or hidden on
 * this phone), not view-once, not disappearing, no attachment; own messages only once the partner acknowledged them
 * (a queued one reaches the new phone through the outbox).
 */
internal const val RESTORABLE = "+pairing_epoch = $RESTORE_EPOCH AND +kind = 'Text' AND +deleted = 0 " +
    "AND +view_once = 0 AND +disappear_after_seconds IS NULL AND +attachment_id IS NULL AND +body IS NOT NULL " +
    "AND (+direction = 'Incoming' OR +state IN ('Delivered', 'Read'))"

/** One message as the source reads it for a restore page. Bodies are content: never printed. */
data class RestoreRow(
    val id: String,
    val direction: Direction,
    val state: MessageState,
    val body: String,
    @ColumnInfo(name = "reply_to") val replyTo: String?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "read_at") val readAt: Long?,
    val edited: Boolean,
    @ColumnInfo(name = "edited_at") val editedAt: Long?,
    @ColumnInfo(name = "capture_protected") val captureProtected: Boolean,
) {
    override fun toString(): String = "RestoreRow($direction, $state)"
}

/** Restore reads and writes; every call runs inside one transaction of the restore store. */
@Dao
interface RestoreDao {
    @Query("SELECT value FROM setting WHERE `key` = :key")
    fun setting(key: String): String?

    @Upsert
    fun putSetting(setting: SettingEntity)

    @Query("DELETE FROM setting WHERE `key` IN (:keys)")
    fun deleteSettings(keys: List<String>)

    /** The Verified partner's identity hash, or null. */
    @Query("SELECT identity_hash FROM partner WHERE id = 1 AND verification_state = 'Verified'")
    fun verifiedPartner(): String?

    /** When this phone paired with its Verified partner; restored history must predate it. */
    @Query("SELECT paired_at FROM partner WHERE id = 1 AND verification_state = 'Verified'")
    fun partnerPairedAt(): Long?

    /** How many messages a restore will send. O(n), once per restore session. */
    @Query("SELECT COUNT(*) FROM message WHERE $RESTORABLE")
    fun restorableCount(): Long

    /**
     * The next rows, newest first, below [before]: a primary-key range read backwards, O(k + s + log n) for k rows
     * returned and s rows skipped as not restorable.
     */
    @Query(
        "SELECT id, direction, state, body, reply_to, created_at, read_at, edited, edited_at, capture_protected " +
            "FROM message WHERE id < :before AND $RESTORABLE ORDER BY id DESC LIMIT :limit",
    )
    fun restorable(before: String, limit: Int): List<RestoreRow>

    /** Imports restored messages; one already here (same identifier) is kept as it is, so a page applies once. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun importMessages(rows: List<MessageEntity>): List<Long>

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertMessage(row: MessageEntity)
}

/** Above every identifier (Crockford base32 is digits and upper-case letters): the first page starts here. */
const val RESTORE_NEWEST = "~"
