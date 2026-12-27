package nook.core.storage

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import nook.core.common.platform.JvmSecureRandomSource
import nook.core.common.result.Outcome
import nook.core.crypto.SecretBytes
import nook.core.storage.db.DatabaseOpener
import nook.core.storage.db.NookDatabase
import nook.core.storage.db.SqlCipherKey
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Migration harness (DATA_MODEL.md section 4): every exported schema version is created through the SQLCipher
 * factory, migrated to the current version with [NookDatabase.MIGRATIONS] and validated against the exported schema.
 * When version N+1 is added, add N to [historicVersions]; the test then proves N -> current on an encrypted file.
 */
@RunWith(AndroidJUnit4::class)
class MigrationTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val key = SqlCipherKey.from(SecretBytes.random(SqlCipherKey.KEY_SIZE, JvmSecureRandomSource()))
    private val name = "migration-test.db"

    init {
        System.loadLibrary("sqlcipher")
    }

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        NookDatabase::class.java,
        emptyList(),
        SupportOpenHelperFactory(key.passphrase, null, false),
    )

    // 1 -> 2 adds the M3 pairing tables; 2 -> 3 the M5 ratchet records and two message columns; 3 -> 4 the M5A
    // shared collection tables; 4 -> 5 attachments; 5 -> 6 stickers; 6 -> 7 the history digests; 7 -> 8 the
    // restored-items index; 8 -> 9 the archived flag; 9 -> 10 the starred messages (ADR-108); 10 -> 11 the call
    // notes (ADR-114).
    private val historicVersions = listOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10)

    @After
    fun tearDown() {
        context.deleteDatabase(name)
        key.close()
    }

    @Test
    fun everyHistoricVersionMigratesToTheCurrentSchema() {
        historicVersions.forEach { version ->
            context.deleteDatabase(name)
            helper.createDatabase(name, version).close()
            helper.runMigrationsAndValidate(name, NookDatabase.VERSION, true, *NookDatabase.MIGRATIONS).close()
            // The production opener accepts the migrated file with the same key.
            val opened = DatabaseOpener.openVerified(context, key, name)
            assertTrue(opened is Outcome.Success)
            (opened as Outcome.Success).value.close()
        }
    }

    /** A message written before M5 keeps every field and reads as not capture-protected and never edited. */
    @Test
    fun messagesSurviveTheChatMigration() {
        context.deleteDatabase(name)
        helper.createDatabase(name, 2).use { db ->
            db.execSQL(
                "INSERT INTO message (id, direction, kind, body, reply_to, state, failure_code, created_at, sent_at, " +
                    "delivered_at, read_at, disappear_after_seconds, disappear_deadline, view_once, " +
                    "view_once_consumed, edited, deleted, attachment_id, retry_count, next_attempt_at) VALUES " +
                    "('01ARZ3NDEKTSV4RRFFQ69G5FAV', 'Outgoing', 'Text', 'kept', NULL, 'Queued', NULL, 5, NULL, NULL, " +
                    "NULL, NULL, NULL, 0, 0, 0, 0, NULL, 0, NULL)",
            )
        }
        helper.runMigrationsAndValidate(name, 3, true, *NookDatabase.MIGRATIONS).use { db ->
            db.query("SELECT body, state, capture_protected, edited_at FROM message").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("kept", cursor.getString(0))
                assertEquals("Queued", cursor.getString(1))
                assertEquals(0, cursor.getInt(2))
                assertTrue(cursor.isNull(3))
            }
            db.query("SELECT COUNT(*) FROM ratchet_record").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(0, cursor.getInt(0))
            }
        }
    }

    /** M5A adds empty shared tables and leaves the chat as it was. */
    @Test
    fun theSharedMigrationKeepsTheChat() {
        context.deleteDatabase(name)
        helper.createDatabase(name, 3).use { db ->
            db.execSQL("INSERT INTO setting (`key`, value) VALUES ('chat.kept', 'yes')")
        }
        helper.runMigrationsAndValidate(name, 4, true, *NookDatabase.MIGRATIONS).use { db ->
            db.query("SELECT value FROM setting WHERE `key` = 'chat.kept'").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("yes", cursor.getString(0))
            }
            listOf("shared_collection", "shared_op", "shared_item").forEach { table ->
                db.query("SELECT COUNT(*) FROM $table").use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals(0, cursor.getInt(0))
                }
            }
        }
    }

    /**
     * M6B (ADR-071): the history tables arrive empty and the chat is kept. Once the production opener has opened the
     * file, every insert, covering change and delete of a message marks its identifier's prefix dirty.
     */
    @Test
    fun theHistoryMigrationKeepsTheChatAndTheTriggersMarkEveryWrite() {
        context.deleteDatabase(name)
        val kept = "01ARZ3NDEKTSV4RRFFQ69G5FAV"
        val later = "01BX5ZZKBKACTAV9WEVGEMMVRZ"
        helper.createDatabase(name, 6).use { db -> db.execSQL(insertMessage(kept)) }
        helper.runMigrationsAndValidate(name, 7, true, *NookDatabase.MIGRATIONS).use { db ->
            assertEquals(1, count(db, "SELECT COUNT(*) FROM message"))
            assertEquals(0, count(db, "SELECT COUNT(*) FROM history_day"))
            assertEquals(0, count(db, "SELECT COUNT(*) FROM history_dirty"))
            // No partner: every kept message belongs to an earlier pairing and is never compared.
            assertEquals(-1, count(db, "SELECT pairing_epoch FROM message WHERE id = '$kept'"))
            // Never repaired either way: the kept row is at or below the legacy floor.
            assertEquals(
                1,
                count(db, "SELECT CAST(value AS INTEGER) FROM setting WHERE `key` = 'history.legacy_rowid'")
            )
        }
        val database = (DatabaseOpener.openVerified(context, key, name) as Outcome.Success).value
        try {
            val db = database.openHelper.writableDatabase
            db.execSQL(insertMessage(later))
            assertEquals(listOf(later.take(7)), prefixes(db))
            assertEquals(0, count(db, "SELECT pairing_epoch FROM message WHERE id = '$later'"))
            db.execSQL("DELETE FROM history_dirty")
            db.execSQL("UPDATE message SET state = 'Delivered' WHERE id = '$kept'")
            assertEquals(listOf(kept.take(7)), prefixes(db))
            db.execSQL("DELETE FROM history_dirty")
            // A change no digest reads (the body of an edit) marks nothing.
            db.execSQL("UPDATE message SET body = 'edited' WHERE id = '$kept'")
            assertEquals(emptyList<String>(), prefixes(db))
            db.execSQL("DELETE FROM message WHERE id = '$later'")
            assertEquals(listOf(later.take(7)), prefixes(db))
        } finally {
            database.close()
        }
    }

    /**
     * ADR-108: schema 10 adds an empty star table and keeps the chat. A star names its message: removing the message
     * (a disappearing one expiring) removes the star by cascade, and a star of a message that does not exist is
     * refused.
     */
    @Test
    fun theStarredMigrationKeepsTheChatAndStarsFollowTheirMessage() {
        context.deleteDatabase(name)
        val kept = "01ARZ3NDEKTSV4RRFFQ69G5FAV"
        helper.createDatabase(name, 9).use { db -> db.execSQL(insertMessage(kept)) }
        helper.runMigrationsAndValidate(name, 10, true, *NookDatabase.MIGRATIONS).use { db ->
            assertEquals(1, count(db, "SELECT COUNT(*) FROM message"))
            assertEquals(0, count(db, "SELECT COUNT(*) FROM starred_message"))
        }
        val database = (DatabaseOpener.openVerified(context, key, name) as Outcome.Success).value
        try {
            val db = database.openHelper.writableDatabase
            db.execSQL("INSERT INTO starred_message (message_id, starred_at) VALUES ('$kept', 7)")
            assertEquals(1, count(db, "SELECT COUNT(*) FROM starred_message"))
            val refused = runCatching {
                db.execSQL(
                    "INSERT INTO starred_message (message_id, starred_at) VALUES ('01BX5ZZKBKACTAV9WEVGEMMVRZ', 8)",
                )
            }
            assertTrue("a star needs its message", refused.isFailure)
            db.execSQL("DELETE FROM message WHERE id = '$kept'")
            assertEquals(0, count(db, "SELECT COUNT(*) FROM starred_message"))
        } finally {
            database.close()
        }
    }

    /**
     * ADR-114: schema 11 adds an empty call note table and keeps the chat. A note follows its chat line: removing the
     * line removes the note by cascade, a note naming a line that does not exist is refused, and two notes cannot share
     * one line.
     */
    @Test
    fun theCallNoteMigrationKeepsTheChatAndNotesFollowTheirLine() {
        context.deleteDatabase(name)
        val line = "01ARZ3NDEKTSV4RRFFQ69G5FAV"
        helper.createDatabase(name, 10).use { db -> db.execSQL(insertMessage(line)) }
        helper.runMigrationsAndValidate(name, 11, true, *NookDatabase.MIGRATIONS).use { db ->
            assertEquals(1, count(db, "SELECT COUNT(*) FROM message"))
            assertEquals(0, count(db, "SELECT COUNT(*) FROM call_note"))
        }
        val database = (DatabaseOpener.openVerified(context, key, name) as Outcome.Success).value
        try {
            val db = database.openHelper.writableDatabase
            db.execSQL(insertNote("a", line))
            db.execSQL(insertNote("b", null))
            assertEquals(2, count(db, "SELECT COUNT(*) FROM call_note"))
            val orphan = runCatching { db.execSQL(insertNote("c", "01BX5ZZKBKACTAV9WEVGEMMVRZ")) }
            assertTrue("a note needs its line", orphan.isFailure)
            assertTrue("one note per line", runCatching { db.execSQL(insertNote("d", line)) }.isFailure)
            db.execSQL("DELETE FROM message WHERE id = '$line'")
            assertEquals(1, count(db, "SELECT COUNT(*) FROM call_note"))
        } finally {
            database.close()
        }
    }

    private fun insertNote(id: String, line: String?) =
        "INSERT INTO call_note (id, created_at, updated_at, line_id, body) VALUES ('$id', 1, 1, " +
            (line?.let { "'$it'" } ?: "NULL") + ", 'note')"

    private fun insertMessage(id: String) =
        "INSERT INTO message (id, direction, kind, body, reply_to, state, failure_code, created_at, sent_at, " +
            "delivered_at, read_at, disappear_after_seconds, disappear_deadline, view_once, view_once_consumed, " +
            "edited, deleted, attachment_id, retry_count, next_attempt_at, capture_protected, edited_at) VALUES " +
            "('$id', 'Outgoing', 'Text', 'kept', NULL, 'Sent', NULL, 5, NULL, NULL, NULL, NULL, NULL, 0, 0, 0, 0, " +
            "NULL, 0, NULL, 0, NULL)"

    private fun count(db: androidx.sqlite.db.SupportSQLiteDatabase, sql: String): Int =
        db.query(sql).use { cursor ->
            assertTrue(cursor.moveToFirst())
            cursor.getInt(0)
        }

    private fun prefixes(db: androidx.sqlite.db.SupportSQLiteDatabase): List<String> =
        db.query("SELECT prefix FROM history_dirty ORDER BY prefix").use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0)) }
        }

    @Test
    fun migrationsAreContiguous() {
        var expected = 1
        NookDatabase.MIGRATIONS.forEach { migration ->
            assertEquals(expected, migration.startVersion)
            assertEquals(expected + 1, migration.endVersion)
            expected++
        }
        assertEquals(NookDatabase.VERSION, expected)
    }
}
