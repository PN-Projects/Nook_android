package nook.core.storage

import android.content.Context
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.keystore.NookKeystore
import java.io.File

/**
 * "Wipe this phone" (FR-SEC-7; SECURITY_AND_THREAT_MODEL.md section 4.5 and section 6 item 9).
 *
 * Runs inside [StorageSession.wipe]: the session is marked wiped and holds its transition lock throughout, so no
 * unlock can recreate keys or a database mid-wipe, and nothing reopens storage in this process afterwards.
 *
 * Order: lock (close the database, zero in-memory keys), destroy every Keystore key (crypto-shredding: from here on
 * nothing that remains is decryptable), then remove the database files, shred the vault, temporary files and key
 * blobs, delete preferences and caches, and finally check for residue. Each step runs even if an earlier one failed,
 * so a partial failure still removes as much as possible; the report says what is left.
 */
class StorageWiper(
    private val context: Context,
    private val session: StorageSession,
    private val random: SecureRandomSource,
    private val dispatchers: DispatcherProvider,
    private val layout: StorageLayout = StorageLayout.of(context),
) {
    /** What survived a wipe; empty means clean. Holds counts only, never names or paths (log safety). */
    data class WipeReport(val remainingKeys: Int, val remainingFiles: Int, val failedSteps: Int) {
        val clean: Boolean get() = remainingKeys == 0 && remainingFiles == 0 && failedSteps == 0
    }

    suspend fun wipe(): Outcome<WipeReport> = session.wipe { withContext(dispatchers.io) { wipeLocked() } }

    private fun wipeLocked(): Outcome<WipeReport> {
        val shredder = Shredder(random)
        var failedSteps = 0
        if (NookKeystore.destroyAll() is Outcome.Failure) failedSteps++
        // deleteDatabase also removes the -journal, -wal and -shm companions.
        if (context.getDatabasePath(layout.databaseName).exists() && !context.deleteDatabase(layout.databaseName)) {
            failedSteps++
        }
        listOf(layout.vaultDirectory, layout.temporaryDirectory, layout.keyDirectory).forEach { directory ->
            if (shredder.shredTree(directory) > 0) failedSteps++
        }
        preferenceNames().forEach { name -> if (!context.deleteSharedPreferences(name)) failedSteps++ }
        wipeRoots().forEach { root -> if (shredder.shredTree(root, keepRoot = true) > 0) failedSteps++ }

        val remainingKeys = when (val keys = NookKeystore.remainingAliases()) {
            is Outcome.Success -> keys.value
            is Outcome.Failure -> return failure(ErrorCode.CRYPTO_KEYSTORE_FAILURE)
        }
        return Outcome.Success(WipeReport(remainingKeys, residue(), failedSteps))
    }

    /** Files and directories still present under every location the app writes to. O(entries). */
    fun residue(): Int = wipeRoots().sumOf { countEntries(it) } + preferenceNames().size

    /**
     * Every location app data can live in: no-backup, files, cache, the databases directory (all databases, not
     * only Nook's), `app_*` directories created by libraries, and app-specific directories on every external volume.
     * The code cache holds only compiled code and is left to the platform.
     */
    private fun wipeRoots(): List<File> {
        val dataDir = File(context.applicationInfo.dataDir)
        val libraryDirectories = dataDir.listFiles().orEmpty().filter { it.isDirectory && it.name.startsWith("app_") }
        return listOfNotNull(
            context.noBackupFilesDir,
            context.filesDir,
            context.cacheDir,
            databaseDirectory(),
        ) + libraryDirectories +
            context.externalCacheDirs.filterNotNull() +
            context.getExternalFilesDirs(null).filterNotNull()
    }

    private fun databaseDirectory(): File? = context.getDatabasePath(layout.databaseName).parentFile

    private fun preferenceNames(): List<String> {
        val directory = File(context.applicationInfo.dataDir, "shared_prefs")
        return directory.listFiles().orEmpty().map { it.name.removeSuffix(".xml") }
    }

    private fun countEntries(root: File): Int {
        var count = 0
        val pending = ArrayDeque<File>().apply { addAll(root.listFiles().orEmpty()) }
        while (pending.isNotEmpty()) {
            val entry = pending.removeLast()
            count++
            if (entry.isDirectory && !java.nio.file.Files.isSymbolicLink(entry.toPath())) {
                pending.addAll(entry.listFiles().orEmpty())
            }
        }
        return count
    }
}
