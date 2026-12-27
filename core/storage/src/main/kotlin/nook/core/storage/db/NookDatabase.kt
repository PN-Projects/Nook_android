package nook.core.storage.db

import android.content.Context
import android.database.SQLException
import android.database.sqlite.SQLiteDoneException
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import net.zetetic.database.sqlcipher.SQLiteConnection
import net.zetetic.database.sqlcipher.SQLiteDatabaseHook
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes

@Database(
    entities = [
        LocalIdentityEntity::class,
        PartnerEntity::class,
        MessageEntity::class,
        AttachmentEntity::class,
        ReactionEntity::class,
        WatchProgressEntity::class,
        SubtitleAssetEntity::class,
        SessionLogEntity::class,
        SettingEntity::class,
        CrashRecordEntity::class,
        PairingSessionEntity::class,
        RevokedIdentityEntity::class,
        UsedInvitationEntity::class,
        RatchetRecordEntity::class,
        SharedCollectionEntity::class,
        SharedOpEntity::class,
        SharedItemEntity::class,
        StickerEntity::class,
        StickerPackEntity::class,
        StickerMembershipEntity::class,
        StickerTagEntity::class,
        HistoryDayEntity::class,
        HistoryDirtyEntity::class,
        StarredMessageEntity::class,
        CallNoteEntity::class,
    ],
    version = NookDatabase.VERSION,
    exportSchema = true,
)
abstract class NookDatabase : RoomDatabase() {
    abstract fun identityDao(): IdentityDao
    abstract fun messageDao(): MessageDao
    abstract fun attachmentDao(): AttachmentDao
    abstract fun settingDao(): SettingDao
    abstract fun logDao(): LogDao
    abstract fun watchDao(): WatchDao
    abstract fun pairingDao(): PairingDao
    abstract fun chatDao(): ChatDao
    abstract fun ratchetDao(): RatchetDao
    abstract fun reactionDao(): ReactionDao
    abstract fun transferDao(): TransferDao
    abstract fun sharedDao(): SharedDao
    abstract fun stickerDao(): StickerDao
    abstract fun historyDao(): HistoryDao
    abstract fun restoreDao(): RestoreDao
    abstract fun archiveDao(): ArchiveDao
    abstract fun markDao(): MarkDao
    abstract fun callNoteDao(): CallNoteDao

    companion object {
        const val VERSION = 11
        const val FILE_NAME = "nook.db"

        /** Every migration, in order. Destructive fallback is forbidden (DATA_MODEL.md section 4). */
        val MIGRATIONS = arrayOf<androidx.room.migration.Migration>(
            Migration1To2,
            Migration2To3,
            Migration3To4,
            Migration4To5,
            Migration5To6,
            Migration6To7,
            Migration7To8,
            Migration8To9,
            Migration9To10,
            Migration10To11,
        )

        /**
         * Creates the history triggers on every open (IF NOT EXISTS): fresh, migrated and test databases alike
         * (ADR-071). Room does not manage triggers itself.
         */
        val CALLBACK = object : RoomDatabase.Callback() {
            override fun onOpen(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                HISTORY_TRIGGERS.forEach(db::execSQL)
            }
        }
    }
}

/** M3 (ADR-043 to ADR-045): pending pairing, revoked identities and used invitations. Adds tables only. */
object Migration1To2 : androidx.room.migration.Migration(1, 2) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `pairing_session` (`id` INTEGER NOT NULL, `wrapped_state` BLOB NOT NULL, " +
                "`deadline` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `revoked_identity` (`identity_hash` TEXT NOT NULL, " +
                "`revoked_at` INTEGER NOT NULL, PRIMARY KEY(`identity_hash`))",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_revoked_identity_at` ON `revoked_identity` (`revoked_at`)",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `used_invitation` (`topic` TEXT NOT NULL, `expires_at` INTEGER NOT NULL, " +
                "PRIMARY KEY(`topic`))",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_used_invitation_expires` ON `used_invitation` (`expires_at`)",
        )
    }
}

/** The schema version that added chat (M5). */
private const val CHAT_SCHEMA = 3

/**
 * M5 (ADR-064): the chat ratchet's records, and two message columns (the sender's capture protection and the time of
 * the last edit). Adds a table and nullable or defaulted columns only, so every existing row stays valid.
 */
object Migration2To3 : androidx.room.migration.Migration(2, CHAT_SCHEMA) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `ratchet_record` (`kind` INTEGER NOT NULL, `id` INTEGER NOT NULL, " +
                "`record` BLOB NOT NULL, PRIMARY KEY(`kind`, `id`))",
        )
        db.execSQL("ALTER TABLE `message` ADD COLUMN `capture_protected` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("ALTER TABLE `message` ADD COLUMN `edited_at` INTEGER")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_message_edited_at` ON `message` (`edited_at`)")
        db.execSQL("DROP INDEX IF EXISTS `index_message_state`")
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_message_state_direction_id` ON `message` (`state`, `direction`, `id`)",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_message_direction_created_id` ON `message` " +
                "(`direction`, `created_at`, `id`)",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_reaction_author_time` ON `reaction` (`author`, `time`)")
    }
}

/** The schema version that added shared collections (M5A). */
private const val SHARED_SCHEMA = 4
private const val ATTACHMENT_SCHEMA = 5
private const val STICKER_SCHEMA = 6
private const val HISTORY_SCHEMA = 7
private const val RESTORE_SCHEMA = 8
private const val ARCHIVE_SCHEMA = 9
private const val STARRED_SCHEMA = 10
private const val CALL_NOTE_SCHEMA = 11

/**
 * M9D call notes (ADR-114): the local call note table and its two indexes. Adds a table only; no row changes. The
 * statements are exactly what Room creates (schemas/11.json); MigrationTest compares the two.
 */
object Migration10To11 : androidx.room.migration.Migration(STARRED_SCHEMA, CALL_NOTE_SCHEMA) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `call_note` (`id` TEXT NOT NULL, `created_at` INTEGER NOT NULL, " +
                "`updated_at` INTEGER NOT NULL, `line_id` TEXT, `body` TEXT NOT NULL, PRIMARY KEY(`id`), " +
                "FOREIGN KEY(`line_id`) REFERENCES `message`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        )
        db.execSQL("CREATE UNIQUE INDEX IF NOT EXISTS `index_call_note_line` ON `call_note` (`line_id`)")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_call_note_created` ON `call_note` (`created_at`, `id`)")
    }
}

/**
 * M9C starred messages (ADR-108): the local star table. Adds a table only; no row changes. The statement is exactly
 * what Room creates (schemas/10.json); MigrationTest compares the two.
 */
object Migration9To10 : androidx.room.migration.Migration(ARCHIVE_SCHEMA, STARRED_SCHEMA) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `starred_message` (`message_id` TEXT NOT NULL, " +
                "`starred_at` INTEGER NOT NULL, PRIMARY KEY(`message_id`), " +
                "FOREIGN KEY(`message_id`) REFERENCES `message`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        )
    }
}

/**
 * M6B export and import (ADR-082): the archived flag and the index the chat window and the earlier history seek.
 * Adds a column and an index; a row is archived exactly when its epoch is the archive's (none exist before 9).
 */
object Migration8To9 : androidx.room.migration.Migration(RESTORE_SCHEMA, ARCHIVE_SCHEMA) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL("ALTER TABLE `message` ADD COLUMN `archived` INTEGER NOT NULL DEFAULT 0")
        db.execSQL("UPDATE `message` SET `archived` = 1 WHERE `pairing_epoch` = $ARCHIVE_EPOCH")
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_message_archived_created_id` ON `message` " +
                "(`archived`, `created_at`, `id`)",
        )
    }
}

/** M6B part 2b (ADR-073): the restored-items index. Adds an index only; no row changes. */
object Migration7To8 : androidx.room.migration.Migration(HISTORY_SCHEMA, RESTORE_SCHEMA) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_attachment_restored` ON `attachment` " +
                "(`source`, `accepted`, `created_at`, `id`)",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_attachment_partial` ON `attachment` (`partial_file_name`)")
    }
}

/** M5A (ADR-066): shared collections, their operations and materialized items. Adds tables only. */
object Migration3To4 : androidx.room.migration.Migration(CHAT_SCHEMA, SHARED_SCHEMA) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `shared_collection` (`collection` TEXT NOT NULL, `type` INTEGER NOT NULL, " +
                "`own_counter` INTEGER NOT NULL, `held` INTEGER NOT NULL, `partner_seen` INTEGER NOT NULL, " +
                "`acked` INTEGER NOT NULL, `clock` INTEGER NOT NULL, `op_count` INTEGER NOT NULL, " +
                "`item_count` INTEGER NOT NULL, `origin` INTEGER NOT NULL, `bytes` INTEGER NOT NULL, " +
                "`partner_clock` INTEGER NOT NULL, PRIMARY KEY(`collection`))",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `shared_op` (`collection` TEXT NOT NULL, `author` INTEGER NOT NULL, " +
                "`counter` INTEGER NOT NULL, `seen` INTEGER NOT NULL, `clock` INTEGER NOT NULL, " +
                "`kind` INTEGER NOT NULL, `item` TEXT NOT NULL, `item_type` INTEGER NOT NULL, `value` BLOB, " +
                "`position` TEXT, PRIMARY KEY(`collection`, `author`, `counter`))",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_shared_op_collection_item` ON `shared_op` (`collection`, `item`)",
        )
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `shared_item` (`collection` TEXT NOT NULL, `item` TEXT NOT NULL, " +
                "`type` INTEGER NOT NULL, `value` BLOB, `value_clock` INTEGER NOT NULL, " +
                "`value_author` INTEGER NOT NULL, `position` TEXT, `position_clock` INTEGER NOT NULL, " +
                "`position_author` INTEGER NOT NULL, `add_mine` INTEGER NOT NULL, `add_partner` INTEGER NOT NULL, " +
                "`cleared_mine` INTEGER NOT NULL, `cleared_partner` INTEGER NOT NULL, `deleted` INTEGER NOT NULL, " +
                "`gc_pending` INTEGER NOT NULL, `ops` INTEGER NOT NULL, PRIMARY KEY(`collection`, `item`))",
        )
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_shared_item_order` ON `shared_item` " +
                "(`collection`, `deleted`, `position`, `item`)",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_shared_item_type` ON `shared_item` (`collection`, `type`)")
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_shared_item_gc` ON `shared_item` (`collection`, `gc_pending`, `item`)",
        )
    }
}

/**
 * M6 (ADR-068): attachments can exist before their file (an incoming offer), so the vault file name and wrapped key
 * become nullable, and the transfer key, partial file, acceptance and failure columns are added. SQLite cannot relax
 * NOT NULL in place, so the table is rebuilt and its rows copied in one transaction (Room runs migrations in one).
 */
object Migration4To5 : androidx.room.migration.Migration(SHARED_SCHEMA, ATTACHMENT_SCHEMA) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS `attachment_new` (`id` TEXT NOT NULL, `message_id` TEXT NOT NULL, " +
                "`kind` TEXT NOT NULL, `vault_file_name` TEXT, `display_name` TEXT, `byte_size` INTEGER NOT NULL, " +
                "`mime_type` TEXT NOT NULL, `content_hash` BLOB NOT NULL, `wrapped_file_key` BLOB, " +
                "`thumbnail` BLOB, `width` INTEGER, `height` INTEGER, `duration_ms` INTEGER, " +
                "`transfer_state` TEXT NOT NULL, `bytes_transferred` INTEGER NOT NULL, `source` TEXT NOT NULL, " +
                "`saved_to_vault` INTEGER NOT NULL, `exported` INTEGER NOT NULL, `created_at` INTEGER NOT NULL, " +
                "`transfer_key` BLOB, `partial_file_name` TEXT, `accepted` INTEGER NOT NULL DEFAULT 0, " +
                "`failure_code` INTEGER, PRIMARY KEY(`id`), FOREIGN KEY(`message_id`) REFERENCES `message`(`id`) " +
                "ON UPDATE NO ACTION ON DELETE CASCADE )",
        )
        db.execSQL(
            "INSERT INTO `attachment_new` (`id`, `message_id`, `kind`, `vault_file_name`, `display_name`, " +
                "`byte_size`, `mime_type`, `content_hash`, `wrapped_file_key`, `thumbnail`, `width`, `height`, " +
                "`duration_ms`, `transfer_state`, `bytes_transferred`, `source`, `saved_to_vault`, `exported`, " +
                "`created_at`, `accepted`) SELECT `id`, `message_id`, `kind`, `vault_file_name`, `display_name`, " +
                "`byte_size`, `mime_type`, `content_hash`, `wrapped_file_key`, `thumbnail`, `width`, `height`, " +
                "`duration_ms`, `transfer_state`, `bytes_transferred`, `source`, `saved_to_vault`, `exported`, " +
                "`created_at`, 1 FROM `attachment`",
        )
        db.execSQL("DROP TABLE `attachment`")
        db.execSQL("ALTER TABLE `attachment_new` RENAME TO `attachment`")
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_attachment_message` ON `attachment` (`message_id`)")
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_attachment_kind_created` ON `attachment` (`kind`, `created_at`)",
        )
        db.execSQL(
            "CREATE UNIQUE INDEX IF NOT EXISTS `index_attachment_vault_file` ON `attachment` (`vault_file_name`)",
        )
        db.execSQL("CREATE INDEX IF NOT EXISTS `index_attachment_content_hash` ON `attachment` (`content_hash`)")
        db.execSQL(
            "CREATE INDEX IF NOT EXISTS `index_attachment_transfer` ON `attachment` " +
                "(`transfer_state`, `source`, `created_at`)",
        )
    }
}

/**
 * M6A (ADR-070): the sticker library. Adds tables only; existing rows are untouched (a sticker message is an
 * attachment row of the new kind Sticker, stored as text like every kind).
 */
object Migration5To6 : androidx.room.migration.Migration(ATTACHMENT_SCHEMA, STICKER_SCHEMA) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        STICKER_TABLES.forEach(db::execSQL)
    }
}

/**
 * M6B (ADR-071): the history day digests, the dirty marks that keep them current, and each message's pairing epoch.
 * The digests are computed lazily from the messages, so none is backfilled.
 *
 * Messages kept from before this version cannot be told apart by pairing for certain. Best effort, and never toward
 * sharing: with no partner, every existing message belongs to an earlier pairing (epoch -1, never covered); with one,
 * a message created before the pairing does. Epoch 0 is the current pairing until the next unpairing advances it.
 * Those left in epoch 0 are compared but never repaired: [HistoryKeys.LEGACY_ROWID] records where they end.
 */
object Migration6To7 : androidx.room.migration.Migration(STICKER_SCHEMA, HISTORY_SCHEMA) {
    override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
        HISTORY_TABLES.forEach(db::execSQL)
        // Whatever the epochs below say, no message kept from before this version is ever repaired (sent again).
        db.execSQL(
            "INSERT INTO `setting` (`key`, `value`) SELECT '${HistoryKeys.LEGACY_ROWID}', " +
                "CAST(COALESCE(MAX(rowid), 0) AS TEXT) FROM `message`",
        )
        db.execSQL("ALTER TABLE `message` ADD COLUMN `pairing_epoch` INTEGER NOT NULL DEFAULT 0")
        db.execSQL(
            "UPDATE `message` SET `pairing_epoch` = -1 WHERE NOT EXISTS (SELECT 1 FROM `partner`) " +
                "OR `created_at` < (SELECT MIN(`paired_at`) FROM `partner`)",
        )
        HISTORY_TRIGGERS.forEach(db::execSQL)
    }
}

/** The history tables exactly as Room creates them (schemas/7.json); MigrationTest compares the two. */
private val HISTORY_TABLES = listOf(
    "CREATE TABLE IF NOT EXISTS `history_day` (`day` INTEGER NOT NULL, `count` INTEGER NOT NULL, " +
        "`hash` BLOB NOT NULL, PRIMARY KEY(`day`))",
    "CREATE TABLE IF NOT EXISTS `history_dirty` (`prefix` TEXT NOT NULL, PRIMARY KEY(`prefix`))",
)

/** The sticker tables exactly as Room creates them (schemas/6.json); MigrationTest compares the two. */
private val STICKER_TABLES = listOf(
    "CREATE TABLE IF NOT EXISTS `sticker` (`hash` BLOB NOT NULL, `file_id` TEXT, `vault_file_name` TEXT, " +
        "`wrapped_file_key` BLOB, `animated` INTEGER NOT NULL, `width` INTEGER NOT NULL, `height` INTEGER NOT NULL, " +
        "`frames` INTEGER NOT NULL, `duration_ms` INTEGER NOT NULL, `byte_size` INTEGER NOT NULL, " +
        "`sensitive` INTEGER NOT NULL, `source` TEXT NOT NULL, `created_at` INTEGER NOT NULL, " +
        "`use_count` INTEGER NOT NULL, `last_used_at` INTEGER, `favorite` INTEGER NOT NULL, `thumbnail` BLOB, " +
        "PRIMARY KEY(`hash`))",
    "CREATE UNIQUE INDEX IF NOT EXISTS `index_sticker_vault_file` ON `sticker` (`vault_file_name`)",
    "CREATE INDEX IF NOT EXISTS `index_sticker_recent` ON `sticker` (`last_used_at`)",
    "CREATE INDEX IF NOT EXISTS `index_sticker_favorite` ON `sticker` (`favorite`, `last_used_at`)",
    "CREATE TABLE IF NOT EXISTS `sticker_pack` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `cover_hash` BLOB, " +
        "`origin` TEXT NOT NULL, `locked` INTEGER NOT NULL, `position` TEXT NOT NULL, `created_at` INTEGER NOT NULL, " +
        "`updated_at` INTEGER NOT NULL, `collection_id` TEXT, PRIMARY KEY(`id`))",
    "CREATE INDEX IF NOT EXISTS `index_sticker_pack_position` ON `sticker_pack` (`position`)",
    "CREATE TABLE IF NOT EXISTS `sticker_membership` (`pack_id` TEXT NOT NULL, `hash` BLOB NOT NULL, " +
        "`position` TEXT NOT NULL, `added_at` INTEGER NOT NULL, PRIMARY KEY(`pack_id`, `hash`), " +
        "FOREIGN KEY(`pack_id`) REFERENCES `sticker_pack`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE , " +
        "FOREIGN KEY(`hash`) REFERENCES `sticker`(`hash`) ON UPDATE NO ACTION ON DELETE CASCADE )",
    "CREATE INDEX IF NOT EXISTS `index_sticker_membership_order` ON `sticker_membership` (`pack_id`, `position`)",
    "CREATE INDEX IF NOT EXISTS `index_sticker_membership_hash` ON `sticker_membership` (`hash`)",
    "CREATE TABLE IF NOT EXISTS `sticker_tag` (`tag` TEXT NOT NULL, `hash` BLOB NOT NULL, " +
        "PRIMARY KEY(`tag`, `hash`), " +
        "FOREIGN KEY(`hash`) REFERENCES `sticker`(`hash`) ON UPDATE NO ACTION ON DELETE CASCADE )",
    "CREATE INDEX IF NOT EXISTS `index_sticker_tag_hash` ON `sticker_tag` (`hash`)",
)

/**
 * Opens the SQLCipher database (SECURITY_AND_THREAT_MODEL.md section 4.5).
 *
 * Key handling: SQLCipher keeps a reference to the passphrase array for every pooled connection it opens later, so
 * the [SqlCipherKey] must stay alive while the database is open and is zeroed by the owner only after close.
 */
object DatabaseOpener {
    private var libraryLoaded = false

    fun open(context: Context, key: SqlCipherKey, fileName: String = NookDatabase.FILE_NAME): NookDatabase {
        loadLibrary()
        val factory = SupportOpenHelperFactory(key.passphrase, ConnectionGuard(key), true)
        return Room.databaseBuilder(context, NookDatabase::class.java, fileName)
            .openHelperFactory(factory)
            .apply { NookDatabase.MIGRATIONS.forEach { addMigrations(it) } }
            .addCallback(NookDatabase.CALLBACK)
            // No fallbackToDestructiveMigration: a missing migration must fail loudly, never delete history.
            .build()
    }

    /**
     * Opens and forces the first connection, so a wrong key, corrupt file or missing migration is a typed failure at
     * unlock instead of an exception on the first query. On failure the database is closed; the key stays owned by
     * the caller.
     */
    fun openVerified(
        context: Context,
        key: SqlCipherKey,
        fileName: String = NookDatabase.FILE_NAME
    ): Outcome<NookDatabase> {
        val database = try {
            open(context, key, fileName)
        } catch (link: UnsatisfiedLinkError) {
            return failure(ErrorCode.STORAGE_CORRUPT, cause = link)
        }
        return try {
            database.openHelper.writableDatabase.query("SELECT count(*) FROM sqlite_master").use { it.moveToFirst() }
            Outcome.Success(database)
        } catch (sql: SQLException) {
            // "file is not a database": the unwrapped key does not match, which means corruption or tampering.
            database.close()
            failure(ErrorCode.STORAGE_CORRUPT, cause = sql)
        } catch (migration: IllegalStateException) {
            // Room reports a missing migration or a schema mismatch this way; history is never dropped to recover.
            database.close()
            failure(ErrorCode.STORAGE_MIGRATION_FAILED, cause = migration)
        }
    }

    @Synchronized
    private fun loadLibrary() {
        if (!libraryLoaded) {
            System.loadLibrary("sqlcipher")
            libraryLoaded = true
        }
    }

    /**
     * Settings every connection must read back exactly (asserted again by the instrumented tests). A pragma the engine
     * does not apply is silently a no-op, so the read-back, not the assignment, is the control.
     */
    internal val HARDENING_CHECKS = linkedMapOf(
        // Referential integrity (DATA_MODEL.md section 5); SQLite leaves it off per connection by default.
        "foreign_keys" to "1",
        // Deleted content is overwritten inside the database file instead of lingering in free pages.
        "secure_delete" to "1",
        // SQLCipher wipes its memory allocations before freeing them.
        "cipher_memory_security" to "1",
        // Temporary tables and indexes (sorts, large queries) stay in memory, never in an unencrypted temp file.
        "temp_store" to "2",
        // SQLCipher's own native logging is off (CLAUDE.md rule 2); Java-side logging is stripped by R8 in release.
        "cipher_log_level" to "NONE",
    )

    /**
     * Applied to every connection of one session. preKey refuses to open any connection once the session's key is
     * closed, so a caller still holding the database after lock (Room reopens its helper on demand) fails closed
     * with IllegalStateException instead of keying with a zeroed passphrase or creating a new, trivially keyed file.
     */
    private class ConnectionGuard(private val key: SqlCipherKey) : SQLiteDatabaseHook {
        override fun preKey(connection: SQLiteConnection) {
            check(!key.isClosed) { "storage locked" }
        }

        override fun postKey(connection: SQLiteConnection) {
            HARDENING_CHECKS.forEach { (pragma, value) -> setPragma(connection, "$pragma = $value") }
            HARDENING_CHECKS.forEach { (pragma, expected) ->
                val actual = connection.executeForString("PRAGMA $pragma", null, null)
                if (!expected.equals(actual, ignoreCase = true)) throw SQLException("connection hardening not applied")
            }
        }

        /** Some pragmas echo their new value and some return nothing; the read-back above is what counts. */
        private fun setPragma(connection: SQLiteConnection, assignment: String) {
            try {
                connection.executeForString("PRAGMA $assignment", null, null)
            } catch (_: SQLiteDoneException) {
                // No row returned: expected for pragmas that do not echo.
            }
        }
    }
}

/**
 * The raw-key form SQLCipher accepts, `x'<64 hex>'`, built byte by byte so no immutable String copy of the key is
 * ever created. A raw key skips SQLCipher's passphrase KDF, which is unnecessary for a random 256-bit key.
 */
class SqlCipherKey private constructor(internal val passphrase: ByteArray) : AutoCloseable {
    @Volatile
    var isClosed: Boolean = false
        private set

    /**
     * Refuses every new connection from now on without zeroing yet. Lock calls this before closing the database, so
     * a straggler that makes Room reopen in between cannot open a connection keyed with the still-live passphrase.
     */
    fun refuse() {
        isClosed = true
    }

    /** Refuses first, so a connection opening concurrently is refused rather than keyed with zeros, then zeroes. */
    override fun close() {
        refuse()
        passphrase.fill(0)
    }

    override fun toString(): String = "SqlCipherKey(redacted)"

    companion object {
        const val KEY_SIZE = 32
        private const val HEX = "0123456789abcdef"
        private const val NIBBLE_BITS = 4
        private const val NIBBLE_MASK = 0x0F
        private const val PREFIX_LENGTH = 2
        private const val SUFFIX_LENGTH = 1

        fun from(key: SecretBytes): SqlCipherKey {
            require(key.size == KEY_SIZE) { "Invariant: database key size" }
            val out = ByteArray(PREFIX_LENGTH + KEY_SIZE * 2 + SUFFIX_LENGTH)
            out[0] = 'x'.code.toByte()
            out[1] = '\''.code.toByte()
            key.read { raw ->
                raw.forEachIndexed { index, byte ->
                    val value = byte.toInt()
                    out[PREFIX_LENGTH + index * 2] = HEX[(value shr NIBBLE_BITS) and NIBBLE_MASK].code.toByte()
                    out[PREFIX_LENGTH + index * 2 + 1] = HEX[value and NIBBLE_MASK].code.toByte()
                }
            }
            out[out.size - 1] = '\''.code.toByte()
            return SqlCipherKey(out)
        }
    }
}
