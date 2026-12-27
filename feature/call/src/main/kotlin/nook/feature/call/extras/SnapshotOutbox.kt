package nook.feature.call.extras

import nook.core.common.result.Outcome
import nook.core.rtc.CallView
import nook.core.rtc.PeerState
import nook.feature.call.mode.CallMode

/**
 * Where a consented snapshot goes (ADR-119): the vault and the conversation, nowhere else. feature:call never imports
 * feature:chat, so the app implements this over the chat's own attachment path, the same one as a photo taken with
 * Nook's camera: the still is re-encoded with its metadata stripped, written through the vault's encryption into
 * the vault only (never shared storage, a cache or a temporary file, CLAUDE.md rule 10), and offered to the partner
 * as a capture-protected attachment under the chat ratchet (rule 19).
 */
interface SnapshotOutbox {
    /** Whether the person has seen the first-media notice (INTIMATE_MEDIA_PROTECTION.md section 6). */
    suspend fun introSeen(): Boolean

    /** The person read the first-media notice and tapped "I understand". */
    suspend fun markIntroSeen()

    /**
     * Keeps [jpeg] (this phone's own still, turned by [rotationDegrees]) in the vault and sends it to the partner,
     * protected. Takes [jpeg] over: it is zeroed whatever happens. Never throws.
     */
    suspend fun send(jpeg: ByteArray, rotationDegrees: Int): Outcome<Unit>
}

/**
 * What this phone's call allows right now (ADR-119), from the room's view, the call's mode and whether the call screen
 * is in front of the person. Pure; O(1).
 */
data class CallExtrasGate(
    val inCall: Boolean = false,
    val mode: CallMode? = null,
    val covered: Boolean = false,
    val cameraOn: Boolean = false,
    /**
     * The call screen is on screen: its lifecycle is RESUMED and the phone is not in picture in picture. Only then can
     * the person see the countdown and its Stop (security review M1). [CallExtras] sets it from the screen.
     */
    val screenVisible: Boolean = false,
) {
    /**
     * Whether a snapshot may be offered at all: a connected call that is neither Private nor Sleep (ADR-096,
     * ADR-119) and not covered. The camera is checked separately, so the screen can say why.
     */
    val snapshotOffered: Boolean get() = inCall && mode != CallMode.Private && mode != CallMode.Sleep && !covered

    /**
     * Whether this phone may take part in a snapshot now: offered, its own camera is on, and the call screen is in
     * front of the person, so the countdown and its Stop are seen. Hidden (picture in picture, Home, another screen of
     * Nook) ends a snapshot under way at once.
     */
    val snapshotAllowed: Boolean get() = snapshotOffered && cameraOn && screenVisible

    /** Stickers and hold hands: any connected call but a Sleep call (whose screen floats nothing, ADR-096). */
    val liveAllowed: Boolean get() = inCall && mode != CallMode.Sleep

    companion object {
        fun of(view: CallView, mode: CallMode?): CallExtrasGate = CallExtrasGate(
            inCall = view.state == PeerState.Connected && view.connectedAtMillis != null,
            mode = mode,
            covered = view.covered,
            cameraOn = view.local.cameraOn,
        )
    }
}
