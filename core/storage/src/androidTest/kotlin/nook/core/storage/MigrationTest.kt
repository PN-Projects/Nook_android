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

    private val historicVersions = listOf(1) // 1 -> 2 adds the M3 pairing tables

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
