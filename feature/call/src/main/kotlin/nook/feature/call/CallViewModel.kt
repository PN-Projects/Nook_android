package nook.feature.call

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.protocol.overlay.ReactionKind
import nook.core.rtc.CallEnd
import nook.core.rtc.CallView
import nook.core.rtc.PeerState
import nook.core.rtc.overlay.LiveReaction
import nook.core.rtc.overlay.LiveReactions
import nook.core.rtc.webrtc.CallVideo
import nook.core.stickers.ui.StickerCache
import nook.feature.call.extras.CallExtras
import nook.feature.call.mode.CallConsentGate
import nook.feature.call.mode.CallModeOption
import nook.feature.call.mode.CallModeState
import nook.feature.call.mode.CallModes
import nook.feature.call.mode.SleepTimerOption
import nook.feature.call.notes.CallNoteActions
import nook.feature.call.notes.CallNotes
import javax.inject.Inject
import kotlin.time.Duration.Companion.seconds

/** What the room shows about the call: nothing, an incoming call, the call itself, or how the last one ended. */
enum class CallPresence { None, Incoming, InCall }

/** A calm sentence about how the last attempt ended, or null when there is nothing to say. */
enum class CallNotice {
    NoAnswer, Declined, Busy, Ended, TimeLimit, Incompatible, Unreachable, NoPath, Unverified, Security, MediaSecurity,
    Generic;

    companion object {
        fun of(view: CallView): CallNotice? = when {
            view.state.isActive() -> null
            view.securityAlert && view.error == ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED -> MediaSecurity
            view.securityAlert -> Security
            view.lastEnd == CallEnd.Incompatible || view.error == ErrorCode.PEER_INCOMPATIBLE_VERSION -> Incompatible
            view.state == PeerState.Failed -> failure(view.error)
            else -> ending(view.lastEnd)
        }

        private fun failure(error: ErrorCode?): CallNotice = when (error) {
            ErrorCode.PEER_UNVERIFIED -> Unverified
            ErrorCode.PEER_ICE_TIMEOUT -> NoPath
            ErrorCode.SIGNALING_WAIT_TIMEOUT, ErrorCode.SIGNALING_ALL_BROKERS_DOWN,
            ErrorCode.SIGNALING_RATE_LIMITED -> Unreachable
            else -> Generic
        }

        private fun ending(end: CallEnd): CallNotice? = when (end) {
            CallEnd.NoAnswer -> NoAnswer
            CallEnd.PartnerDeclined -> Declined
            CallEnd.PartnerBusy -> Busy
            CallEnd.PartnerHungUp -> Ended
            CallEnd.TimeLimit -> TimeLimit
            CallEnd.Failed -> Generic
            CallEnd.Incompatible -> Incompatible
            CallEnd.None, CallEnd.YouHungUp -> null
        }
    }
}

internal fun PeerState.isActive(): Boolean = this != PeerState.Idle && this != PeerState.Failed

fun CallView.presence(): CallPresence = when {
    state.isActive() -> CallPresence.InCall
    incomingCall -> CallPresence.Incoming
    else -> CallPresence.None
}

/** The call screen's view model: the room connection's state and the person's actions, nothing else. */
@HiltViewModel
class CallViewModel @Inject constructor(
    private val coordinator: CallCoordinator,
    val video: CallVideo,
    private val live: LiveReactions,
    private val modes: CallModes,
    private val notes: CallNotes,
    /** The consented snapshot, stickers over video and hold hands (ADR-119). */
    val extras: CallExtras,
    /** Decrypted stickers in bounded memory, for stickers over video (never sensitive ones, ADR-119). */
    val stickerCache: StickerCache,
    consent: CallConsentGate,
) : ViewModel() {
    val view: StateFlow<CallView> = coordinator.view

    /** ADR-121: true while an outside consent hold (an Intimacy call paused) keeps both pictures off. */
    val veiled: StateFlow<Boolean> = consent.veiled

    /** The call's Date Mode on this phone (ADR-096); never sent. */
    val mode: StateFlow<CallModeState> = modes.state

    /** Live reactions over the call (ADR-090): mine as they leave, the partner's as they arrive. Never stored. */
    val reactions: SharedFlow<LiveReaction> get() = live.reactions

    /** Whether the partner can see a reaction sent now; the tray shows only then. */
    val reactionsAvailable: StateFlow<Boolean> get() = live.available

    /** At most one press-and-hold stream at a time; a new one replaces it. */
    private var stream: Job? = null
    private val dismissed = MutableStateFlow(false)

    /** How the last attempt ended, until the person closes the notice or calls again. */
    val notice: StateFlow<CallNotice?> = combine(view, dismissed) { current, closed ->
        if (current.state.isActive()) dismissed.value = false
        if (closed && !current.state.isActive()) null else CallNotice.of(current)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), null)

    fun dismissNotice() {
        dismissed.value = true
    }

    /** Calls, or joins a ringing call. Without the camera permission the call starts with the camera off. */
    fun callOrJoin(cameraGranted: Boolean) {
        if (!cameraGranted) coordinator.setCamera(false)
        coordinator.call()
    }

    /**
     * The conversation header's voice and video buttons (ADR-074 item 2): a voice call starts with the camera off,
     * a video call with it on when the camera permission was granted. Joins a ringing call the same way.
     */
    fun startCall(video: Boolean, cameraGranted: Boolean) =
        modes.place(if (video) CallModeOption.Video else CallModeOption.Voice, cameraGranted)

    /** The mode chooser (ADR-096): calls, or joins a ringing call, in [option]'s mode. Movie night is not a call. */
    fun startMode(option: CallModeOption, cameraGranted: Boolean) = modes.place(option, cameraGranted)

    /** Private for the rest of this call (never off until it ends). */
    fun makePrivate() = modes.makePrivate()

    fun setSleepTimer(option: SleepTimerOption) = modes.setSleepTimer(option)

    /** ADR-114: the call note editor's actions; "Note" is offered in a running Standard call only. */
    val noteActions: CallNoteActions get() = notes

    /** Milliseconds left on the Sleep timer, or null without one. */
    fun sleepRemaining(): Long? = modes.sleepRemaining()

    /**
     * "Can't reach the meeting point" (ADR-116): listening, with no broker connected for 20 seconds (the grace
     * UX_SPEC.md section 3.2 uses for the helpers). Clears as soon as one connects.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val meetingPointUnreachable: StateFlow<Boolean> = coordinator.brokersUnreachable
        .transformLatest { down ->
            emit(false)
            if (down) {
                delay(MEETING_POINT_GRACE)
                emit(true)
            }
        }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MILLIS), false)

    /** Connect by hand (ADR-116): without the camera permission the call starts with the camera off. */
    fun connectByHand(cameraGranted: Boolean) {
        if (!cameraGranted) coordinator.setCamera(false)
        coordinator.connectByHand()
    }

    fun decline() = coordinator.decline()

    fun hangup() = coordinator.hangup()

    fun toggleMicrophone() = coordinator.setMicrophone(!view.value.local.microphoneOn)

    fun toggleCamera() = coordinator.setCamera(!view.value.local.cameraOn)

    fun switchCamera() = coordinator.switchCamera()

    fun toggleSpeaker() = coordinator.setSpeakerphone(!view.value.speakerphone)

    fun toggleCover() = coordinator.setCovered(!view.value.covered)

    /** "Cover and lock now" (FR-MEDIA-16): camera and microphone off before the app locks; harmless with no call. */
    fun cover() = coordinator.setCovered(true)

    fun toggleLowData() = coordinator.setLowData(!view.value.lowData)

    /** A tap in the tray ([code] as in PROTOCOL.md section 9): throttled and best effort, its answer is not shown. */
    fun react(code: Int) {
        val kind = ReactionKind.fromId(code) ?: return
        viewModelScope.launch { live.send(kind) }
    }

    /** Press and hold in the tray: a short, bounded stream of one reaction. */
    fun reactStream(code: Int) {
        val kind = ReactionKind.fromId(code) ?: return
        stream?.cancel()
        stream = viewModelScope.launch { live.stream(kind) }
    }

    private companion object {
        const val STOP_TIMEOUT_MILLIS = 5_000L
        val MEETING_POINT_GRACE = 20.seconds
    }
}
