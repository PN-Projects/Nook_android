package nook.feature.restore

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.error.NookError
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.warn
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.PickerTrips
import nook.core.common.result.Outcome
import nook.core.crypto.SecretBytes
import nook.core.crypto.archive.ArchiveCipher
import nook.core.history.archive.ArchiveExporter
import nook.core.history.archive.ArchiveImporter
import nook.core.history.archive.ArchiveProgress
import nook.core.history.archive.ArchiveReport
import nook.core.history.archive.ArchiveStaging
import nook.core.history.archive.ArchiveSummary
import nook.core.history.archive.CheckedArchive
import nook.core.history.archive.EarlierHistory
import nook.core.history.archive.EarlierMessage
import nook.core.storage.StorageSession
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import javax.inject.Inject

/** Where the archive screen is (ADR-082). */
sealed interface ArchiveState {
    data object Idle : ArchiveState

    /** Deriving the key or writing: [progress] null while the key is derived. */
    data class Exporting(val progress: ArchiveProgress?) : ArchiveState

    /** Written; [omitted] rows were left out because the format cannot hold them as stored. */
    data class Exported(val messages: Long, val fileBytes: Long, val omitted: Long) : ArchiveState

    /** Pass one: reading and checking the whole file; nothing is written. */
    data class Checking(val progress: ArchiveProgress?) : ArchiveState

    /** Pass one passed; the person confirms before anything is applied. */
    data class Ready(val summary: ArchiveSummary) : ArchiveState
    data class Importing(val progress: ArchiveProgress?) : ArchiveState
    data class Imported(val report: ArchiveReport) : ArchiveState
    data class Failed(val code: ErrorCode, val export: Boolean) : ArchiveState
}

/**
 * The archive screen's work (ADR-082): export to a document the person created, and import from one they picked, in
 * two passes. The passphrase is held as zeroable bytes only between its entry and the end of the work, and the
 * checked archive (its key and staged copy) only between the two passes: it is closed on every exit, when the screen
 * goes away, when storage locks, and after [READY_TIMEOUT_MILLIS] unconfirmed (security review M3). Work runs on the
 * IO dispatcher and is cancelled when the screen's view model goes away; one job at a time.
 */
@HiltViewModel
class ArchiveViewModel @Inject constructor(
    private val exporter: ArchiveExporter,
    private val importer: ArchiveImporter,
    private val earlier: EarlierHistory,
    private val staging: ArchiveStaging,
    storage: StorageSession,
    private val dispatchers: DispatcherProvider,
    /** The system save and open screens are one trip within Nook (ADR-077): the lock waits for the person's return. */
    private val trips: PickerTrips,
    /** Failure codes only (no file, name or count): enough to tell a failure's kind apart (rule 2). */
    private val logger: NookLogger,
) : ViewModel() {
    private val stateFlow = MutableStateFlow<ArchiveState>(ArchiveState.Idle)
    val state: StateFlow<ArchiveState> = stateFlow.asStateFlow()

    private val earlierCountFlow = MutableStateFlow(0L)
    val earlierCount: StateFlow<Long> = earlierCountFlow.asStateFlow()

    private var passphrase: SecretBytes? = null
    private var checked: CheckedArchive? = null
    private var job: Job? = null
    private var expiry: Job? = null

    init {
        refreshEarlier()
        viewModelScope.launch {
            // The lock screen ends the passphrase and any export or import, also while a delivery hold keeps storage
            // open behind it (ADR-084 item 3, security review round 3 L2).
            storage.contentShown.collect { shown -> if (!shown) reset() }
        }
    }

    /** Until a cancelled job has finished, so its cleanup never races new work on the staged copy. */
    val busy: Boolean get() = job?.isCompleted == false

    /** Call immediately before launching the system save or open screen. */
    fun pickerOpening() = trips.opening()

    /** Call from the save or open screen's result, whatever it is. */
    fun pickerReturned() = trips.returned()

    /** Accepts [text] as the passphrase; false (and nothing kept) when it is too short or too long. */
    fun setPassphrase(text: CharSequence): Boolean {
        clearPassphrase()
        val accepted = ArchiveCipher.passphrase(text)
        passphrase = (accepted as? Outcome.Success)?.value
        return passphrase != null
    }

    fun clearPassphrase() {
        passphrase?.close()
        passphrase = null
    }

    /** Writes the archive into [uri] (a document the person just created); a failure deletes the document. */
    fun export(resolver: ContentResolver, uri: Uri) {
        val secret = passphrase ?: return
        passphrase = null
        if (busy) {
            // Nothing is kept for a request that cannot run: the passphrase is zeroed, the empty document deleted
            // (security re-review L-a).
            secret.close()
            viewModelScope.launch { withContext(dispatchers.io) { deleteQuietly(resolver, uri) } }
            return
        }
        stateFlow.value = ArchiveState.Exporting(null)
        job = viewModelScope.launch {
            val outcome = try {
                withContext(dispatchers.io) {
                    secret.use {
                        // A provider may commit the document on close, so a close failure is a failed export.
                        opened {
                            resolver.openOutputStream(uri, "wt")?.use { out ->
                                exporter.export(it, out) { progress ->
                                    stateFlow.value = ArchiveState.Exporting(progress)
                                }
                            }
                        } ?: Outcome.Failure(NookError(ErrorCode.STORAGE_IO))
                    }
                }
            } catch (cancelled: CancellationException) {
                // A cancelled export leaves no half-written archive behind.
                withContext(NonCancellable + dispatchers.io) { deleteQuietly(resolver, uri) }
                throw cancelled
            }
            stateFlow.value = when (outcome) {
                is Outcome.Success -> with(outcome.value) {
                    ArchiveState.Exported(counts.messages, counts.fileBytes, omitted)
                }
                is Outcome.Failure -> {
                    logger.warn(TAG, EXPORT_FAILED, outcome.error)
                    withContext(dispatchers.io) { deleteQuietly(resolver, uri) }
                    ArchiveState.Failed(outcome.error.code, export = true)
                }
            }
        }
    }

    /** Pass one over the document at [uri]: reads and checks it all, writes nothing. */
    fun check(resolver: ContentResolver, uri: Uri) {
        val secret = passphrase ?: return
        passphrase = null
        if (busy) {
            secret.close()
            return
        }
        closeChecked()
        stateFlow.value = ArchiveState.Checking(null)
        job = viewModelScope.launch {
            // A checked archive that arrives just as the job is cancelled (storage locked, screen gone) is closed
            // here, so its key is zeroed and its staged copy deleted (security re-review M-2).
            val arrived = AtomicReference<CheckedArchive?>(null)
            try {
                val length = withContext(dispatchers.io) { sizeOf(resolver, uri) }
                val outcome = withContext(dispatchers.io) {
                    importer.check(secret, length, { open(resolver, uri) }, staging) { p ->
                        stateFlow.value = ArchiveState.Checking(p)
                    }.also { if (it is Outcome.Success) arrived.set(it.value) }
                }
                stateFlow.value = when (outcome) {
                    is Outcome.Success -> {
                        checked = arrived.getAndSet(null)
                        expiry = viewModelScope.launch {
                            delay(READY_TIMEOUT_MILLIS)
                            if (stateFlow.value is ArchiveState.Ready) reset()
                        }
                        ArchiveState.Ready(outcome.value.summary)
                    }
                    is Outcome.Failure -> {
                        logger.warn(TAG, CHECK_FAILED, outcome.error)
                        ArchiveState.Failed(outcome.error.code, export = false)
                    }
                }
            } finally {
                secret.close()
                arrived.getAndSet(null)?.close()
            }
        }
    }

    /** Pass two, after the person confirmed the summary. */
    fun apply() {
        val archive = checked ?: return
        if (busy) return
        // The job owns the archive from here and closes it once its work has stopped, so a lock or reset never
        // closes a key still in use (protocol re-review L-2).
        closeChecked(keep = true)
        stateFlow.value = ArchiveState.Importing(null)
        job = viewModelScope.launch {
            try {
                val outcome = withContext(dispatchers.io) {
                    importer.apply(archive) { p -> stateFlow.value = ArchiveState.Importing(p) }
                }
                stateFlow.value = when (outcome) {
                    is Outcome.Success -> ArchiveState.Imported(outcome.value)
                    is Outcome.Failure -> {
                        logger.warn(TAG, IMPORT_FAILED, outcome.error)
                        ArchiveState.Failed(outcome.error.code, export = false)
                    }
                }
                refreshEarlier()
            } finally {
                archive.close()
            }
        }
    }

    /** Back to the start; work in progress is cancelled (an export's partial document is then deleted by its job). */
    fun reset() {
        job?.cancel()
        closeChecked()
        clearPassphrase()
        stateFlow.value = ArchiveState.Idle
    }

    suspend fun earlierPage(before: EarlierMessage?, limit: Int): List<EarlierMessage>? =
        (earlier.page(before, limit) as? Outcome.Success)?.value

    private fun refreshEarlier() {
        viewModelScope.launch { (earlier.count() as? Outcome.Success)?.value?.let { earlierCountFlow.value = it } }
    }

    /** Drops the checked archive, closing it unless [keep] (its new owner closes it). */
    private fun closeChecked(keep: Boolean = false) {
        expiry?.cancel()
        expiry = null
        if (!keep) checked?.close()
        checked = null
    }

    override fun onCleared() {
        closeChecked()
        clearPassphrase()
    }

    private fun open(resolver: ContentResolver, uri: Uri) =
        resolver.openInputStream(uri) ?: throw FileNotFoundException("no stream")

    private inline fun <T> opened(block: () -> T?): T? = try {
        block()
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    private fun sizeOf(resolver: ContentResolver, uri: Uri): Long? = opened {
        resolver.openFileDescriptor(uri, "r")?.use { it.statSize.takeIf { size -> size >= 0 } }
    }

    private fun deleteQuietly(resolver: ContentResolver, uri: Uri) {
        opened { DocumentsContract.deleteDocument(resolver, uri) }
    }

    private companion object {
        /** A checked archive waits this long for confirmation, then its key and staged copy are dropped. */
        const val READY_TIMEOUT_MILLIS = 10L * 60 * 1000
        val TAG = LogTag.of("Archive")
        val EXPORT_FAILED = LogEvent.of("archive.exportFailed")
        val CHECK_FAILED = LogEvent.of("archive.checkFailed")
        val IMPORT_FAILED = LogEvent.of("archive.importFailed")
    }
}
