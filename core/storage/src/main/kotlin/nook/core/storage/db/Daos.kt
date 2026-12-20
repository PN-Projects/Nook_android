package nook.core.storage.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert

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
}

@Dao
interface AttachmentDao {
    @Insert(onConflict = OnConflictStrategy.ABORT)
    suspend fun insert(attachment: AttachmentEntity)

    @Query("SELECT * FROM attachment WHERE id = :id")
    suspend fun byId(id: String): AttachmentEntity?

    /** Vault grid: (kind, created_at) keyset, newest first, O(page + log n). */
    @Query(
        """
        SELECT * FROM attachment WHERE kind = :kind AND created_at < :beforeCreatedAt
        ORDER BY created_at DESC LIMIT :pageSize
        """,
    )
    suspend fun vaultPage(kind: MessageKind, beforeCreatedAt: Long, pageSize: Int): List<AttachmentEntity>

    /** Every vault file name, for the startup reconciliation (bounded by the number of attachments). */
    @Query("SELECT vault_file_name FROM attachment")
    suspend fun allVaultFileNames(): List<String>

    @Query("UPDATE attachment SET transfer_state = 'Failed' WHERE vault_file_name IN (:names)")
    suspend fun markFailed(names: List<String>)

    /** Deleting the row destroys the wrapped file key: the file becomes unreadable (crypto-shredding). */
    @Query("DELETE FROM attachment WHERE id = :id")
    suspend fun delete(id: String): Int
}

@Dao
interface SettingDao {
    @Query("SELECT value FROM setting WHERE `key` = :key")
    suspend fun get(key: String): String?

    @Upsert
    suspend fun put(setting: SettingEntity)

    @Query("DELETE FROM setting WHERE `key` = :key")
    suspend fun remove(key: String)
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

    @Upsert
    suspend fun saveSubtitle(asset: SubtitleAssetEntity)

    @Query("SELECT * FROM subtitle_asset WHERE video_fingerprint = :fingerprint")
    suspend fun subtitles(fingerprint: String): List<SubtitleAssetEntity>
}
