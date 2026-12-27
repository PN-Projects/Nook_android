package nook.core.storage.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import nook.core.common.error.ErrorCode
import nook.core.storage.location.LocationKeys
import nook.core.storage.sharing.SharedItem

/** Complexity targets from DATA_MODEL.md section 2 are stated on each query. */
@Dao
interface IdentityDao {
    @Query("SELECT * FROM local_identity WHERE id = 1")
    suspend fun localIdentity(): LocalIdentityEntity?

    /** Refuses to replace an existing identity (identity keys rotate only through re-pairing). */
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertLocalIdentity(identity: LocalIdentityEntity)

    @Query("SELECT * FROM partner WHERE id = 1")
    suspend fun partner(): PartnerEntity?

    @Upsert
    suspend fun upsertPartner(partner: PartnerEntity)
}

@Dao
interface MessageDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(message: MessageEntity)

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertAttachment(attachment: AttachmentEntity)

    /** Message and attachment rows are written in one transaction (DATA_MODEL.md section 5). */
    @Transaction
    suspend fun insertWithAttachment(message: MessageEntity, attachment: AttachmentEntity) {
        insert(message)
        insertAttachment(attachment)
    }

    @Query("SELECT * FROM message WHERE id = :id")
    suspend fun byId(id: String): MessageEntity?

    /** Latest page, newest first. Keyset pagination on (created_at, id): O(page + log n). */
    @Query("SELECT * FROM message ORDER BY created_at DESC, id DESC LIMIT :pageSize")
    suspend fun latestPage(pageSize: Int): List<MessageEntity>

    /** The page strictly older than the cursor (created_at, id): O(page + log n). */
    @Query(
        """
        SELECT * FROM message
        WHERE created_at < :beforeCreatedAt OR (created_at = :beforeCreatedAt AND id < :beforeId)
        ORDER BY created_at DESC, id DESC LIMIT :pageSize
        """,
    )
    suspend fun pageBefore(beforeCreatedAt: Long, beforeId: String, pageSize: Int): List<MessageEntity>

    /** Outbox scan: index range on state, O(q + log n) for q queued messages. */
    @Query(
        """
        SELECT * FROM message WHERE state IN ('Queued', 'Sending')
        ORDER BY created_at, id LIMIT :limit
        """,
    )
    suspend fun outbox(limit: Int): List<MessageEntity>

    /** Expired messages in bounded batches: index range on deadline, O(k + log n). */
    @Query(
        """
        SELECT * FROM message WHERE disappear_deadline IS NOT NULL AND disappear_deadline <= :now
        ORDER BY disappear_deadline LIMIT :limit
        """,
    )
    suspend fun expired(now: Long, limit: Int): List<MessageEntity>

    @Query("UPDATE message SET state = :state, failure_code = :failureCode WHERE id = :id")
    suspend fun updateState(id: String, state: MessageState, failureCode: Int?)

    @Query("DELETE FROM message WHERE id = :id")
    suspend fun delete(id: String): Int

    @Query("SELECT COUNT(*) FROM message")
    suspend fun count(): Long

    /**
     * When the first ordinary message at or after [since] was written (Our story suggestions, ADR-110 item 7): the
     * time only, never a body. View-once, sender-protected, disappearing, deleted, system and imported messages are
     * skipped, so nothing is suggested from protected content. One forward seek on the (archived, created time,
     * identifier) index, O(log n + k) for k skipped rows.
     */
    @Query(
        """
        SELECT created_at FROM message INDEXED BY index_message_archived_created_id
        WHERE archived = 0 AND created_at >= :since AND deleted = 0 AND view_once = 0 AND capture_protected = 0
            AND disappear_after_seconds IS NULL AND kind != 'System'
        ORDER BY created_at, id LIMIT 1
        """,
    )
    suspend fun firstMessageSince(since: Long): Long?
}

@Dao
interface AttachmentDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(attachment: AttachmentEntity)

    @Query("SELECT * FROM attachment WHERE id = :id")
    suspend fun byId(id: String): AttachmentEntity?

    /**
     * Vault grid (UX_SPEC.md 3.7): complete items of one kind, newest first, by (kind, created_at) keyset, so a page
     * costs O(page + log n) on index_attachment_kind_created (more when [source] filters most rows out). View-once
     * items never appear here: they exist to be seen once, in the chat. Ties on created_at are broken by id.
     */
    @Query(
        """
        SELECT a.*, m.capture_protected AS vault_capture_protected,
            m.disappear_after_seconds IS NOT NULL AS vault_disappears FROM attachment a
        JOIN message m ON m.id = a.message_id
        WHERE a.kind = :kind AND a.transfer_state = 'Complete' AND a.vault_file_name IS NOT NULL
            AND m.view_once = 0 AND m.deleted = 0
            AND (:source IS NULL OR a.source = :source)
            AND (a.created_at < :beforeCreatedAt OR (a.created_at = :beforeCreatedAt AND a.id < :beforeId))
        ORDER BY a.created_at DESC, a.id DESC LIMIT :pageSize
        """,
    )
    suspend fun vaultPage(
        kind: MessageKind,
        source: AttachmentSource?,
        beforeCreatedAt: Long,
        beforeId: String,
        pageSize: Int,
    ): List<VaultRow>

    /**
     * One complete vault photo by identifier for a reference from Our story (ADR-110 item 7), only when it may be
     * shown there: never view-once, sender-protected, disappearing or deleted. One primary-key read, O(log n).
     */
    @Query(
        """
        SELECT a.*, m.capture_protected AS vault_capture_protected,
            m.disappear_after_seconds IS NOT NULL AS vault_disappears FROM attachment a
        JOIN message m ON m.id = a.message_id
        WHERE a.id = :id AND a.kind = :kind AND a.transfer_state = 'Complete' AND a.vault_file_name IS NOT NULL
            AND m.view_once = 0 AND m.deleted = 0 AND m.capture_protected = 0 AND m.disappear_after_seconds IS NULL
        """,
    )
    suspend fun shareableVaultItem(id: String, kind: MessageKind): VaultRow?

    /** The person exported this item out of the vault (FR-MEDIA-17); shown on the item afterwards. */
    @Query("UPDATE attachment SET exported = 1 WHERE id = :id")
    suspend fun markExported(id: String): Int

    /** Every vault file name, for the startup reconciliation (bounded by the number of attachments). */
    @Query("SELECT vault_file_name FROM attachment WHERE vault_file_name IS NOT NULL")
    suspend fun allVaultFileNames(): List<String>

    /** Every partial file name, for the startup sweep of unfinished transfers (ADR-068). */
    @Query("SELECT partial_file_name FROM attachment WHERE partial_file_name IS NOT NULL")
    suspend fun allPartialFileNames(): List<String>

    @Query("UPDATE attachment SET transfer_state = 'Failed' WHERE vault_file_name IN (:names)")
    suspend fun markFailed(names: List<String>)

    /** Deleting the row destroys the wrapped file key: the file becomes unreadable (crypto-shredding). */
    @Query("DELETE FROM attachment WHERE id = :id")
    suspend fun delete(id: String): Int

    /**
     * Attachments of view-once messages already opened, whose files must be gone (FR-MEDIA-7, security review H2):
     * the viewer that held one was ended by a lock or a crash. A scan of the attachment table with a primary-key
     * lookup per row: O(attachments).
     */
    @Query(
        """
        SELECT attachment.id FROM attachment JOIN message ON message.id = attachment.message_id
        WHERE message.view_once = 1 AND message.view_once_consumed = 1
        LIMIT :limit
        """,
    )
    suspend fun consumedViewOnce(limit: Int): List<String>
}

@Dao
interface SettingDao {
    @Query("SELECT value FROM setting WHERE `key` = :key")
    suspend fun get(key: String): String?

    @Upsert
    suspend fun put(setting: SettingEntity)

    @Query("DELETE FROM setting WHERE `key` = :key")
    suspend fun remove(key: String)

    /** One statement in one transaction: related settings are never half written. */
    @Upsert
    suspend fun putAll(settings: List<SettingEntity>)

    /** One statement: related settings are removed together. */
    @Query("DELETE FROM setting WHERE `key` IN (:keys)")
    suspend fun removeAll(keys: List<String>)
}

@Dao
interface LogDao {
    @Insert
    suspend fun insertSessionLog(entry: SessionLogEntity)

    @Query(
        """
        DELETE FROM session_log WHERE id NOT IN (SELECT id FROM session_log ORDER BY start_at DESC, id DESC LIMIT :cap)
        """,
    )
    suspend fun pruneSessionLog(cap: Int = SESSION_LOG_CAP)

    /** The newest [limit] calls for the diagnostics screen. Bounded by the session-log cap. */
    @Query("SELECT * FROM session_log ORDER BY start_at DESC, id DESC LIMIT :limit")
    suspend fun recentSessionLogs(limit: Int): List<SessionLogEntity>

    /** Insert and prune by count in one transaction (DATA_MODEL.md section 3). */
    @Transaction
    suspend fun appendSessionLog(entry: SessionLogEntity) {
        insertSessionLog(entry)
        pruneSessionLog()
    }

    @Insert
    suspend fun insertCrashRecord(record: CrashRecordEntity)

    @Query(
        """
        DELETE FROM crash_record WHERE id NOT IN (SELECT id FROM crash_record ORDER BY time DESC, id DESC LIMIT :cap)
        """,
    )
    suspend fun pruneCrashRecords(cap: Int = CRASH_RECORD_CAP)

    @Transaction
    suspend fun appendCrashRecord(record: CrashRecordEntity) {
        insertCrashRecord(record)
        pruneCrashRecords()
    }

    @Query("SELECT COUNT(*) FROM session_log")
    suspend fun sessionLogCount(): Int

    @Query("SELECT COUNT(*) FROM crash_record")
    suspend fun crashRecordCount(): Int
}

@Dao
interface WatchDao {
    @Query("SELECT * FROM watch_progress WHERE fingerprint = :fingerprint")
    suspend fun progress(fingerprint: String): WatchProgressEntity?

    @Upsert
    suspend fun saveProgress(progress: WatchProgressEntity)

    @Query("SELECT COUNT(*) FROM watch_progress")
    suspend fun progressCount(): Int

    /** The [count] least recently watched rows; ties go by key, so the order is total. */
    @Query(
        """
        DELETE FROM watch_progress WHERE fingerprint IN
        (SELECT fingerprint FROM watch_progress ORDER BY last_watched_at ASC, fingerprint ASC LIMIT :count)
        """,
    )
    suspend fun deleteOldestProgress(count: Int)

    @Query("DELETE FROM watch_progress WHERE fingerprint = :fingerprint")
    suspend fun deleteProgress(fingerprint: String)

    @Query("DELETE FROM watch_progress")
    suspend fun clearProgress()

    /**
     * Saves [progress] and keeps only the [cap] most recently watched rows (ADR-105), in one transaction, so the table
     * never holds more than [cap] rows after a save (an archive import may add more; the next save trims them).
     * O(cap log cap) on the table, which holds at most [cap] + 1 rows here.
     */
    @Transaction
    suspend fun saveProgressBounded(progress: WatchProgressEntity, cap: Int) {
        require(cap > 0) { "Invariant: a positive cap" }
        saveProgress(progress)
        val over = progressCount() - cap
        if (over > 0) deleteOldestProgress(over)
    }

    @Upsert
    suspend fun saveSubtitle(asset: SubtitleAssetEntity)

    @Query("SELECT * FROM subtitle_asset WHERE video_fingerprint = :fingerprint")
    suspend fun subtitles(fingerprint: String): List<SubtitleAssetEntity>
}

/**
 * Partner trust and pairing state (ADR-043 to ADR-045). Single-row tables; the capped tables are pruned in the same
 * transaction as every insert, so they never exceed their caps. Every query is O(log n) on at most a few rows.
 * One DAO on purpose: the multi-table transactions (beginJoin, completeVerification, revoke) need every query here.
 */
@Suppress("TooManyFunctions")
@Dao
interface PairingDao {
    @Query("SELECT * FROM pairing_session WHERE id = 1")
    suspend fun pairingSession(): PairingSessionEntity?

    @Upsert
    suspend fun upsertPairingSession(session: PairingSessionEntity)

    @Query("DELETE FROM pairing_session")
    suspend fun deletePairingSession()

    @Upsert
    suspend fun upsertPartner(partner: PartnerEntity)

    @Query("DELETE FROM partner")
    suspend fun deletePartner()

    @Query("DELETE FROM ratchet_record")
    suspend fun deleteRatchetRecords()

    /**
     * What belongs to one pairing ends with it; run inside a transaction. Chat (M5): its secrets, queue and markers.
     * Shared collections (M5A, ADR-066): the whole log and its state, because counters, ranks and the partner's
     * progress are this pairing's, and nothing shared with one partner may ever sync to another.
     */
    suspend fun resetPairingData(now: Long) {
        // History (ADR-071): every message kept so far belongs to the pairing that ends here and is never covered
        // again; the cached digests counted it, so they go too.
        advancePairingEpoch()
        deleteHistoryDays()
        deleteHistoryDirty()
        deleteRatchetRecords()
        failUnsentMessages(ErrorCode.PEER_REVOKED.stableId)
        // Together (ADR-087 item 7): the former partner's cards and own unsent signals go now, not at the next read.
        // Sharing (ADR-092 item 10): consent to share local time and sleep hours was given to this partner only.
        // Buddy backup (ADR-104 items 7 and 9): this phone's own backup was made for this partner, and a half-received
        // blob (its sealed transfer key) came from the partner that is going. Here, so every path that ends a
        // pairing (removal, replacement and a rolled-back verification) deletes them (security re-review L2). The
        // partner's whole blob this phone keeps survives a replacement for a while, and goes with an unpairing.
        // Location (ADR-106): an own share and the grid offset belong to this partner only.
        deleteSettings(
            ChatSettingKeys.PAIRING_SCOPED + SharedSettingKeys.PAIRING_SCOPED + RestoreKeys.PAIRING_SCOPED +
                TogetherKeys.PAIRING_SCOPED + SharedItem.PAIRING_SCOPED_KEYS + BuddyKeys.ENDS_WITH_PAIRING +
                LocationKeys.PAIRING_SCOPED,
        )
        upsertSetting(SettingEntity(ChatSettingKeys.CHANGES_SENT_AT, now.toString()))
        deleteSharedOps()
        deleteSharedItems()
        deleteSharedCollections()
        // Stars (ADR-108 item 9): the messages stay in the chat, but the Starred page would name the next partner as
        // the author of the earlier partner's messages. A star is this phone's own bookmark, so nothing is sent.
        deleteStars()
        // Call notes (ADR-114): this person's own notes about calls with the partner who is going. Their chat lines
        // go first (only own call-note System rows), then any note whose call never got a line.
        deleteCallNoteLines()
        deleteCallNotes()
    }

    @Query(
        "INSERT OR REPLACE INTO setting (`key`, value) VALUES ('${HistoryKeys.PAIRING_EPOCH}', CAST(" +
            "COALESCE((SELECT CAST(value AS INTEGER) FROM setting WHERE `key` = '${HistoryKeys.PAIRING_EPOCH}'), 0) " +
            "+ 1 AS TEXT))",
    )
    suspend fun advancePairingEpoch()

    @Query("DELETE FROM history_day")
    suspend fun deleteHistoryDays()

    @Query("DELETE FROM history_dirty")
    suspend fun deleteHistoryDirty()

    @Query("DELETE FROM shared_op")
    suspend fun deleteSharedOps()

    @Query("DELETE FROM shared_item")
    suspend fun deleteSharedItems()

    @Query("DELETE FROM shared_collection")
    suspend fun deleteSharedCollections()

    /** Every star (ADR-108 item 9). O(s) for s ≤ 1,000 stars. */
    @Query("DELETE FROM starred_message")
    suspend fun deleteStars()

    /** The chat lines of every call note (ADR-114); their notes go by cascade. O(c log n) for c ≤ 200 notes. */
    @Query(
        "DELETE FROM message WHERE kind = 'System' AND direction = 'Outgoing' AND body = '${SystemLines.CALL_NOTE}' " +
            "AND id IN (SELECT line_id FROM call_note WHERE line_id IS NOT NULL)",
    )
    suspend fun deleteCallNoteLines()

    /** Every call note left (ADR-114). O(c) for c ≤ 200. */
    @Query("DELETE FROM call_note")
    suspend fun deleteCallNotes()

    /** O(q + log n) on the state index. */
    @Query(
        """
        UPDATE message SET state = 'Failed', failure_code = :code
        WHERE state IN ('Queued', 'Sending', 'Sent') AND direction = 'Outgoing'
        """,
    )
    suspend fun failUnsentMessages(code: Int)

    @Query("DELETE FROM setting WHERE `key` IN (:keys)")
    suspend fun deleteSettings(keys: List<String>)

    @Upsert
    suspend fun upsertSetting(setting: SettingEntity)

    @Query("SELECT value FROM setting WHERE `key` = :key")
    suspend fun setting(key: String): String?

    @Query("SELECT paired_at FROM partner WHERE id = 1")
    suspend fun partnerPairedAt(): Long?

    @Query(
        """
        UPDATE partner SET verification_state = 'Verified'
        WHERE identity_hash = :identityHash AND verification_state = 'Unverified'
        """,
    )
    suspend fun markVerified(identityHash: String): Int

    @Query("DELETE FROM partner WHERE identity_hash = :identityHash AND verification_state = 'Unverified'")
    suspend fun deleteUnverified(identityHash: String): Int

    @Query("DELETE FROM partner WHERE verification_state = 'Unverified'")
    suspend fun deleteAnyUnverified(): Int

    @Query("DELETE FROM partner WHERE identity_hash = :identityHash")
    suspend fun deletePartnerWithHash(identityHash: String): Int

    @Query("SELECT EXISTS(SELECT 1 FROM revoked_identity WHERE identity_hash = :identityHash)")
    suspend fun isRevoked(identityHash: String): Boolean

    @Upsert
    suspend fun upsertRevoked(entry: RevokedIdentityEntity)

    @Query(
        """
        DELETE FROM revoked_identity WHERE identity_hash NOT IN
        (SELECT identity_hash FROM revoked_identity ORDER BY revoked_at DESC, identity_hash LIMIT :cap)
        """,
    )
    suspend fun pruneRevoked(cap: Int = REVOKED_IDENTITY_CAP)

    @Query("SELECT EXISTS(SELECT 1 FROM used_invitation WHERE topic = :topic)")
    suspend fun isInvitationUsed(topic: String): Boolean

    @Upsert
    suspend fun upsertUsedInvitation(entry: UsedInvitationEntity)

    @Query("DELETE FROM used_invitation WHERE expires_at <= :now")
    suspend fun pruneExpiredInvitations(now: Long)

    @Query(
        """
        DELETE FROM used_invitation WHERE topic NOT IN
        (SELECT topic FROM used_invitation ORDER BY expires_at DESC, topic LIMIT :cap)
        """,
    )
    suspend fun pruneUsedInvitations(cap: Int = USED_INVITATION_CAP)

    /** Pins a partner as Unverified together with the pairing state that will verify it (ADR-043 item 11). */
    @Transaction
    suspend fun pinPartner(partner: PartnerEntity, session: PairingSessionEntity) {
        upsertPartner(partner)
        upsertPairingSession(session)
    }

    /**
     * Both confirmed: the partner becomes Verified and the pairing row becomes the linger row in one transaction
     * (ADR-047 item 4). Returns the number of partner rows updated; 0 leaves everything unchanged.
     */
    @Transaction
    suspend fun completeVerification(
        identityHash: String,
        linger: PairingSessionEntity,
        restoreRequester: Boolean = false,
    ): Int {
        val updated = markVerified(identityHash)
        if (updated > 0) {
            upsertPairingSession(linger)
            // Joined with a restore code (ADR-072 item 5): pages are accepted from this partner only, and shared sync
            // is held until shared restore exists (item 10).
            if (restoreRequester) {
                upsertSetting(SettingEntity(RestoreKeys.REQUESTER, identityHash))
                upsertSetting(SettingEntity(RestoreKeys.SHARED_HOLD, RestoreKeys.HOLD_REQUESTER))
            }
        }
        return updated
    }

    /**
     * Abort, mismatch or timeout before verification: never touches a Verified partner (ADR-043 item 10). A null
     * hash means the pairing state could not be read: any Unverified partner goes, since one exists only while a
     * pairing is being compared (ADR-047 item 6).
     */
    @Transaction
    suspend fun discardUnverified(identityHash: String?) {
        if (identityHash != null) deleteUnverified(identityHash) else deleteAnyUnverified()
        deletePairingSession()
    }

    /**
     * Rolls back a verification during the linger (ADR-047 item 10): removes only the partner with [identityHash],
     * whatever its state, never blocks, and deletes the linger row. Idempotent. Chat may already have run with that
     * partner, so its state goes too, as on removal (ADR-064 item 3); a repeat that removes nothing leaves chat alone.
     * Buddy backup's pairing-bound keys go with it (resetPairingData, security re-review L2).
     */
    @Transaction
    suspend fun rollBackVerification(identityHash: String, now: Long) {
        if (deletePartnerWithHash(identityHash) > 0) resetPairingData(now)
        deletePairingSession()
    }

    /**
     * Removes the partner (ADR-045 item 4, ADR-047 item 7): partner, its relationship secret and pending pairing go.
     * With [block] the hash is remembered so that identity can never pair again.
     */
    @Transaction
    suspend fun revoke(identityHash: String, now: Long, block: Boolean) {
        deletePartner()
        deletePairingSession()
        // Buddy backup's pairing-bound keys go in resetPairingData; the partner's blob this phone keeps survives a
        // replacement (re-pairing) for a while, and goes with an unpairing (unpair below, ADR-104 item 7).
        // Chat belongs to one pairing (M5): the ratchet's secrets go now, not at the next session; nothing queued for
        // the old partner can reach a new one; and the markers restart, so no old change or read position is sent.
        resetPairingData(now)
        if (block) {
            upsertRevoked(RevokedIdentityEntity(identityHash, now))
            pruneRevoked()
        }
    }

    /**
     * The person removes their partner (ADR-104 item 7): as [revoke], and the partner's buddy backup blob this phone
     * keeps goes too, in the same transaction. Deleting its wrapped key crypto-shreds the vault file at once.
     */
    @Transaction
    suspend fun unpair(identityHash: String, now: Long, block: Boolean) {
        revoke(identityHash, now, block)
        deleteSettings(BuddyKeys.ENDS_WITH_UNPAIR)
    }

    @Query("SELECT identity_hash FROM partner WHERE id = 1 AND verification_state = 'Verified'")
    suspend fun verifiedPartnerHash(): String?

    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insertMessage(message: MessageEntity)

    /**
     * Partner-assisted restore, source side (ADR-072 item 4), after the linger: the Verified partner is
     * blocked and [partner] (the same person's new phone, verified by the safety words) takes its place, in one
     * transaction. Unlike an unpairing, the history, its pairing epoch, shared collections and the vault stay: this is
     * the same relationship. The chat ratchet and chat's pairing markers restart, because the new phone has neither.
     * Shared sync is held (ADR-072 item 10) and the restore is recorded as approved for [partner]. False, with
     * nothing changed, when there is no Verified partner, it is [partner] already, or [partner] is blocked.
     *
     * Read here, inside the transaction, so nothing can change in between (ADR-072 amendment items 15 to 17): the
     * old pairing time (the new partner keeps it, so history coverage stays), the read position (the restore's read
     * state is derived from it after chat's copy is reset), the swap time (changes made after it are sent again once
     * the restore ends), and a mailbox wipe owed (kept outside the pairing scope, so it survives until done).
     */
    @Transaction
    suspend fun replaceForRestore(partner: PartnerEntity, now: Long, line: MessageEntity): Boolean {
        val oldHash = verifiedPartnerHash() ?: return false
        if (partner.identityHash == oldHash || isRevoked(partner.identityHash)) return false
        val pairedAt = partnerPairedAt() ?: return false
        val readMarker = setting(ChatSettingKeys.READ_MARKER)
        deletePartner()
        deletePairingSession()
        deleteRatchetRecords()
        deleteSettings(ChatSettingKeys.PAIRING_SCOPED + RestoreKeys.PAIRING_SCOPED)
        upsertSetting(SettingEntity(ChatSettingKeys.CHANGES_SENT_AT, now.toString()))
        upsertRevoked(RevokedIdentityEntity(oldHash, now))
        pruneRevoked()
        upsertPartner(partner.copy(pairedAt = pairedAt))
        upsertSetting(SettingEntity(RestoreKeys.SOURCE, partner.identityHash))
        upsertSetting(SettingEntity(RestoreKeys.SHARED_HOLD, RestoreKeys.HOLD_SOURCE))
        upsertSetting(SettingEntity(RestoreKeys.SOURCE_SWAPPED_AT, now.toString()))
        readMarker?.let { upsertSetting(SettingEntity(RestoreKeys.SOURCE_READ_MARKER, it)) }
        upsertSetting(SettingEntity(RestoreKeys.MAILBOX_WIPE_OWED, "1"))
        insertMessage(line)
        return true
    }

    /**
     * The commit step of joining (ADR-047 item 1), after every check passed: removes the partner being replaced (when
     * [replacedHash] is set), records the invitation as used and saves the pairing state, all or nothing. Replacing
     * never blocks: the new invitation is not yet authenticated, so it must not trigger an irreversible change
     * (ADR-047 item 7).
     */
    @Transaction
    suspend fun beginJoin(
        replacedHash: String?,
        now: Long,
        topic: String,
        invitationExpiry: Long,
        session: PairingSessionEntity,
    ) {
        if (replacedHash != null) revoke(replacedHash, now, block = false)
        markInvitationUsed(topic, invitationExpiry, now)
        upsertPairingSession(session)
    }

    @Transaction
    suspend fun markInvitationUsed(topic: String, expiresAt: Long, now: Long) {
        pruneExpiredInvitations(now)
        upsertUsedInvitation(UsedInvitationEntity(topic, expiresAt))
        pruneUsedInvitations()
    }
}
