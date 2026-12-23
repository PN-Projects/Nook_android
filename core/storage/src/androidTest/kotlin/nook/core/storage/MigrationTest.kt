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
    // shared collection tables.
    private val historicVersions = listOf(1, 2, 3)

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
