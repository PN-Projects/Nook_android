package nook.core.storage

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DefaultDispatcherProvider
import nook.core.common.platform.JvmSecureRandomSource
import nook.core.common.result.Outcome
import nook.core.crypto.keystore.AndroidKeystoreKeyWrapper
import nook.core.crypto.keystore.NookKeystore
import nook.core.crypto.keystore.WrappingPolicy
import nook.core.storage.db.AttachmentEntity
import nook.core.storage.db.AttachmentSource
import nook.core.storage.db.Direction
import nook.core.storage.db.MessageEntity
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.NookDatabase
import nook.core.storage.db.SettingEntity
import nook.core.storage.db.TransferState
import nook.core.storage.vault.VaultLockedException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.File
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds

/**
 * M1 acceptance on a real device: persistence, stolen-file inspection, lock and wipe (ROADMAP.md M1). Uses
 * runBlocking, not runTest: the lock grace period must run in real time against real Room threads.
 */
@RunWith(AndroidJUnit4::class)
class StorageInstrumentedTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val random = JvmSecureRandomSource()
    private val dispatchers = DefaultDispatcherProvider()
    private val run = UUID.randomUUID().toString().take(8)
    private lateinit var layout: StorageLayout
    private lateinit var wrappers: StorageWrappers

    @Before
    fun setUp() {
        val root = File(context.noBackupFilesDir, "test-$run")
        layout = StorageLayout(File(root, "keys"), File(root, "vault"), File(root, "tmp"), "test-$run.db")
        wrappers = StorageWrappers(
            AndroidKeystoreKeyWrapper("test.$run.database", WrappingPolicy()),
            AndroidKeystoreKeyWrapper("test.$run.vault", WrappingPolicy(unlockedDeviceRequired = true)),
            AndroidKeystoreKeyWrapper("test.$run.identity", WrappingPolicy()),
        )
    }

    @After
    fun tearDown() {
        wrappers.database.destroy()
        wrappers.vault.destroy()
        wrappers.identity.destroy()
        context.deleteDatabase(layout.databaseName)
        File(context.noBackupFilesDir, "test-$run").deleteRecursively()
    }

    private fun session(grace: kotlin.time.Duration = StorageSession.DEFAULT_LOCK_GRACE) =
        StorageSession(context, random, dispatchers, layout, wrappers, grace)

    private fun message(id: String, body: String) = MessageEntity(
        id = id, direction = Direction.Outgoing, kind = MessageKind.Text, body = body, replyTo = null,
        state = MessageState.Queued, failureCode = null, createdAt = 1, sentAt = null, deliveredAt = null,
        readAt = null, disappearAfterSeconds = null, disappearDeadline = null, viewOnce = false,
        viewOnceConsumed = false, edited = false, deleted = false, attachmentId = null, retryCount = 0,
        nextAttemptAt = null,
    )

    @Test
    fun dataPersistsAcrossLockAndANewSession() = runBlocking {
        val first = session()
        assertTrue(first.unlock() is Outcome.Success)
        first.withStorage { it.database.messageDao().insert(message("m1", "hello")) }.value()
        first.lock()

        val second = session()
        assertTrue(second.unlock() is Outcome.Success)
        assertEquals("hello", second.withStorage { it.database.messageDao().byId("m1")?.body }.value())
        second.lock()
    }

    @Test
    fun stolenFilesContainNoPlaintext() = runBlocking {
        val marker = "NOOK-PLAINTEXT-MARKER-$run"
        val session = session()
        session.unlock().value()
        session.withStorage { storage ->
            repeat(50) { storage.database.messageDao().insert(message("m$it", "$marker $it")) }
            storage.database.settingDao().put(SettingEntity("probe", marker))
            storage.vault.write("att", ByteArrayInputStream(marker.repeat(5000).toByteArray()), 1_000_000).value()
        }.value()
        session.lock()

        val databaseFiles = context.getDatabasePath(layout.databaseName).parentFile!!.listFiles().orEmpty()
            .filter { it.name.startsWith(layout.databaseName) }
        assertTrue(databaseFiles.isNotEmpty())
        val inspected = databaseFiles +
            layout.vaultDirectory.listFiles().orEmpty() +
            layout.keyDirectory.listFiles().orEmpty()
        inspected.filter { it.isFile }.forEach { file ->
            val bytes = file.readBytes()
            val text = String(bytes, Charsets.ISO_8859_1)
            assertFalse("plaintext marker in ${file.name}", text.contains(marker))
            assertFalse("unencrypted SQLite header in ${file.name}", text.startsWith("SQLite format 3"))
        }
    }

    @Test
    fun everyConnectionIsHardened() = runBlocking {
        val session = session()
        session.unlock().value()
        val values = session.withStorage { storage ->
            listOf(
                "foreign_keys",
                "secure_delete",
                "cipher_memory_security",
                "temp_store",
                "cipher_log_level",
                "journal_mode",
            ).map { pragma ->
                storage.database.openHelper.readableDatabase.query("PRAGMA $pragma").use { cursor ->
                    cursor.moveToFirst()
                    cursor.getString(0)
                }
            }
        }.value()
        assertEquals(listOf("1", "1", "1", "2", "NONE", "wal"), values)
        session.lock()
    }

    @Test
    fun aDifferentKeyCannotOpenTheDatabase() = runBlocking {
        val session = session()
        session.unlock().value()
        session.withStorage { it.database.settingDao().put(SettingEntity("k", "v")) }.value()
        session.lock()
        // Replace the database key with a fresh one (as if the blob were swapped): unlock fails closed.
        File(layout.keyDirectory, "database.key").delete()
        val other = session()
        assertEquals(ErrorCode.STORAGE_CORRUPT, other.unlock().code())
        assertFalse(other.isUnlocked.value)
    }

    @Test
    fun lockStopsAccessAndWaitsForInFlightWork() = runBlocking {
        val session = session(grace = 5_000.milliseconds)
        session.unlock().value()
        assertTrue(session.isUnlocked.value)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val work = async {
            session.withStorage { storage ->
                entered.complete(Unit)
                release.await()
                storage.database.settingDao().put(SettingEntity("late", "write"))
            }
        }
        entered.await()
        val locking = async { session.lock() }
        // Let lock start: it stops admitting work before it waits for the lease.
        while (session.isUnlocked.value) yield()
        // While lock waits for the lease, no new work is admitted.
        assertEquals(ErrorCode.STORAGE_LOCKED, session.withStorage { }.code())
        release.complete(Unit)
        assertTrue(work.await() is Outcome.Success)
        locking.await()
        assertFalse(session.isUnlocked.value)
        assertEquals(ErrorCode.STORAGE_LOCKED, session.withStorage { }.code())
    }

    @Test
    fun wipeLeavesNoResidue() = runBlocking {
        val session = session()
        session.unlock().value()
        session.withStorage { storage ->
            storage.database.settingDao().put(SettingEntity("k", "v"))
            storage.vault.write("att", ByteArrayInputStream(ByteArray(200_000) { 7 }), 1_000_000).value()
        }.value()
        context.getSharedPreferences("probe", Context.MODE_PRIVATE).edit().putString("k", "v").commit()
        File(context.cacheDir, "probe.tmp").writeBytes(ByteArray(10))
        File(layout.temporaryDirectory.apply { mkdirs() }, "capture.part").writeBytes(ByteArray(10))

        val report = StorageWiper(context, session, random, dispatchers, layout).wipe().value()
        assertTrue("wipe report $report", report.clean)
        assertFalse(session.isUnlocked.value)
        assertEquals(0, NookKeystore.remainingAliases().value())
        assertFalse(context.getDatabasePath(layout.databaseName).exists())
        assertEquals(0, context.noBackupFilesDir.listFiles().orEmpty().size)
        assertEquals(0, context.cacheDir.listFiles().orEmpty().size)
        // Nothing can bring storage back in this process: no new keys, no new database.
        assertEquals(ErrorCode.STORAGE_WIPED, session.unlock().code())
        assertFalse(File(layout.keyDirectory, "database.key").exists())
        assertFalse(context.getDatabasePath(layout.databaseName).exists())
    }

    @Test
    fun startupSweepRemovesPlantedAndOrphanedFiles() = runBlocking {
        val session = session()
        session.unlock().value()
        val orphan = session.withStorage {
            it.vault.write(
                "never-saved",
                ByteArrayInputStream(ByteArray(100)),
                1000
            ).value()
        }
            .value()
        val planted = File(
            layout.temporaryDirectory.apply { mkdirs() },
            "capture-0001.mp4"
        ).apply { writeBytes(ByteArray(64)) }
        val report = session.sweepOnStart().value()
        assertEquals(1, report.removedOrphans)
        assertFalse(planted.exists())
        assertFalse(File(layout.vaultDirectory, orphan.fileName).exists())
        session.lock()
    }

    @Test
    fun cancellingLockStillZeroesKeysAndClosesTheDatabase() = runBlocking {
        val session = session(grace = 5_000.milliseconds)
        session.unlock().value()
        var held: NookDatabase? = null
        val entered = CompletableDeferred<Unit>()
        val worker = launch {
            session.withStorage { storage ->
                held = storage.database
                entered.complete(Unit)
                awaitCancellation()
            }
        }
        entered.await()
        // Lock waits for the lease; its caller is cancelled during that wait.
        val locking = launch { session.lock() }
        while (session.isUnlocked.value) yield()
        locking.cancel()
        locking.join()
        worker.cancel()
        worker.join()
        // The lock completed anyway: no work is admitted and the old database refuses to reopen.
        assertEquals(ErrorCode.STORAGE_LOCKED, session.withStorage { }.code())
        assertTrue(runCatching { held!!.openHelper.writableDatabase }.isFailure)
        // And the session can be unlocked again normally.
        assertTrue(session.unlock() is Outcome.Success)
        session.lock()
    }

    @Test
    fun cancellingUnlockLeavesAConsistentSession() = runBlocking {
        val session = session()
        val unlocking = launch(start = CoroutineStart.UNDISPATCHED) { session.unlock() }
        unlocking.cancel()
        unlocking.join()
        // Unlock ran to completion despite the cancelled caller; nothing was dropped half-open.
        assertTrue(session.isUnlocked.value)
        assertTrue(session.withStorage { it.database.settingDao().get("x") } is Outcome.Success)
        session.lock()
        assertEquals(ErrorCode.STORAGE_LOCKED, session.withStorage { }.code())
    }

    @Test
    fun aDatabaseHeldPastLockCannotReopenOrRecreateStorage() = runBlocking {
        val session = session()
        session.unlock().value()
        val held = session.withStorage { it.database }.value()
        session.lock()
        assertTrue(runCatching { held.runInTransaction { } }.isFailure)
        // Even with the file gone, the guard refuses to key a new database with the zeroed passphrase.
        context.deleteDatabase(layout.databaseName)
        assertTrue(runCatching { held.openHelper.writableDatabase }.isFailure)
        val file = context.getDatabasePath(layout.databaseName)
        assertTrue("no keyed database was created", !file.exists() || file.length() == 0L)
    }

    @Test
    fun missingVaultKeyNextToExistingDataIsCorruptNotRegenerated() = runBlocking {
        val session = session()
        session.unlock().value()
        session.withStorage { it.vault.write("a", ByteArrayInputStream(ByteArray(10)), 100).value() }.value()
        session.lock()
        File(layout.keyDirectory, "vault.key").delete()
        assertEquals(ErrorCode.STORAGE_CORRUPT, session.unlock().code())
        assertFalse(File(layout.keyDirectory, "vault.key").exists())
    }

    @Test
    fun missingDatabaseNextToExistingKeysIsCorruptAndTheVaultIsKept() = runBlocking {
        val session = session()
        session.unlock().value()
        session.withStorage { it.vault.write("a", ByteArrayInputStream(ByteArray(10)), 100).value() }.value()
        session.lock()
        context.deleteDatabase(layout.databaseName)
        assertEquals(ErrorCode.STORAGE_CORRUPT, session.unlock().code())
        assertFalse("no empty database was created", context.getDatabasePath(layout.databaseName).exists())
        assertEquals(1, layout.vaultDirectory.listFiles()?.size)
    }

    @Test
    fun shreddingAnAttachmentTruncatesTheWriteAheadLog() = runBlocking {
        val session = session()
        session.unlock().value()
        val walFile = File(context.getDatabasePath(layout.databaseName).path + "-wal")
        session.withStorage { storage ->
            val stored = storage.vault.write("att-1", ByteArrayInputStream(ByteArray(5000) { 1 }), 10_000).value()
            storage.database.messageDao().insertWithAttachment(
                message("m1", "photo"),
                AttachmentEntity(
                    id = "att-1", messageId = "m1", kind = MessageKind.Photo, vaultFileName = stored.fileName,
                    displayName = null, byteSize = stored.byteSize, mimeType = "image/jpeg",
                    contentHash = stored.contentHash, wrappedFileKey = stored.wrappedFileKey,
                    thumbnail = ByteArray(300) { 9 }, width = 1, height = 1, durationMs = null,
                    transferState = TransferState.Complete, bytesTransferred = stored.byteSize,
                    source = AttachmentSource.Sent, savedToVault = true, exported = false, createdAt = 1,
                ),
            )
            assertTrue(walFile.length() > 0)
            storage.shredAttachment("att-1").value()
            assertEquals(null, storage.database.attachmentDao().byId("att-1"))
            assertFalse(File(layout.vaultDirectory, stored.fileName).exists())
        }.value()
        assertEquals("the WAL holds no old page images after a shred", 0L, walFile.length())
        session.lock()
    }

    @Test
    fun lockRevokesOpenVaultStreams() = runBlocking {
        val session = session()
        session.unlock().value()
        val stream = session.withStorage { storage ->
            val stored = storage.vault.write("a", ByteArrayInputStream(ByteArray(200_000) { 3 }), 1_000_000).value()
            storage.vault.openStream("a", stored.fileName, stored.wrappedFileKey).value()
        }.value()
        assertEquals(3, stream.read())
        session.lock()
        assertTrue(runCatching { stream.read() }.exceptionOrNull() is VaultLockedException)
    }

    @Test
    fun vaultRoundTripsThroughTheSession() = runBlocking {
        val session = session()
        session.unlock().value()
        val plain = ByteArray(300_000) { (it % 13).toByte() }
        val stored = session.withStorage {
            it.vault.write(
                "att-1",
                ByteArrayInputStream(plain),
                1_000_000
            ).value()
        }.value()
        val read = session.withStorage { storage ->
            storage.vault.openStream("att-1", stored.fileName, stored.wrappedFileKey).value().use { it.readBytes() }
        }.value()
        assertArrayEquals(plain, read)
        session.lock()
    }

    private fun <T> Outcome<T>.value(): T = when (this) {
        is Outcome.Success -> value
        is Outcome.Failure -> throw AssertionError("expected success, got ${error.code}")
    }

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code
}
