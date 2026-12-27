package nook.core.signaling.manual

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.signaling.DecodedSignal
import nook.core.protocol.signaling.IceCandidate
import nook.core.protocol.signaling.ManualCode
import nook.core.protocol.signaling.SessionDescription
import nook.core.protocol.signaling.SignalingBodies
import nook.core.protocol.signaling.SignalingMessage
import nook.core.signaling.SessionNonce
import nook.core.signaling.SignalingOpener
import nook.core.signaling.SignalingSealer
import nook.core.signaling.VerifiedSignal
import java.io.Closeable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** What this phone's side of a manual exchange shows (ADR-116). Never holds a key: the code is sealed and signed. */
sealed interface ManualOutbound {
    /** Nothing to show yet: the session has not made its description. */
    data object Waiting : ManualOutbound

    /** The description exists and candidates are being gathered (at most the gathering timeout). */
    data object Gathering : ManualOutbound

    /**
     * The code to give the partner: [text] to copy or share, [qr] to show (one code, or its parts in order).
     * [sealedAtMillis] is the envelope's timestamp: the partner's phone accepts it for about two minutes.
     */
    class Ready(val text: String, val qr: List<String>, val sealedAtMillis: Long) : ManualOutbound {
        override fun toString(): String = "Ready(parts=${qr.size})"
    }

    /** The code could not be made (sealing failed): the attempt cannot continue by hand. */
    data class Failed(val error: ErrorCode) : ManualOutbound
}

/**
 * One manual signaling exchange (ADR-116, PROTOCOL.md section 2.9): the transport for a session's Offer or Answer when
 * every rendezvous broker is out of reach. It is a transport only. What it carries is exactly the signed and sealed
 * signaling envelope a broker would carry, made by the same [SignalingSealer] (same keyring, same counter) and checked
 * by the same [SignalingOpener] (same replay window and learned skew) as the broker channel of this listening period.
 * There is no weaker path: a code that is tampered with, replayed, too old or from anyone but the pinned partner is
 * refused with the opener's own error.
 *
 * - **No trickle.** The session's description is held while its candidates arrive, and sealed as one envelope when
 *   gathering completes (CandidateEnd) or after [gatherTimeout], whichever is first. The candidates go into the
 *   description itself ([ManualSdp]); none is sent on its own.
 * - **One description each way.** The offerer stages its Offer and accepts only an Answer; the answerer the reverse.
 *   Restart descriptions are never staged: a restart needs a broker.
 * - **Bounded:** one description, at most [SignalingBodies.MAX_CANDIDATES] candidates, one timer.
 *
 * Thread-safe. Owns nothing but its timer; [close] cancels it. The sealer and opener belong to the listening period.
 */
class ManualExchange(
    private val sealer: SignalingSealer,
    private val opener: SignalingOpener,
    private val clock: NookClock,
    private val scope: CoroutineScope,
    /** This phone's role, from the glare rule (the identity that sorts lower offers). */
    val offerer: Boolean,
    private val gatherTimeout: Duration = DEFAULT_GATHER_TIMEOUT,
    /**
     * Where a refused code is counted (review L-5): the statistics of the listening period whose opener this is. Only
     * the code parser's and the opener's own refusals go there, as a broker frame's would; a closed exchange or a
     * verified code of another step is no refused frame. Called outside the exchange's lock; must not block.
     */
    private val rejected: (ErrorCode) -> Unit = {},
) : Closeable {
    private class Staged(val nonce: SessionNonce, val description: SessionDescription, val offer: Boolean)

    private val state = MutableStateFlow<ManualOutbound>(ManualOutbound.Waiting)
    private var staged: Staged? = null
    private val candidates = ArrayList<IceCandidate>()
    private var timer: Job? = null
    private var closed = false

    val outbound: StateFlow<ManualOutbound> = state.asStateFlow()

    /**
     * Takes one outbound signaling message of the manual session. The description (Offer for the offerer, Answer for
     * the answerer, never a restart) starts gathering; Candidates and CandidateEnd under its nonce add to it until the
     * envelope is sealed. Anything else is refused with PROTOCOL_INVALID_FIELD (the session treats candidates as best
     * effort, so a late one is simply not sent).
     */
    @Synchronized
    fun stage(message: SignalingMessage, nonce: SessionNonce): Outcome<Unit> {
        if (closed) return failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)
        val current = staged
        return when {
            current == null -> stageDescription(message, nonce)
            state.value != ManualOutbound.Gathering || current.nonce != nonce -> refused()
            message is SignalingMessage.Candidates -> {
                message.candidates.forEach { if (candidates.size < SignalingBodies.MAX_CANDIDATES) candidates += it }
                Outcome.Success(Unit)
            }
            message == SignalingMessage.CandidateEnd -> {
                finish()
                Outcome.Success(Unit)
            }
            else -> refused()
        }
    }

    private fun stageDescription(message: SignalingMessage, nonce: SessionNonce): Outcome<Unit> {
        val description = when {
            offerer && message is SignalingMessage.Offer -> message.description
            !offerer && message is SignalingMessage.Answer -> message.description
            else -> return refused()
        }
        if (description.iceRestart) return refused()
        staged = Staged(nonce, description, offer = offerer)
        state.value = ManualOutbound.Gathering
        timer = scope.launch {
            delay(gatherTimeout)
            synchronized(this@ManualExchange) { if (state.value == ManualOutbound.Gathering) finish() }
        }
        return Outcome.Success(Unit)
    }

    /** Seals the one envelope: the description with every candidate gathered so far. Called with the lock held. */
    private fun finish() {
        timer?.cancel()
        timer = null
        val current = staged ?: return
        val sdp = ManualSdp.withCandidates(current.description.sdp, candidates)
        candidates.clear()
        val description = current.description.copy(sdp = sdp)
        val message = if (current.offer) SignalingMessage.Offer(description) else SignalingMessage.Answer(description)
        val now = clock.nowEpochMillis()
        state.value = when (val sealed = sealer.seal(message, current.nonce, now)) {
            is Outcome.Failure -> ManualOutbound.Failed(sealed.error.code)
            is Outcome.Success -> ManualOutbound.Ready(
                text = ManualCode.toText(sealed.value),
                qr = ManualCode.qrTexts(sealed.value),
                sealedAtMillis = now,
            )
        }
    }

    /**
     * Opens the partner's code from its text: the code's own checks, then the full envelope verification of
     * [SignalingOpener] (signature against the pinned partner, freshness, replay window, decryption). Only the
     * description this phone waits for is accepted: an Answer for the offerer, an Offer for the answerer, never a
     * restart; anything else that verified is PROTOCOL_INVALID_FIELD (its counter stays consumed, as on a broker).
     */
    fun open(text: CharSequence): Outcome<VerifiedSignal> {
        if (synchronized(this) { closed }) return failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)
        return when (val parsed = ManualCode.parseText(text)) {
            is Outcome.Failure -> parsed.also { rejected(it.error.code) }
            is Outcome.Success -> openEnvelope(parsed.value)
        }
    }

    /**
     * As [open], for an envelope a QR scanner assembled (core:protocol's ManualCodeAssembler). The opener does not
     * learn the partner's clock from a code (review L-3b): a code is read up to two minutes after it was sealed.
     */
    fun openEnvelope(envelope: ByteArray): Outcome<VerifiedSignal> {
        if (synchronized(this) { closed }) return failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)
        val verified = when (val opened = opener.open(envelope, observeSkew = false)) {
            is Outcome.Failure -> return opened.also { rejected(it.error.code) }
            is Outcome.Success -> opened.value
        }
        val message = (verified.signal as? DecodedSignal.Message)?.message
        val description = when {
            offerer && message is SignalingMessage.Answer -> message.description
            !offerer && message is SignalingMessage.Offer -> message.description
            else -> return refused()
        }
        return if (description.iceRestart) refused() else Outcome.Success(verified)
    }

    @Synchronized
    override fun close() {
        closed = true
        timer?.cancel()
        timer = null
        candidates.clear()
        staged = null
    }

    private fun refused(): Outcome<Nothing> = failure(ErrorCode.PROTOCOL_INVALID_FIELD)

    companion object {
        /**
         * Host candidates come at once and a STUN answer within a second or two when STUN is reachable; on a network
         * that blocks the brokers it often is not, so the wait is short. The person also waits through it.
         */
        val DEFAULT_GATHER_TIMEOUT = 5.seconds
    }
}
