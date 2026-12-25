package nook.feature.restore

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.warn
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.crypto.SecretBytes
import nook.core.crypto.archive.ArchiveCipher
import nook.core.crypto.buddy.BuddyPassphrase
import nook.core.crypto.buddy.BuddySecretKind
import nook.core.crypto.buddy.RecoveryCode
import nook.core.history.buddy.BuddyEngine
import nook.core.history.buddy.BuddyLimits
import nook.core.history.buddy.BuddyMerged
import nook.core.history.buddy.BuddyStatus
import nook.core.storage.StorageSession
import javax.inject.Inject

/** Turning buddy backup on (ADR-104 item 2): what the person is doing right now. */
sealed interface BuddySetup {
    data object None : BuddySetup

    /** Choosing what the backup carries, before a code or passphrase exists. */
    data class Choosing(val parts: Int) : BuddySetup

    /** The recovery code on screen, once; [grouped] is "XXXX-XXXX-…". */
    data class Showing(val grouped: String, val parts: Int) : BuddySetup {
        override fun toString(): String = "Showing(redacted)"
    }

    /** The person types the code back once. */
    data class Confirming(val parts: Int) : BuddySetup

    /** A passphrase instead of a code. */
    data class Passphrase(val parts: Int) : BuddySetup

    /** Deriving the key (about a second) and saving the choice. */
    data object Working : BuddySetup
    data class Failed(val code: ErrorCode) : BuddySetup
}

/** Opening a fetched backup (ADR-104 item 8). */
sealed interface BuddyOpening {
    data object Idle : BuddyOpening
    data object Working : BuddyOpening
    data class Done(val merged: BuddyMerged) : BuddyOpening
    data class Failed(val code: ErrorCode) : BuddyOpening
}

/**
 * The buddy backup section's work (ADR-104). The recovery code exists only in this view model between its making and
 * its confirmation, and is closed (zeroed) on every exit: confirmed, cancelled, the screen gone, or content hidden by
 * the lock. It is never stored or logged; the engine keeps only the key derived from it, sealed under the vault key.
 * A typed code or passphrase becomes zeroable bytes at once and is closed after its one use.
 */
@HiltViewModel
class BuddyViewModel @Inject constructor(
    private val engine: BuddyEngine,
    private val random: SecureRandomSource,
    storage: StorageSession,
    private val dispatchers: DispatcherProvider,
    /** Failure codes only (rule 2). */
    private val logger: NookLogger,
) : ViewModel() {
    val status: StateFlow<BuddyStatus> = engine.status

    private val setupFlow = MutableStateFlow<BuddySetup>(BuddySetup.None)
    val setup: StateFlow<BuddySetup> = setupFlow.asStateFlow()

    private val openingFlow = MutableStateFlow<BuddyOpening>(BuddyOpening.Idle)
    val opening: StateFlow<BuddyOpening> = openingFlow.asStateFlow()

    private var code: RecoveryCode? = null
    private var job: Job? = null

    init {
        viewModelScope.launch {
            // The lock screen ends a setup in progress: the code on screen is dropped (security review M3 pattern).
            storage.contentShown.collect { shown -> if (!shown) cancelSetup() }
        }
    }

    /** After a fresh device credential or biometric check (the screen asks first). */
    fun startSetup() {
        cancelSetup()
        setupFlow.value = BuddySetup.Choosing(BuddyLimits.ALL_PARTS)
    }

    fun chooseParts(settings: Boolean, stickers: Boolean) {
        val current = setupFlow.value as? BuddySetup.Choosing ?: return
        setupFlow.value = current.copy(parts = parts(settings, stickers))
    }

    /** Makes the recovery code and shows it, once. */
    fun useCode() {
        val parts = (setupFlow.value as? BuddySetup.Choosing)?.parts?.takeIf { it != 0 } ?: return
        code?.close()
        val made = RecoveryCode.generate(random)
        code = made
        setupFlow.value = BuddySetup.Showing(made.grouped(), parts)
    }

    fun usePassphrase() {
        val parts = (setupFlow.value as? BuddySetup.Choosing)?.parts?.takeIf { it != 0 } ?: return
        setupFlow.value = BuddySetup.Passphrase(parts)
    }

    /** The person wrote the code down: it leaves the screen and is typed back once. */
    fun codeWritten() {
        val showing = setupFlow.value as? BuddySetup.Showing ?: return
        setupFlow.value = BuddySetup.Confirming(showing.parts)
    }

    /** False when [typed] is not the code shown (nothing changes; the person may type again). */
    fun confirmCode(typed: CharSequence): Boolean {
        val confirming = setupFlow.value as? BuddySetup.Confirming ?: return false
        val made = code ?: return false
        val parsed = (RecoveryCode.parse(typed) as? Outcome.Success)?.value ?: return false
        val same = parsed.use { made.matches(it) }
        if (!same) return false
        code = null
        enable(BuddySecretKind.RecoveryCode, confirming.parts) { made.use { it.secret() } }
        return true
    }

    /**
     * False when the passphrase does not meet buddy backup's stricter rule (nothing is kept): the partner's phone
     * holds the copy, so a guessable passphrase is not enough ([BuddyPassphrase], ADR-104 item 2).
     */
    fun submitPassphrase(text: CharSequence): Boolean {
        val asking = setupFlow.value as? BuddySetup.Passphrase ?: return false
        val secret = (BuddyPassphrase.derive(text) as? Outcome.Success)?.value ?: return false
        enable(BuddySecretKind.Passphrase, asking.parts) { secret }
        return true
    }

    private fun enable(kind: BuddySecretKind, parts: Int, secret: () -> SecretBytes) {
        if (job?.isActive == true) return
        setupFlow.value = BuddySetup.Working
        val bytes = secret()
        job = viewModelScope.launch {
            val result = try {
                withContext(dispatchers.io) { engine.enable(kind, bytes, parts) }
            } finally {
                bytes.close()
            }
            setupFlow.value = when (result) {
                is Outcome.Success -> BuddySetup.None
                is Outcome.Failure -> {
                    logger.warn(TAG, ENABLE_FAILED, result.error)
                    BuddySetup.Failed(result.error.code)
                }
            }
        }
    }

    fun cancelSetup() {
        code?.close()
        code = null
        if (setupFlow.value !is BuddySetup.Working) setupFlow.value = BuddySetup.None
    }

    fun setParts(settings: Boolean, stickers: Boolean) = command { engine.setParts(parts(settings, stickers)) }

    fun turnOff() = command { engine.disable() }

    fun sendAgain() = command { engine.sendAgain() }

    fun deleteKept() = command { engine.deleteKept() }

    fun giveBack() = command { engine.giveBack() }

    fun askBack() = command { engine.askBack() }

    fun forgetFetched() = command {
        openingFlow.value = BuddyOpening.Idle
        engine.forgetFetched()
    }

    /** Opens the fetched backup with what the person typed: a recovery code, or a passphrase for [kind] Passphrase. */
    fun open(typed: CharSequence, kind: BuddySecretKind?): Boolean {
        if (job?.isActive == true) return false
        val secret = when (kind) {
            BuddySecretKind.Passphrase -> (ArchiveCipher.passphrase(typed) as? Outcome.Success)?.value
            else -> (RecoveryCode.parse(typed) as? Outcome.Success)?.value?.use { it.secret() }
        }
        if (secret == null) {
            openingFlow.value = BuddyOpening.Failed(ErrorCode.STORAGE_ARCHIVE_UNREADABLE)
            return false
        }
        openingFlow.value = BuddyOpening.Working
        job = viewModelScope.launch {
            val result = try {
                withContext(dispatchers.io) { engine.restore(secret) }
            } finally {
                secret.close()
            }
            openingFlow.value = when (result) {
                is Outcome.Success -> BuddyOpening.Done(result.value)
                is Outcome.Failure -> {
                    logger.warn(TAG, OPEN_FAILED, result.error)
                    BuddyOpening.Failed(result.error.code)
                }
            }
        }
        return true
    }

    fun openingSeen() {
        if (openingFlow.value !is BuddyOpening.Working) openingFlow.value = BuddyOpening.Idle
    }

    private fun command(block: suspend () -> Outcome<Unit>) {
        viewModelScope.launch {
            val result = withContext(dispatchers.io) { block() }
            if (result is Outcome.Failure) logger.warn(TAG, COMMAND_FAILED, result.error)
        }
    }

    override fun onCleared() {
        code?.close()
        code = null
    }

    companion object {
        fun parts(settings: Boolean, stickers: Boolean): Int =
            (if (settings) BuddyLimits.PART_SETTINGS else 0) or (if (stickers) BuddyLimits.PART_STICKERS else 0)

        private val TAG = LogTag.of("Buddy")
        private val ENABLE_FAILED = LogEvent.of("buddy.enableFailed")
        private val OPEN_FAILED = LogEvent.of("buddy.openFailed")
        private val COMMAND_FAILED = LogEvent.of("buddy.commandFailed")
    }
}
