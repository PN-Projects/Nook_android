package nook.core.storage.db

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

/*
 * Room entities for DATA_MODEL.md section 1 (M1 set). Later milestones add their tables (stickers, shared operations,
 * sealed items, location, history, games, intimacy store) through explicit, tested migrations (section 4).
 *
 * Indexes follow section 2. SQLite partial indexes cannot be declared through Room annotations and Room's schema
 * validation rejects undeclared ones, so the outbox and expiry indexes are ordinary indexes (ADR-035); the range scans
 * keep the stated complexity.
 */

enum class Direction { Outgoing, Incoming }

enum class MessageKind { Text, Photo, Video, VoiceNote, File, System, Sticker }

enum class MessageState { Queued, Sending, Sent, Delivered, Read, Failed }

enum class VerificationState { Unverified, Verified, Revoked }

enum class TransferState { Pending, Transferring, Complete, Failed }

/**
 * Where an attachment row came from. Restored: imported by a partner-assisted restore and not yet fetched (ADR-073);
 * once its file is held it becomes Sent or Received by its message's direction, so the vault's filters stay right.
 */
enum class AttachmentSource { Sent, Received, Restored }

enum class Author { Me, Partner }

enum class SubtitleSource { Mine, Partner }

/** Exactly one row (id is always [SINGLE_ROW_ID]). Private keys are stored only as Keystore-wrapped blobs. */
@Entity(tableName = "local_identity")
data class LocalIdentityEntity(
    @PrimaryKey val id: Int = SINGLE_ROW_ID,
    @ColumnInfo(name = "signing_public_key") val signingPublicKey: ByteArray,
    @ColumnInfo(name = "agreement_public_key") val agreementPublicKey: ByteArray,
    @ColumnInfo(name = "wrapped_signing_seed") val wrappedSigningSeed: ByteArray,
    @ColumnInfo(name = "wrapped_agreement_key") val wrappedAgreementKey: ByteArray,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "key_epoch") val keyEpoch: Int,
) {
    override fun equals(other: Any?): Boolean = other is LocalIdentityEntity && other.id == id
    override fun hashCode(): Int = id
    override fun toString(): String = "LocalIdentityEntity(epoch=$keyEpoch)"
}

/** Exactly one row. The relationship secret is stored wrapped; the nickname is local only. */
@Entity(tableName = "partner")
data class PartnerEntity(
    @PrimaryKey val id: Int = SINGLE_ROW_ID,
    @ColumnInfo(name = "identity_hash") val identityHash: String,
    @ColumnInfo(name = "nickname") val nickname: String,
    @ColumnInfo(name = "signing_public_key") val signingPublicKey: ByteArray,
    @ColumnInfo(name = "agreement_public_key") val agreementPublicKey: ByteArray,
    @ColumnInfo(name = "wrapped_relationship_secret") val wrappedRelationshipSecret: ByteArray,
    @ColumnInfo(name = "verification_state") val verificationState: VerificationState,
    @ColumnInfo(name = "paired_at") val pairedAt: Long,
    @ColumnInfo(name = "last_seen_at") val lastSeenAt: Long?,
    @ColumnInfo(name = "last_app_version") val lastAppVersion: String?,
) {
    override fun equals(other: Any?): Boolean = other is PartnerEntity && other.identityHash == identityHash
    override fun hashCode(): Int = identityHash.hashCode()
    override fun toString(): String = "PartnerEntity($verificationState)"
}

@Entity(
    tableName = "message",
    indices = [
        Index(value = ["created_at", "id"], name = "index_message_created_id"),
        // M5: replaces the single-column state index. The outbox, the waiting count and read receipts filter by
        // state and direction and walk identifiers, so each is a range seek instead of a scan of every Delivered row
        // (incoming rows stay Delivered). State-only queries still use the prefix.
        Index(value = ["state", "direction", "id"], name = "index_message_state_direction_id"),
        Index(value = ["disappear_deadline"], name = "index_message_disappear_deadline"),
        // M5: own edits and deletions still to send are found by change time, not by scanning the history.
        Index(value = ["edited_at"], name = "index_message_edited_at"),
        // M5: the newest incoming message and the unread count in O(log n). Without it SQLite scanned the whole
        // history for the newest incoming row (1.7 s at 500,000 messages in the paging fixture).
        Index(value = ["direction", "created_at", "id"], name = "index_message_direction_created_id"),
        // ADR-082 (schema 9): the chat window and the earlier history each seek their own half of this index, so
        // neither walks the other's rows: O(window + log n) however large an imported archive is.
        Index(value = ["archived", "created_at", "id"], name = "index_message_archived_created_id"),
    ],
)
data class MessageEntity(
    /** Time-sortable identifier (26-character Crockford base32). */
    @PrimaryKey val id: String,
    val direction: Direction,
    val kind: MessageKind,
    val body: String?,
    @ColumnInfo(name = "reply_to") val replyTo: String?,
    val state: MessageState,
    @ColumnInfo(name = "failure_code") val failureCode: Int?,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "sent_at") val sentAt: Long?,
    @ColumnInfo(name = "delivered_at") val deliveredAt: Long?,
    @ColumnInfo(name = "read_at") val readAt: Long?,
    @ColumnInfo(name = "disappear_after_seconds") val disappearAfterSeconds: Int?,
    @ColumnInfo(name = "disappear_deadline") val disappearDeadline: Long?,
    @ColumnInfo(name = "view_once") val viewOnce: Boolean,
    @ColumnInfo(name = "view_once_consumed") val viewOnceConsumed: Boolean,
    val edited: Boolean,
    val deleted: Boolean,
    @ColumnInfo(name = "attachment_id") val attachmentId: String?,
    /** Outbox fields (DATA_MODEL.md: the outbox is this table in state Queued or Sending). */
    @ColumnInfo(name = "retry_count") val retryCount: Int,
    @ColumnInfo(name = "next_attempt_at") val nextAttemptAt: Long?,
    /** The sender asked for the secure window while this item is shown (ADR-059, M5). */
    @ColumnInfo(name = "capture_protected", defaultValue = "0") val captureProtected: Boolean = false,
    /** When the body was last edited by its sender; a later edit wins, an older one is ignored (M5). */
    @ColumnInfo(name = "edited_at") val editedAt: Long? = null,
    /**
     * The pairing this message belongs to (ADR-071): set by a trigger on insert from [HistoryKeys.PAIRING_EPOCH], never
     * by code, and advanced by every unpairing. Kept by this phone only and never trusted from the network.
     */
    @ColumnInfo(name = "pairing_epoch", defaultValue = "0") val pairingEpoch: Long = 0,
    /**
     * Imported from an encrypted archive (ADR-082): set with [ARCHIVE_EPOCH] by the import only, never by the
     * network. Indexed first, so the live chat never walks imported rows.
     */
    @ColumnInfo(name = "archived", defaultValue = "0") val archived: Boolean = false,
) {
    /** Bodies are content; they never appear in string conversion. */
    override fun toString(): String = "MessageEntity($kind, $state)"
}

@Entity(
    tableName = "attachment",
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["message_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        Index(value = ["message_id"], name = "index_attachment_message"),
        Index(value = ["kind", "created_at"], name = "index_attachment_kind_created"),
        Index(value = ["vault_file_name"], name = "index_attachment_vault_file", unique = true),
        Index(value = ["content_hash"], name = "index_attachment_content_hash"),
        // M6: the transfers to run are found by state, never by scanning the vault (ADR-068).
        Index(value = ["transfer_state", "source", "created_at"], name = "index_attachment_transfer"),
        // M6B part 2b (ADR-073): the next restored item to fetch, newest first, without a sort. A fetched item
        // leaves 'Restored' and a failed one is no longer accepted, so the accepted range holds only waiting items.
        Index(value = ["source", "accepted", "created_at", "id"], name = "index_attachment_restored"),
        // Partial files exist only for items in transfer, so the non-null range is small: the given-up ones to
        // shred are found without reading every restored row (protocol re-review 4).
        Index(value = ["partial_file_name"], name = "index_attachment_partial"),
    ],
)
data class AttachmentEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "message_id") val messageId: String,
    val kind: MessageKind,
    /**
     * Random name inside the vault directory; never derived from content or the display name. Null until a received
     * file is complete (schema 5).
     */
    @ColumnInfo(name = "vault_file_name") val vaultFileName: String?,
    @ColumnInfo(name = "display_name") val displayName: String?,
    @ColumnInfo(name = "byte_size") val byteSize: Long,
    @ColumnInfo(name = "mime_type") val mimeType: String,
    @ColumnInfo(name = "content_hash") val contentHash: ByteArray,
    /** Per-file key sealed under the vault key; deleting this row crypto-shreds the file. Null with no file yet. */
    @ColumnInfo(name = "wrapped_file_key") val wrappedFileKey: ByteArray?,
    /** Small thumbnail; it lives only inside the encrypted database (leak path 7). */
    val thumbnail: ByteArray?,
    val width: Int?,
    val height: Int?,
    @ColumnInfo(name = "duration_ms") val durationMs: Long?,
    @ColumnInfo(name = "transfer_state") val transferState: TransferState,
    @ColumnInfo(name = "bytes_transferred") val bytesTransferred: Long,
    val source: AttachmentSource,
    @ColumnInfo(name = "saved_to_vault") val savedToVault: Boolean,
    val exported: Boolean,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    /**
     * The key the file's chunks are sealed under on the transfer channel (ADR-068). Kept only while a transfer may
     * still need it, then cleared; inside the encrypted database like the wrapped file key (schema 5).
     */
    @ColumnInfo(name = "transfer_key") val transferKey: ByteArray? = null,
    /** The partial file of an incoming transfer, chunks still sealed; null otherwise (schema 5). */
    @ColumnInfo(name = "partial_file_name") val partialFileName: String? = null,
    /** The person accepted this incoming item, or it was accepted automatically (schema 5). */
    @ColumnInfo(name = "accepted", defaultValue = "0") val accepted: Boolean = false,
    /** Why the transfer failed (an ErrorCode number, or an abort reason); null otherwise (schema 5). */
    @ColumnInfo(name = "failure_code") val failureCode: Int? = null,
) {
    override fun equals(other: Any?): Boolean = other is AttachmentEntity && other.id == id
    override fun hashCode(): Int = id.hashCode()
    override fun toString(): String = "AttachmentEntity($kind, $transferState)"
}

@Entity(
    tableName = "reaction",
    primaryKeys = ["message_id", "author"],
    // M5: this phone's reactions still to send are found by change time.
    indices = [Index(value = ["author", "time"], name = "index_reaction_author_time")],
    foreignKeys = [
        ForeignKey(
            entity = MessageEntity::class,
            parentColumns = ["id"],
            childColumns = ["message_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
)
data class ReactionEntity(
    @ColumnInfo(name = "message_id") val messageId: String,
    val author: Author,
    val emoji: String,
    val time: Long,
) {
    override fun toString(): String = "ReactionEntity(redacted)"
}

@Entity(tableName = "watch_progress")
data class WatchProgressEntity(
    @PrimaryKey val fingerprint: String,
    @ColumnInfo(name = "display_name") val displayName: String,
    @ColumnInfo(name = "last_position_ms") val lastPositionMs: Long,
    @ColumnInfo(name = "duration_ms") val durationMs: Long,
    @ColumnInfo(name = "last_watched_at") val lastWatchedAt: Long,
    @ColumnInfo(name = "audio_language") val audioLanguage: String?,
    @ColumnInfo(name = "subtitle_language") val subtitleLanguage: String?,
) {
    override fun toString(): String = "WatchProgressEntity(redacted)"
}

@Entity(tableName = "subtitle_asset", primaryKeys = ["video_fingerprint", "language", "source"])
data class SubtitleAssetEntity(
    @ColumnInfo(name = "video_fingerprint") val videoFingerprint: String,
    val language: String,
    val label: String,
    @ColumnInfo(name = "encrypted_file_ref") val encryptedFileRef: String,
    val source: SubtitleSource,
) {
    override fun toString(): String = "SubtitleAssetEntity($source, redacted)"
}

/** No addresses are stored (DATA_MODEL.md: "No addresses stored"). Capped at [SESSION_LOG_CAP] rows. */
@Entity(tableName = "session_log", indices = [Index(value = ["start_at"], name = "index_session_log_start")])
data class SessionLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    @ColumnInfo(name = "start_at") val startAt: Long,
    @ColumnInfo(name = "end_at") val endAt: Long?,
    @ColumnInfo(name = "end_reason_code") val endReasonCode: Int?,
    @ColumnInfo(name = "ice_path") val icePath: String?,
    @ColumnInfo(name = "average_rtt_ms") val averageRttMs: Int?,
    @ColumnInfo(name = "worst_rtt_ms") val worstRttMs: Int?,
    @ColumnInfo(name = "mode_flags") val modeFlags: Int,
) {
    override fun toString(): String = "SessionLogEntity(redacted)"
}

@Entity(tableName = "setting")
data class SettingEntity(
    @PrimaryKey val key: String,
    val value: String,
) {
    /** Setting values may be personal (names, places); keys are code constants. */
    override fun toString(): String = "SettingEntity($key, redacted)"
}

/** Redacted, local only. Capped at [CRASH_RECORD_CAP] rows. */
@Entity(tableName = "crash_record", indices = [Index(value = ["time"], name = "index_crash_record_time")])
data class CrashRecordEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val code: Int,
    val module: String,
    val time: Long,
    @ColumnInfo(name = "stack_signature") val stackSignature: String,
) {
    override fun toString(): String = "CrashRecordEntity(code=$code)"
}

/**
 * The pairing in progress, at most one row (ADR-043 item 11). Everything but the deadline is inside [wrappedState],
 * wrapped under the identity Keystore key. Deleting the row is plain deletion, not crypto-shredding (the identity key
 * outlives it): secure_delete overwrites the pages and the WAL is truncated at lock (ADR-038, ADR-043 item 11).
 */
@Entity(tableName = "pairing_session")
data class PairingSessionEntity(
    @PrimaryKey val id: Int = SINGLE_ROW_ID,
    @ColumnInfo(name = "wrapped_state") val wrappedState: ByteArray,
    /** Epoch milliseconds after which the row is discarded (invitation expiry or verification deadline). */
    val deadline: Long,
) {
    override fun equals(other: Any?): Boolean = other is PairingSessionEntity && other.id == id
    override fun hashCode(): Int = id
    override fun toString(): String = "PairingSessionEntity(redacted)"
}

/** Identity hashes that may never pair or connect again (ADR-045 item 4). Capped at [REVOKED_IDENTITY_CAP]. */
@Entity(tableName = "revoked_identity", indices = [Index(value = ["revoked_at"], name = "index_revoked_identity_at")])
data class RevokedIdentityEntity(
    @PrimaryKey @ColumnInfo(name = "identity_hash") val identityHash: String,
    @ColumnInfo(name = "revoked_at") val revokedAt: Long,
) {
    override fun toString(): String = "RevokedIdentityEntity(redacted)"
}

/**
 * Invitations this phone has used as invitee, keyed by their first-meeting topic (ADR-044 item 5). Capped at
 * [USED_INVITATION_CAP] and pruned by expiry.
 */
@Entity(
    tableName = "used_invitation",
    indices = [Index(value = ["expires_at"], name = "index_used_invitation_expires")]
)
data class UsedInvitationEntity(
    @PrimaryKey val topic: String,
    @ColumnInfo(name = "expires_at") val expiresAt: Long,
) {
    override fun toString(): String = "UsedInvitationEntity(redacted)"
}

const val SINGLE_ROW_ID = 1
const val REVOKED_IDENTITY_CAP = 16
const val USED_INVITATION_CAP = 16
const val SESSION_LOG_CAP = 200
const val CRASH_RECORD_CAP = 50

/**
 * One chat ratchet record (ADR-064): the Signal session, identity and pre-keys, stored as the library serializes
 * them. Secret material, so it lives only in the encrypted database; kinds and their bounds are core:ratchet's.
 */
@Entity(tableName = "ratchet_record", primaryKeys = ["kind", "id"])
class RatchetRecordEntity(
    val kind: Int,
    val id: Int,
    val record: ByteArray,
) {
    override fun toString(): String = "RatchetRecordEntity($kind, redacted)"
}

/** A chat list row: the message, both reactions and what it replies to, in one indexed query (DATA_MODEL.md). */
data class ChatRow(
    @Embedded val message: MessageEntity,
    @ColumnInfo(name = "my_reaction") val myReaction: String?,
    @ColumnInfo(name = "partner_reaction") val partnerReaction: String?,
    @ColumnInfo(name = "reply_body") val replyBody: String?,
    @ColumnInfo(name = "reply_direction") val replyDirection: Direction?,
    @ColumnInfo(name = "reply_deleted") val replyDeleted: Boolean?,
    /** The quoted message is capture-protected: its text shows inside this row's bubble too. */
    @ColumnInfo(name = "reply_capture_protected") val replyCaptureProtected: Boolean?,
    /** The attachment, when the message has one still stored (M6); null otherwise. */
    @ColumnInfo(name = "att_state") val attachmentState: TransferState? = null,
    @ColumnInfo(name = "att_size") val attachmentSize: Long? = null,
    @ColumnInfo(name = "att_done") val attachmentDone: Long? = null,
    @ColumnInfo(name = "att_thumbnail") val attachmentThumbnail: ByteArray? = null,
    @ColumnInfo(name = "att_accepted") val attachmentAccepted: Boolean? = null,
    @ColumnInfo(name = "att_failure") val attachmentFailure: Int? = null,
    @ColumnInfo(name = "att_type") val attachmentType: String? = null,
    @ColumnInfo(name = "att_name") val attachmentName: String? = null,
    @ColumnInfo(name = "att_file") val attachmentFile: String? = null,
    @ColumnInfo(name = "att_key") val attachmentKey: ByteArray? = null,
    @ColumnInfo(name = "att_duration") val attachmentDuration: Long? = null,
    /** The content hash: for a sticker (M6A), its identity in the sticker library. */
    @ColumnInfo(name = "att_hash") val attachmentHash: ByteArray? = null,
    /** Restored marks an item fetched from the partner's phone only when the person chooses (ADR-073 item 4). */
    @ColumnInfo(name = "att_source") val attachmentSource: AttachmentSource? = null,
    /**
     * The pixel size the offer stated (ADR-100): media bubbles are sized to it before any bytes arrive. Null when
     * unknown or not media.
     */
    @ColumnInfo(name = "att_width") val attachmentWidth: Int? = null,
    @ColumnInfo(name = "att_height") val attachmentHeight: Int? = null,
    /** A sticker message's library row (ADR-070): null for anything else or before its bytes are known. */
    @ColumnInfo(name = "sticker_animated") val stickerAnimated: Boolean? = null,
    @ColumnInfo(name = "sticker_sensitive") val stickerSensitive: Boolean? = null,
    @ColumnInfo(name = "sticker_ready") val stickerReady: Boolean? = null,
    /**
     * The message belongs to the current pairing (OF_THIS_PAIRING): false for one kept from an earlier partner, which
     * may never be pinned (ADR-108 item 5). False unless read, so a row built elsewhere offers no pin.
     */
    @ColumnInfo(name = "this_pairing") val thisPairing: Boolean = false,
) {
    override fun toString(): String = "ChatRow(redacted)"
}

/** A keyset cursor (created time, identifier). */
data class ChatCursor(
    @ColumnInfo(name = "created_at") val createdAt: Long,
    val id: String,
)

/** One vault grid item: the attachment and whether its sender asked for capture protection (ADR-059). */
data class VaultRow(
    @Embedded val attachment: AttachmentEntity,
    @ColumnInfo(name = "vault_capture_protected") val captureProtected: Boolean,
    /** Its message has a disappearing timer: it must not outlive it as a sticker (security review M6A M3). */
    @ColumnInfo(name = "vault_disappears") val disappears: Boolean = false,
) {
    override fun toString(): String = "VaultRow(${attachment.kind})"
}
