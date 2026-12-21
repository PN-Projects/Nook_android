package nook.feature.pairing

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NetworkStatus
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.designsystem.secure.SensitiveClipboard
import nook.feature.pairing.ui.QrCodes
import javax.inject.Inject

/** Why an invitation or join attempt did not start; each has its own sentence on screen. */
enum class PairingProblem {
    Invalid,
    Expired,
    Used,
    OwnInvitation,
    NewerVersion,
    Revoked,
    AlreadyPaired,
    ImageUnreadable,
    NoCodeInImage,
    Unexpected,
}

/** UI state outside the coordinator's phase. Nothing here is saved to instance state. */
data class PairingUiState(
    val busy: Boolean = false,
    val problem: PairingProblem? = null,
    /** True while the "different partner" dialog is open (CRYPTO_IDENTITY_CHANGED, ADR-045 item 3). */
    val confirmReplace: Boolean = false,
    /** Set by image import: the code read from the picture, for the join field to take. */
    val importedCode: String? = null,
) {
    // The imported code carries the pairing secret: never in a log or a crash message.
    override fun toString(): String =
        "PairingUiState(busy=$busy, problem=$problem, confirmReplace=$confirmReplace, imported=${importedCode != null})"
}

/**
 * The pairing screens' state holder. The invitation text the person types or imports lives only in memory (the
 * composable keeps it with `remember`, never `rememberSaveable`), because it carries the pairing secret.
 */
@HiltViewModel
class PairingViewModel @Inject constructor(
    private val coordinator: PairingCoordinator,
    private val clock: NookClock,
    private val dispatchers: DispatcherProvider,
    network: NetworkStatus,
    @ApplicationContext private val context: Context,
) : ViewModel() {
    private val ui = MutableStateFlow(PairingUiState())
    private var pendingReplaceText: String? = null

    val phase: StateFlow<PairingPhase> = coordinator.phase
    val state: StateFlow<PairingUiState> = ui.asStateFlow()

    /** "You're offline" or "can't reach the helpers" while a phase waits on the network (ADR-051). */
    val notice: StateFlow<ConnectionNotice> = connectionNotices(
        waiting = coordinator.phase.map { it.waitsOnHelpers() },
        online = network.online,
        helpersConnected = coordinator.helpersConnected,
    ).stateIn(viewModelScope, SharingStarted.WhileSubscribed(NOTICE_STOP_MILLIS), ConnectionNotice.None)

    init {
        // ADR-046 item 3: the copied invitation is cleared once it can no longer be used. Locking is not the end of
        // an invitation (it resumes on unlock), and the person copies it precisely to leave for a messenger.
        viewModelScope.launch {
            var inviting = false
            coordinator.phase.collect { phase ->
                when (phase) {
                    is PairingPhase.Inviting -> inviting = true
                    // Locking forgets any invitation text held for the join screen (it carries the secret).
                    PairingPhase.Locked -> forgetSecrets()
                    else -> if (inviting) {
                        inviting = false
                        SensitiveClipboard.clearIfOurs(context)
                    }
                }
            }
        }
    }

    fun nowMillis(): Long = clock.nowEpochMillis()

    fun invite() = act { coordinator.createInvitation() }

    fun join(text: String) = act {
        val outcome = coordinator.join(text)
        if (outcome is Outcome.Failure && outcome.error.code == ErrorCode.CRYPTO_IDENTITY_CHANGED) {
            pendingReplaceText = text
            ui.value = ui.value.copy(confirmReplace = true)
            Outcome.Unit
        } else {
            outcome
        }
    }

    /** The person chose to replace their current partner: revokes first, then joins (ADR-045 item 3). */
    fun replaceAndJoin() = act {
        val text = pendingReplaceText
        pendingReplaceText = null
        ui.value = ui.value.copy(confirmReplace = false)
        if (text == null) Outcome.Unit else coordinator.join(text, replacePartner = true)
    }

    fun keepPartner() {
        pendingReplaceText = null
        ui.value = ui.value.copy(confirmReplace = false)
    }

    fun importImage(resolver: ContentResolver, uri: Uri) = act(::imageProblemFor) {
        when (val decoded = QrCodes.decode(resolver, uri, dispatchers.default)) {
            is Outcome.Success -> {
                ui.value = ui.value.copy(importedCode = decoded.value)
                Outcome.Unit
            }
            is Outcome.Failure -> decoded
        }
    }

    fun importedCodeTaken() {
        ui.value = ui.value.copy(importedCode = null)
    }

    fun clearProblem() {
        ui.value = ui.value.copy(problem = null)
    }

    fun copyInvitation(code: String) = SensitiveClipboard.copy(context, code)

    fun confirmMatch() = act {
        coordinator.confirmMatch()
        Outcome.Unit
    }

    fun rejectMatch() = act {
        coordinator.rejectMatch()
        Outcome.Unit
    }

    fun cancel() = act {
        coordinator.cancel()
        Outcome.Unit
    }

    fun dismiss() = act {
        coordinator.dismiss()
        Outcome.Unit
    }

    private fun act(problem: (ErrorCode) -> PairingProblem = ::problemFor, block: suspend () -> Outcome<Unit>) {
        if (ui.value.busy) return
        ui.value = ui.value.copy(busy = true, problem = null)
        viewModelScope.launch {
            val outcome = block()
            val shown = (outcome as? Outcome.Failure)?.let { problem(it.error.code) }
            ui.value = ui.value.copy(busy = false, problem = shown)
        }
    }

    private fun forgetSecrets() {
        pendingReplaceText = null
        ui.value = ui.value.copy(importedCode = null, confirmReplace = false)
    }

    override fun onCleared() {
        pendingReplaceText = null
    }

    companion object {
        private const val NOTICE_STOP_MILLIS = 5_000L

        /** Error code to the sentence the person sees. Total over every code. */
        fun problemFor(code: ErrorCode): PairingProblem = when (code) {
            ErrorCode.SIGNALING_INVITATION_INVALID -> PairingProblem.Invalid
            ErrorCode.SIGNALING_INVITATION_EXPIRED -> PairingProblem.Expired
            ErrorCode.SIGNALING_INVITATION_USED -> PairingProblem.Used
            ErrorCode.SIGNALING_INVITATION_SELF -> PairingProblem.OwnInvitation
            ErrorCode.PROTOCOL_UNSUPPORTED_VERSION -> PairingProblem.NewerVersion
            ErrorCode.PEER_REVOKED -> PairingProblem.Revoked
            ErrorCode.PEER_ALREADY_PAIRED -> PairingProblem.AlreadyPaired
            else -> PairingProblem.Unexpected
        }

        /** Image import: no QR code found, or the picture itself could not be read within bounds. */
        fun imageProblemFor(code: ErrorCode): PairingProblem = when (code) {
            ErrorCode.SIGNALING_INVITATION_INVALID -> PairingProblem.NoCodeInImage
            else -> PairingProblem.ImageUnreadable
        }
    }
}
