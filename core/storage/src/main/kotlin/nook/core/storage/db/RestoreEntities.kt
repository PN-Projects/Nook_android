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

    /** Requester: the attachments and stickers the source described, and their total size (ADR-073 MediaPlan). */
    const val REQUESTER_MEDIA_ITEMS = "restore.requester_media_items"
    const val REQUESTER_MEDIA_BYTES = "restore.requester_media_bytes"

    /**
     * Source: the restore secret every restored item's transfer key derives from, sealed under the vault key and bound
     * to [MEDIA_PARTNER] (ADR-073 item 2); deleting it destroys every restore key.
     */
    const val MEDIA_SECRET = "restore.media_secret"

    /** Source: the partner the media grant serves, and when it ends (epoch milliseconds, ADR-073 item 6). */
    const val MEDIA_PARTNER = "restore.media_partner"
    const val MEDIA_UNTIL = "restore.media_until"

    /**
     * Source: the fixed scope of the restore the grant serves (ADR-103 amendment, security re-review L-5): a file
     * outside it is refused. Kept with the grant, which outlives the text restore's own settings.
     */
    const val MEDIA_SCOPE = "restore.media_scope"

    /** Requester: restored files are still to fetch or give up; MediaDone goes once none is (ADR-073 item 6). */
    const val MEDIA_PENDING = "restore.media_pending"

    /**
     * Requester: after this time (epoch milliseconds) the source's grant has ended too, so restored files nobody chose
     * are given up (ADR-073 item 6). Set by the first MediaPlan.
     */
    const val REQUESTER_MEDIA_UNTIL = "restore.requester_media_until"

    /** Requester: the sessions MediaDone was sent in; it goes in a few, since one may be lost (protocol review M3). */
    const val MEDIA_DONE_SENT = "restore.media_done_sent"

    /**
     * Source: the swap time of the restore whose grant ended (MediaDone, Stop, Cancel, expiry). A grant is never
     * opened again for that restore, only for a new one (protocol review M1).
     */
    const val MEDIA_ENDED = "restore.media_ended"

    /**
     * Both: shared collections are not synced after a restore until shared restore exists (ADR-072 item 10): the
     * restored phone's counters would collide with its old operations. Any value means held; the value names this
     * phone's role in the restore that set it ([HOLD_SOURCE], [HOLD_REQUESTER]) and outlives that restore's session,
     * so a hold kept after it still says whose it is (ADR-103 amendment C8). "1", written by builds before, names no
     * role.
     */
    const val SHARED_HOLD = "restore.shared_hold"
    const val HOLD_SOURCE = "source"
    const val HOLD_REQUESTER = "requester"

    /**
     * Source: where the export of shared collections stands, acknowledged (ADR-103); "end" once every collection was
     * acknowledged. Opaque to everything but core:shared.
     */
    const val SOURCE_SHARED_CURSOR = "restore.source_shared_cursor"

    /** Source: what the person chose to give (ADR-103, section 3 step 5), kept with the cursor so a resume keeps it. */
    const val SOURCE_SCOPE = "restore.source_scope"

    /**
     * Source: the transfer starts at this time (epoch milliseconds), the security delay (FR-HIST-6, ADR-103). Stored
     * when the restore is first seen, so a process death keeps the deadline; Cancel works throughout.
     */
    const val SOURCE_START_AT = "restore.source_start_at"

    /**
     * Source: the security delay as real time waited, `need,waited,boot,wall` in milliseconds (ADR-103 amendment):
     * counted on the boot clock and never faster than the wall clock, so moving the clock forward or a reboot never
     * shortens it. The transfer starts only once both this and [SOURCE_START_AT] have passed.
     */
    const val SOURCE_WAIT = "restore.source_wait"

    /**
     * Source: the scope is fixed (ADR-103 amendment). Written in the transaction before the first message of the first
     * round goes, so a scope never changes once anything was sent; a resume keeps it.
     */
    const val SOURCE_SCOPE_LOCKED = "restore.source_scope_locked"

    /** Requester: how many collections the source gives, the tie-break rank it named, and SharedDone arrived. */
    const val REQUESTER_SHARED_TOTAL = "restore.requester_shared_total"
    const val REQUESTER_SHARED_RANK = "restore.requester_shared_rank"
    const val REQUESTER_SHARED_DONE = "restore.requester_shared_done"

    /** Requester: collections imported so far (headers), for progress. */
    const val REQUESTER_SHARED_RECEIVED = "restore.requester_shared_received"

    /** Requester: what the source chose to give, as it said (ADR-103). */
    const val REQUESTER_SCOPE = "restore.requester_scope"

    /**
     * Requester: some shared record could not be stored (a bound, or a record of a collection it never started), so
     * the shared hold stays: nothing is lost, and nothing half-restored is synced (ADR-103).
     */
    const val SHARED_INCOMPLETE = "restore.shared_incomplete"

    /**
     * Requester whose restore was cancelled: its owner-written shared collections must still be dropped (ADR-103
     * amendment C7), because storage refused when the cancel ran. Outlives the session it ended; cleared once dropped.
     */
    const val SHARED_KEEP_OWED = "restore.shared_keep_owed"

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
        REQUESTER_MEDIA_ITEMS,
        REQUESTER_MEDIA_BYTES,
        MEDIA_SECRET,
        MEDIA_PARTNER,
        MEDIA_UNTIL,
        MEDIA_SCOPE,
        MEDIA_PENDING,
        REQUESTER_MEDIA_UNTIL,
        MEDIA_DONE_SENT,
        MEDIA_ENDED,
        SHARED_HOLD,
        SOURCE_SHARED_CURSOR,
        SOURCE_SCOPE,
        SOURCE_START_AT,
        SOURCE_WAIT,
        SOURCE_SCOPE_LOCKED,
        REQUESTER_SHARED_TOTAL,
        REQUESTER_SHARED_RANK,
        REQUESTER_SHARED_DONE,
        REQUESTER_SHARED_RECEIVED,
        REQUESTER_SCOPE,
        SHARED_INCOMPLETE,
        SHARED_KEEP_OWED,
    )

    /** Source: the media grant (ADR-073 item 6); it outlives the text restore and ends on its own terms. */
    val MEDIA = listOf(MEDIA_SECRET, MEDIA_PARTNER, MEDIA_UNTIL, MEDIA_SCOPE, MEDIA_ENDED)

    /** Requester: the restored files still owed a MediaDone; they outlive the text restore too. */
    val REQUESTER_MEDIA =
        listOf(MEDIA_PENDING, REQUESTER_MEDIA_ITEMS, REQUESTER_MEDIA_BYTES, REQUESTER_MEDIA_UNTIL, MEDIA_DONE_SENT)

    /**
     * The restore's own state on either side, ended by Done or Cancel; the shared hold is released only after a
     * completed collection phase (ADR-103), and the media state ends by MediaDone, Cancel or expiry.
     */
    val SESSION = PAIRING_SCOPED - SHARED_HOLD - SHARED_KEEP_OWED - MEDIA.toSet() - REQUESTER_MEDIA.toSet()

    /**
     * Source: the mailbox must be crypto-shredded, because its keys were agreed with the lost phone (ADR-072
     * amendment item 15). Not pairing-scoped: an unpairing wipes the mailbox anyway, and the debt must outlive any
     * reset until the wipe is done.
     */
    const val MAILBOX_WIPE_OWED = "restore.mailbox_wipe_owed"

    /**
     * This person's choice in Settings: how long a restore this phone gives waits after the approval before it starts
     * (FR-HIST-6, ADR-103). Not pairing-scoped: it is a preference of the phone, not state of a pairing.
     */
    const val DELAY = "restore.delay"

    /**
     * A shorter delay chosen in Settings, and the wait before it counts (`need,waited,boot,wall`, ADR-103 amendment): a
     * decrease takes effect only after the delay chosen before it has passed, so whoever can start a restore cannot
     * switch the delay off first. Not pairing-scoped, as [DELAY].
     */
    const val DELAY_PENDING = "restore.delay_pending"
    const val DELAY_PENDING_WAIT = "restore.delay_pending_wait"
}

/** Stable codes stored as a System message's body; the chat screen shows each in the reader's language. */
object SystemLines {
    /** Source: "Safety code changed: your partner restored their history" (permanent, ADR-072 item 4). */
    const val RESTORE_IDENTITY_CHANGED = "restore.identity_changed"

    /** Both: "History restored". */
    const val RESTORE_DONE = "restore.done"

    /** Both: "Restore cancelled". */
    const val RESTORE_CANCELLED = "restore.cancelled"

    /**
     * ADR-101 (FR-MEDIA-11): a phone noticed a screenshot of Nook. Unlike the restore lines it travels: an own row is
     * queued for the partner as chat type 15 and the partner stores it as an incoming row with the same id. The
     * direction says whose phone noticed it. Never covered by history checks or restore (kind System).
     */
    const val CAPTURE_SCREENSHOT = "capture.screenshot"

    /** ADR-101: as [CAPTURE_SCREENSHOT], for a screen recording that showed Nook. */
    const val CAPTURE_RECORDING = "capture.recording"

    /**
     * ADR-108: "You pinned a message". Local only, like the restore lines: written by this phone as an own Delivered
     * row, never sent, and shown only on an own row. It never names or quotes the message.
     */
    const val PIN_MINE = "pin.mine"

    /** ADR-108: "[Partner] pinned a message", written by this phone when the partner's pin arrives; local only. */
    const val PIN_PARTNER = "pin.partner"

    /**
     * ADR-106 (LOCATION_SHARING.md section 10): live location lines, written by this phone only as own rows and never
     * sent; they carry no coordinate, no place and no duration. Started and ended name this phone's own share.
     */
    const val LOCATION_STARTED = "location.started"
    const val LOCATION_ENDED = "location.ended"

    /** ADR-106: the partner's share started or ended, as this phone saw it. */
    const val LOCATION_PARTNER_STARTED = "location.partnerStarted"
    const val LOCATION_PARTNER_ENDED = "location.partnerEnded"

    /** ADR-106: a one-time snapshot ("Share once") sent by this phone, or received from the partner. */
    const val LOCATION_SENT_ONCE = "location.sentOnce"
    const val LOCATION_PARTNER_ONCE = "location.partnerOnce"

    /** ADR-106: this phone asked for the partner's location, or the partner asked for this phone's. */
    const val LOCATION_ASKED = "location.asked"
    const val LOCATION_PARTNER_ASKED = "location.partnerAsked"

    /**
     * ADR-114: "You made a note during this call". Local only, like the pin lines: written by this phone as an own
     * Delivered row once a call with a note ended, never sent, shown only on an own row. It opens the note (call_note,
     * linked by the line's id); it never shows or quotes the note's text.
     */
    const val CALL_NOTE = "call.note"
}

/** The current pairing epoch, as SQL (ADR-071 item 2): 0 until the first unpairing. */
private const val RESTORE_EPOCH =
    "COALESCE((SELECT CAST(value AS INTEGER) FROM setting WHERE `key` = '${HistoryKeys.PAIRING_EPOCH}'), 0)"

/**
 * Messages a restore sends (ADR-072 item 9, ADR-073 item 8): of the current pairing only, not deleted (for both, or
 * hidden on this phone), not view-once, not disappearing; text with a body and no attachment, or, when [:media] (the
 * partner announced restored media), an attachment or sticker; own messages only once the partner acknowledged them
 * (a queued one reaches the new phone through the outbox).
 */
internal const val RESTORABLE = "+pairing_epoch = $RESTORE_EPOCH AND +deleted = 0 " +
    "AND +view_once = 0 AND +disappear_after_seconds IS NULL " +
    "AND (+direction = 'Incoming' OR +state IN ('Delivered', 'Read')) " +
    "AND ((+kind = 'Text' AND +attachment_id IS NULL AND +body IS NOT NULL) OR (:media " +
    "AND +kind IN ('Photo', 'Video', 'VoiceNote', 'File', 'Sticker') AND +attachment_id IS NOT NULL))"

/** [RESTORABLE] for the message table aliased as m, in joins. */
internal const val RESTORABLE_M = "+m.pairing_epoch = $RESTORE_EPOCH AND +m.deleted = 0 " +
    "AND +m.view_once = 0 AND +m.disappear_after_seconds IS NULL " +
    "AND (+m.direction = 'Incoming' OR +m.state IN ('Delivered', 'Read')) " +
    "AND ((+m.kind = 'Text' AND +m.attachment_id IS NULL AND +m.body IS NOT NULL) OR (:media " +
    "AND +m.kind IN ('Photo', 'Video', 'VoiceNote', 'File', 'Sticker') AND +m.attachment_id IS NOT NULL))"

/**
 * One message as the source reads it for a restore page, with its attachment's and sticker's fields for the media
 * kinds (ADR-073). [attachmentHeld]: this phone holds the attachment's file; [liveKey]: an own item's transfer key
 * still waiting for the partner; [stickerHeld]: the sticker library holds the sticker's file. Bodies, thumbnails,
 * names and keys are content or secrets: never printed.
 */
data class RestoreRow(
    val id: String,
    val direction: Direction,
    val state: MessageState,
    val kind: MessageKind = MessageKind.Text,
    val body: String?,
    @ColumnInfo(name = "reply_to") val replyTo: String?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "read_at") val readAt: Long?,
    val edited: Boolean,
    @ColumnInfo(name = "edited_at") val editedAt: Long?,
    @ColumnInfo(name = "capture_protected") val captureProtected: Boolean,
    @ColumnInfo(name = "a_size") val attachmentSize: Long? = null,
    @ColumnInfo(name = "a_type") val mediaType: String? = null,
    @ColumnInfo(name = "a_hash") val contentHash: ByteArray? = null,
    @ColumnInfo(name = "a_width") val width: Int? = null,
    @ColumnInfo(name = "a_height") val height: Int? = null,
    @ColumnInfo(name = "a_duration") val durationMs: Long? = null,
    @ColumnInfo(name = "a_thumbnail") val thumbnail: ByteArray? = null,
    @ColumnInfo(name = "a_name") val displayName: String? = null,
    @ColumnInfo(name = "a_held") val attachmentHeld: Boolean = false,
    @ColumnInfo(name = "a_live_key") val liveKey: ByteArray? = null,
    @ColumnInfo(name = "s_animated") val stickerAnimated: Boolean? = null,
    @ColumnInfo(name = "s_width") val stickerWidth: Int? = null,
    @ColumnInfo(name = "s_height") val stickerHeight: Int? = null,
    @ColumnInfo(name = "s_frames") val stickerFrames: Int? = null,
    @ColumnInfo(name = "s_duration") val stickerDurationMs: Int? = null,
    @ColumnInfo(name = "s_size") val stickerSize: Int? = null,
    @ColumnInfo(name = "s_sensitive") val stickerSensitive: Boolean? = null,
    @ColumnInfo(name = "s_held") val stickerHeld: Boolean = false,
) {
    override fun equals(other: Any?): Boolean = other is RestoreRow && other.id == id
    override fun hashCode(): Int = id.hashCode()
    override fun toString(): String = "RestoreRow($direction, $state, $kind)"
}

/** The attachments and stickers a restore describes and their total size, for MediaPlan (ADR-073). */
data class RestoreMediaTotals(val items: Long, val bytes: Long)

/** What the source needs to serve one restored item's file (ADR-073 item 5). */
data class RestoreServable(
    val id: String,
    val kind: MessageKind,
    @ColumnInfo(name = "attachment_id") val attachmentId: String,
    @ColumnInfo(name = "a_hash") val contentHash: ByteArray,
    @ColumnInfo(name = "a_held") val attachmentHeld: Boolean,
    @ColumnInfo(name = "s_held") val stickerHeld: Boolean,
    /** When the message was created, so a grant serves only what its scope's dates gave (ADR-103 amendment). */
    @ColumnInfo(name = "created_at") val createdAt: Long,
) {
    override fun equals(other: Any?): Boolean = other is RestoreServable && other.id == id
    override fun hashCode(): Int = id.hashCode()
    override fun toString(): String = "RestoreServable($kind)"
}

/**
 * This phone holds the attachment's file (ADR-073 item 8): an own item it sent, or a received one fully fetched;
 * never one that failed, was declined, or whose file was deleted from the vault.
 */
private const val ATTACHMENT_HELD = "COALESCE(a.vault_file_name IS NOT NULL AND a.wrapped_file_key IS NOT NULL " +
    "AND a.transfer_state != 'Failed' AND (a.source = 'Sent' OR a.transfer_state = 'Complete'), 0)"

/** The sticker library holds the sticker's file. */
private const val STICKER_HELD = "COALESCE(s.vault_file_name IS NOT NULL AND s.wrapped_file_key IS NOT NULL, 0)"

/** Columns of a joined restore read; [RestoreRow] names them. */
private const val RESTORE_COLUMNS = "m.id AS id, m.direction AS direction, m.state AS state, m.kind AS kind, " +
    "m.body AS body, m.reply_to AS reply_to, m.created_at AS created_at, m.read_at AS read_at, " +
    "m.edited AS edited, m.edited_at AS edited_at, m.capture_protected AS capture_protected, " +
    "a.byte_size AS a_size, a.mime_type AS a_type, a.content_hash AS a_hash, a.width AS a_width, " +
    "a.height AS a_height, a.duration_ms AS a_duration, a.thumbnail AS a_thumbnail, a.display_name AS a_name, " +
    "$ATTACHMENT_HELD AS a_held, " +
    "CASE WHEN a.source = 'Sent' AND a.transfer_state IN ('Pending', 'Transferring') THEN a.transfer_key END " +
    "AS a_live_key, s.animated AS s_animated, s.width AS s_width, s.height AS s_height, s.frames AS s_frames, " +
    "s.duration_ms AS s_duration, s.byte_size AS s_size, s.sensitive AS s_sensitive, $STICKER_HELD AS s_held"

/** A message with its attachment and, for a sticker, its library row, by primary keys. */
private const val RESTORE_JOIN = "FROM message m LEFT JOIN attachment a ON a.id = m.attachment_id " +
    "LEFT JOIN sticker s ON m.kind = 'Sticker' AND s.hash = a.content_hash"

/** Restore reads and writes; every call runs inside one transaction of the restore store. */
@Dao
@Suppress("TooManyFunctions") // One method per restore query; split by phase it would hide the shared transaction.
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

    /** How many messages a restore will send; [media]: the partner takes attachments too. O(n), once a restore. */
    @Query("SELECT COUNT(*) FROM message WHERE $RESTORABLE")
    fun restorableCount(media: Boolean): Long

    /**
     * As [restorableCount], for a restore's scope only (ADR-103): text, with photos, videos, voice notes and files when
     * [files] and stickers when [stickers] (both only with [media]), created from [from] to [to] inclusive. What Plan
     * counts, so it never tells the size of what the person kept back. O(n).
     */
    @Query(
        "SELECT COUNT(*) FROM message WHERE $RESTORABLE AND +created_at >= :from AND +created_at <= :to " +
            "AND (kind = 'Text' OR (kind = 'Sticker' AND :stickers) OR (kind != 'Sticker' AND :files))",
    )
    fun restorableCountIn(media: Boolean, files: Boolean, stickers: Boolean, from: Long, to: Long): Long

    /**
     * The next rows, newest first, below [before]: a primary-key range read backwards, with each row's attachment and
     * sticker by primary key, O((k + s) log n) for k rows returned and s rows skipped as not restorable.
     */
    @Query(
        "SELECT $RESTORE_COLUMNS $RESTORE_JOIN WHERE m.id < :before AND $RESTORABLE_M ORDER BY m.id DESC LIMIT :limit"
    )
    fun restorable(before: String, limit: Int, media: Boolean): List<RestoreRow>

    /**
     * The attachments and stickers whose files this phone holds and can serve to a restore, and their size: what
     * MediaPlan describes, and whether a grant is needed at all. O(n log n), once a session that restores media.
     */
    @Query(
        "SELECT COUNT(*) AS items, COALESCE(SUM(a.byte_size), 0) AS bytes $RESTORE_JOIN " +
            "WHERE $RESTORABLE_M AND m.kind != 'Text' AND a.id IS NOT NULL " +
            "AND (CASE WHEN m.kind = 'Sticker' THEN $STICKER_HELD ELSE $ATTACHMENT_HELD END) = 1",
    )
    fun restorableMedia(media: Boolean): RestoreMediaTotals

    /**
     * As [restorableMedia], for a restore's scope only (ADR-103): photos, videos, voice notes and files when [files],
     * stickers when [stickers], created from [from] to [to] inclusive. MediaPlan describes nothing outside the scope.
     * O(n log n), once a session.
     */
    @Query(
        "SELECT COUNT(*) AS items, COALESCE(SUM(a.byte_size), 0) AS bytes $RESTORE_JOIN " +
            "WHERE $RESTORABLE_M AND m.kind != 'Text' AND a.id IS NOT NULL " +
            "AND +m.created_at >= :from AND +m.created_at <= :to " +
            "AND ((m.kind = 'Sticker' AND :stickers) OR (m.kind != 'Sticker' AND :files)) " +
            "AND (CASE WHEN m.kind = 'Sticker' THEN $STICKER_HELD ELSE $ATTACHMENT_HELD END) = 1",
    )
    fun restorableMediaIn(media: Boolean, files: Boolean, stickers: Boolean, from: Long, to: Long): RestoreMediaTotals

    /**
     * One restored item this phone may serve (ADR-073 item 5): restorable media of this pairing, with whether its file
     * is held. O(log n).
     */
    @Query(
        "SELECT m.id AS id, m.kind AS kind, m.attachment_id AS attachment_id, a.content_hash AS a_hash, " +
            "$ATTACHMENT_HELD AS a_held, $STICKER_HELD AS s_held, m.created_at AS created_at $RESTORE_JOIN " +
            "WHERE m.id = :id AND m.kind != 'Text' AND a.id IS NOT NULL AND $RESTORABLE_M",
    )
    fun servable(id: String, media: Boolean): RestoreServable?

    /** Imports restored attachment rows; one already here is kept as it is, so a page applies once. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun importAttachments(rows: List<AttachmentEntity>): List<Long>

    /** Records a restored sticker in the library, like an offer; -1 when it is already there. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun offerSticker(sticker: StickerEntity): Long

    /** Sticky: once anything marked a sticker sensitive it stays so (STICKERS.md section 5 rule 2). */
    @Query("UPDATE sticker SET sensitive = 1 WHERE hash = :hash")
    fun markStickerSensitive(hash: ByteArray): Int

    /**
     * The person chose to restore every photo and file (ADR-073 item 4): every waiting restored item is accepted.
     * A range on the transfer index, O(m log n).
     */
    @Query(
        "UPDATE attachment SET accepted = 1, failure_code = NULL WHERE source = 'Restored' " +
            "AND transfer_state IN ('Pending', 'Transferring') AND accepted = 0",
    )
    fun acceptRestored(): Int

    /** Restored items still to fetch or decide on. O(log n + m) on the transfer index. */
    @Query(
        "SELECT COUNT(*) FROM attachment WHERE source = 'Restored' AND transfer_state IN ('Pending', 'Transferring')",
    )
    fun restoredWaiting(): Long

    /** Restored items nobody chose yet, and their size, for the "Restore photos and files" prompt. O(log n + m). */
    @Query(
        "SELECT COUNT(*) AS items, COALESCE(SUM(byte_size), 0) AS bytes FROM attachment WHERE source = 'Restored' " +
            "AND transfer_state IN ('Pending', 'Transferring') AND accepted = 0",
    )
    fun restoredUnaccepted(): RestoreMediaTotals

    /**
     * The source's grant has ended, or the restore was cancelled: every restored item still to fetch, chosen or not,
     * is given up with [code] as a file the partner no longer serves, and its key is dropped (ADR-073 item 6). A
     * partial file stays named for the transfer engine to shred ([TransferDao.abandonedPartials]). O(log n + m).
     */
    @Query(
        "UPDATE attachment SET transfer_state = 'Failed', failure_code = :code, transfer_key = NULL, accepted = 0 " +
            "WHERE source = 'Restored' AND transfer_state IN ('Pending', 'Transferring')",
    )
    fun giveUpRestored(code: Int): Int

    /** The sticker library holds the file of sticker [hash]: a restored one completes at once (hash first). */
    @Query(
        "SELECT COUNT(*) > 0 FROM sticker WHERE hash = :hash AND vault_file_name IS NOT NULL " +
            "AND wrapped_file_key IS NOT NULL"
    )
    fun stickerHeld(hash: ByteArray): Boolean

    /** Imports restored messages; one already here (same identifier) is kept as it is, so a page applies once. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    fun importMessages(rows: List<MessageEntity>): List<Long>

    /** Removes archive-imported copies of [ids] so restored rows replace them (ADR-082). At most one page of ids. */
    @Query("DELETE FROM message WHERE id IN (:ids) AND pairing_epoch = $ARCHIVE_EPOCH")
    fun dropArchived(ids: List<String>): Int

    @Insert(onConflict = OnConflictStrategy.ABORT)
    fun insertMessage(row: MessageEntity)
}

/** Above every identifier (Crockford base32 is digits and upper-case letters): the first page starts here. */
const val RESTORE_NEWEST = "~"
