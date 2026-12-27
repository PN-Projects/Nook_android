package nook.feature.call.byhand

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.protocol.signaling.ManualCodeAssembler
import nook.core.signaling.manual.ManualOutbound
import nook.feature.call.ByHandView
import nook.feature.call.CallCoordinator
import javax.inject.Inject

/** How far the scanner got through a code shown in several QR parts (ADR-116). */
data class ScanProgress(val have: Int, val total: Int)

/** Why the partner's code was not taken, in words a person can act on (ADR-116). */
enum class CodeProblem {
    /** Older than about two minutes, or the clocks are far apart. */
    TooOld,

    /** This code was already read once. */
    AlreadyUsed,

    /** Not made by the partner's phone (or this phone's own code). */
    NotFromPartner,

    /** Not a whole Nook code: something was lost in copying. */
    Damaged,

    /** A real code from the partner, but not the one this step needs (for example their own old Answer). */
    WrongStep,

    /**
     * Signed by the partner's phone but it could not be opened: never an honest copying mistake, so it is counted as
     * a security event (review L-3) and the person is told to start over rather than try again.
     */
    Unsafe,

    /** Nook is locked or the call by hand ended. */
    Unavailable,

    /**
     * Read and verified, but the call has not answered yet (review round 2, L-2): not a refusal. Reading it again
     * could only say "already used", so the person is asked to wait; the screen moves on by itself if it is taken.
     */
    StillChecking,
    ;

    companion object {
        fun of(code: ErrorCode): CodeProblem = when (code) {
            ErrorCode.SIGNALING_TIMESTAMP_IMPLAUSIBLE, ErrorCode.SIGNALING_TIMESTAMP_OUT_OF_WINDOW -> TooOld
            ErrorCode.SIGNALING_REPLAY_REJECTED -> AlreadyUsed
            ErrorCode.SIGNALING_UNKNOWN_SENDER, ErrorCode.SIGNALING_SIGNATURE_INVALID -> NotFromPartner
            ErrorCode.PROTOCOL_MALFORMED, ErrorCode.PROTOCOL_OVERSIZE, ErrorCode.PROTOCOL_TRUNCATED,
            ErrorCode.PROTOCOL_UNSUPPORTED_VERSION,
            -> Damaged
            ErrorCode.PROTOCOL_INVALID_FIELD -> WrongStep
            ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID -> Unsafe
            ErrorCode.SIGNALING_WAIT_TIMEOUT -> StillChecking
            else -> Unavailable
        }
    }
}

/**
 * The code exchange of a call by hand (ADR-116): this phone's code as it is made, the scanner's progress through the
 * partner's QR parts, and why a code was refused. Reading a code only hands it to the room connection, which checks it
 * with the listening period's own opener, on the default dispatcher (never the main thread: ENGINEERING_STANDARDS.md).
 * The functions are called from the main thread.
 */
@HiltViewModel
class ByHandViewModel @Inject constructor(
    private val coordinator: CallCoordinator,
    private val dispatchers: DispatcherProvider,
) : ViewModel() {
    /** The role, this phone's code and whether the partner's code was read; null before the exchange exists. */
    val byHand: StateFlow<ByHandView?> = coordinator.byHand

    private val assembler = ManualCodeAssembler()
    private val scanState = MutableStateFlow<ScanProgress?>(null)
    private val problemState = MutableStateFlow<CodeProblem?>(null)

    /** Parts read by the scanner so far, while it is open; null before the first part. */
    val scanProgress: StateFlow<ScanProgress?> = scanState.asStateFlow()

    /** Why the last code read was refused, until the next try. */
    val codeProblem: StateFlow<CodeProblem?> = problemState.asStateFlow()

    init {
        // A new exchange (or none) starts clean: nothing said about an earlier one's codes stays on screen.
        viewModelScope.launch {
            coordinator.byHand.collect { view ->
                if (view == null || (view.code == ManualOutbound.Waiting && !view.partnerCodeRead)) {
                    problemState.value = null
                    scanState.value = null
                }
                // A code taken after "still checking" (review round 2, L-2): nothing is left to wait for.
                if (view?.partnerCodeRead == true) problemState.compareAndSet(CodeProblem.StillChecking, null)
            }
        }
    }

    /** The scanner opens: parts of an earlier read are forgotten. */
    fun startScan() {
        assembler.reset()
        scanState.value = null
        problemState.value = null
    }

    /**
     * One QR text the scanner read. True when a whole code was read (taken or refused, see [codeProblem]), so the
     * scanner can close; QR codes that are not Nook codes are ignored. O(part) per call, O(code) once complete.
     */
    fun scanned(text: String): Boolean = when (val result = assembler.offer(text)) {
        is ManualCodeAssembler.Result.Progress -> {
            scanState.value = ScanProgress(result.have, result.total)
            false
        }
        is ManualCodeAssembler.Result.Ignored -> false
        is ManualCodeAssembler.Result.Complete -> {
            scanState.value = null
            read { coordinator.readCode(envelope = result.envelope) }
            true
        }
    }

    /** The partner's code as pasted text (copied, so a later edit of the field cannot change what is read). */
    fun readPasted(text: CharSequence) {
        val pasted = text.toString()
        read { coordinator.readCode(text = pasted) }
    }

    private fun read(open: suspend () -> ErrorCode?) {
        viewModelScope.launch(dispatchers.default) {
            problemState.value = open()?.let(CodeProblem::of)
            // Taken in the moment between "still checking" and this write: the collector above has already run.
            if (coordinator.byHand.value?.partnerCodeRead == true) {
                problemState.compareAndSet(CodeProblem.StillChecking, null)
            }
        }
    }

    /** Cancel: ends the call by hand on this phone. */
    fun cancel() = coordinator.hangup()
}
