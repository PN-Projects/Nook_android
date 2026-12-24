package nook.feature.pairing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.log.LogField
import nook.core.common.log.LogLevel
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.ratelimit.TokenBucket
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.identity.IdentityFingerprint
import nook.core.crypto.identity.LocalIdentityKeys
import nook.core.crypto.keystore.KeyWrapper
import nook.core.protocol.WireBytes
import nook.core.protocol.chat.MessageId
import nook.core.protocol.pairing.InvitationCodec
import nook.core.protocol.pairing.PairAbortReason
import nook.core.protocol.pairing.PairingMessage
import nook.core.signaling.BrokerFanout
import nook.core.signaling.BrokerState
import nook.core.signaling.Brokers
import nook.core.signaling.PairingCipher
import nook.core.signaling.PairingRole
import nook.core.signaling.Topic
import nook.core.signaling.pairing.HandshakeResult
import nook.core.signaling.pairing.Invitations
import nook.core.signaling.pairing.PairingHandshake
import nook.core.storage.db.PartnerEntity
import nook.core.storage.db.VerificationState
import nook.core.storage.partner.IdentityStore
import nook.core.storage.partner.PartnerRecords
import nook.core.storage.partner.PartnerTrust
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** What the pairing screens show. Phases that carry the invitation code or words redact their string form. */
sealed interface PairingPhase {
    /** Storage is locked; nothing is known. */
    data object Locked : PairingPhase

    data object Idle : PairingPhase

    /**
     * Inviter. [code] is the invitation text and carries the pairing secret: shown, shared, never logged. [restore]:
     * a restore code for the partner's new phone (ADR-072).
     */
    class Inviting(
        val code: String,
        val expiresAtMillis: Long,
        val partnerConnecting: Boolean,
        val restore: Boolean = false,
    ) : PairingPhase {
        override fun toString(): String = "Inviting(connecting=$partnerConnecting, restore=$restore)"
    }

    /** Invitee, waiting for the inviter's phone to answer. [restore]: joined with a restore code. */
    class Joining(val expiresAtMillis: Long, val restore: Boolean = false) : PairingPhase {
        override fun toString(): String = "Joining(restore=$restore)"
    }

    /** Both: the safety words to compare aloud (FR-PAIR-5). */
    class Comparing(
        val words: List<String>,
        val ownConfirmed: Boolean,
        val partnerConfirmed: Boolean,
        val deadlineMillis: Long,
        /** A restore (ADR-072): the source phone warns that the new phone gets a full copy of the history. */
        val restore: Boolean = false,
        /** This phone gives the history (the source), not receives it. */
        val restoreSource: Boolean = false,
    ) : PairingPhase {
        override fun toString(): String = "Comparing(own=$ownConfirmed, partner=$partnerConfirmed, restore=$restore)"
    }

    data object Verified : PairingPhase

    /**
     * [interference] is true when frames from a phone other than the partner's were seen during this pairing
     * (ADR-047 item 8): the result screen then adds the security sentence whatever the failure.
     */
    data class Failed(val failure: PairingFailure, val interference: Boolean = false) : PairingPhase
}

/** Why pairing ended without verification; each has its own explanation on screen. */
enum class PairingFailure {
    /** This person tapped "It does not match". */
    WordsDidNotMatch,

    /** The partner's phone said the words did not match. */
    PartnerSaidNoMatch,

    /** The partner cancelled or their invitation expired, proven by the handshake secret (ADR-047 item 2). */
    PartnerCancelled,

    /**
     * An abort arrived before the safety words appeared. It cannot be authenticated then: usually the partner
     * cancelled, but anyone who saw the invitation could send it (ADR-047 item 2).
     */
    StoppedBeforeComparing,

    /** A cryptographic check failed: someone else may have the invitation (security warning). */
    SecurityCheckFailed,

    /** The invitation expired before the phones connected. */
    InvitationExpired,

    /** The words were not confirmed on both phones in time (ADR-043 item 10). */
    VerificationTimedOut,

    /** Pairing state could not be read or written. */
    Storage,
}

/** Security events that end a pairing (ENGINEERING_STANDARDS poison threshold, ADR-047 item 8). */
internal const val PAIRING_POISON_THRESHOLD = 8

/** Retransmission and deadline settings (ADR-043 items 9 and 10). */
data class PairingTimings(
    val tick: Duration = 500.milliseconds,
    val initBackoff: List<Duration> = listOf(2.seconds, 4.seconds, 8.seconds, 15.seconds),
    val compareBackoff: List<Duration> = listOf(2.seconds, 4.seconds, 8.seconds, 10.seconds),
    val verifyWindow: Duration = 30.minutes,
    val linger: Duration = 60.seconds,
    val abortRepeats: Int = 3,
    val abortSpacing: Duration = 1.seconds,
    val replyRatePerSecond: Double = 1.0,
    val replyBurst: Int = 3,
    val outboundCapacity: Int = 16,
)

/**
 * Runs one pairing at a time (ADR-043): invitation, handshake, safety-word comparison and mutual verification, over
 * the broker fan-out on the invitation's first-meeting topic.
 *
 * - **Lifecycle:** [bind] follows the storage lock. A pairing runs only while unlocked; locking stops it and keeps its
 *   wrapped state row, and unlocking resumes it. Secrets are in memory only while it runs.
 * - **Concurrency:** one mutex guards the session; frames, ticks and user actions take it in turn. Each handler is
 *   O(1). Outbound frames go through a bounded channel (oldest dropped) to one sender, so a slow broker never
 *   blocks the handlers. Replies to inbound frames are rate-limited.
 * - **Failure policy (ADR-047 item 8):** a PairResponse or PairConfirm that fails its checks aborts with the
 *   security warning (the accepted pre-comparison denial of service, never silent). Any other frame that fails a
 *   check after the envelope opened (an invalid body or counter, a refused or second PairInit, a wrong token, an
 *   unauthenticated abort while comparing) is a security event: dropped, so a holder of the invitation cannot end
 *   the pairing with one frame, but counted. Eight events end the pairing with the security warning, and any
 *   event adds the security sentence to whatever result follows. A Verified pairing is never undone by a timeout,
 *   and by an abort only when it carries the partner's proof during the 60-second linger (ADR-047 item 10).
 */
// The coordinator is the pairing state machine; its size follows from the number of states and messages.
@Suppress("TooManyFunctions", "LargeClass")
class PairingCoordinator(
    private val records: PartnerRecords,
    private val identities: IdentityStore,
    private val wrapper: KeyWrapper,
    private val fanout: BrokerFanout,
    private val trust: PartnerTrust,
    private val clock: NookClock,
    private val random: SecureRandomSource,
    private val scope: CoroutineScope,
    private val timings: PairingTimings = PairingTimings(),
    private val logger: NookLogger? = null,
) {
    private class Session(
        val identity: LocalIdentityKeys,
        var state: PairingState,
        val cipher: PairingCipher,
        val subscription: BrokerFanout.Subscription,
        val topic: Topic,
        val outbound: Channel<PairingMessage>,
        val replies: TokenBucket,
    ) {
        var job: Job? = null
        var resendAttempt = 0
        var nextResendAt = 0L
        var lingerUntil: Long? = null
        var abortReason: PairAbortReason? = null
        var abortsSent = 0
        var nextAbortAt = 0L
        var dropped = 0
        var securityEvents = 0
    }

    private val mutex = Mutex()
    private val phaseState = MutableStateFlow<PairingPhase>(PairingPhase.Locked)
    private var session: Session? = null

    /**
     * A discard that failed (re-review M2): retried before anything resumes or starts, so a rejected comparison can
     * never come back after unlock. In memory only; a process death in the same moment is a documented residual.
     */
    private var pendingDiscard: (suspend () -> Outcome<Unit>)? = null

    val phase: StateFlow<PairingPhase> = phaseState.asStateFlow()

    /** True while at least one rendezvous broker connection is up (F2): the screens explain a long wait otherwise. */
    val helpersConnected: Flow<Boolean> =
        fanout.health.map { brokers -> brokers.any { it.state == BrokerState.Connected } }.distinctUntilChanged()

    /** Follows [unlocked] (the storage session's state) for the life of [scope]. */
    fun bind(unlocked: Flow<Boolean>) {
        scope.launch {
            unlocked.distinctUntilChanged().collect { open -> if (open) resume() else pause() }
        }
    }

    /** After unlock: reads trust and resumes a stored pairing, or discards it when its deadline passed. */
    suspend fun resume(): Unit = mutex.withLock {
        if (session != null) return
        if (!settleDiscard()) {
            trust.refresh()
            return setPhase(PairingPhase.Failed(PairingFailure.Storage))
        }
        trust.refresh()
        val pending = when (val row = records.pendingPairing()) {
            is Outcome.Failure -> return setPhase(PairingPhase.Locked)
            is Outcome.Success -> row.value
        }
        if (pending == null) {
            if (phaseState.value == PairingPhase.Locked) setPhase(PairingPhase.Idle)
            return
        }
        val identity = when (val keys = identities.unlock()) {
            is Outcome.Failure -> {
                // Possibly transient (Keystore busy, lock racing): keep the row and try again on the next unlock
                // (ADR-047 item 6). An Unverified partner pinned by it stays gated to chat meanwhile.
                logger?.log(LogLevel.Warn, TAG, STORAGE_FAILED, listOf(LogField.Code("code", keys.error.code)))
                return keepUnreadable(pending.deadline)
            }
            is Outcome.Success -> keys.value
        }
        val state = when (val unwrapped = unwrapState(pending.wrappedState, identity)) {
            is Unwrapped.State -> unwrapped.state
            Unwrapped.Transient -> {
                // The Keystore could not unwrap right now: keep the row, as for an identity unlock failure.
                identity.close()
                return keepUnreadable(pending.deadline)
            }
            Unwrapped.Corrupt -> {
                identity.close()
                return failStored(null)
            }
        }
        val now = clock.nowEpochMillis()
        val expired = when (state) {
            is PairingState.Comparing -> now >= state.deadline
            else -> Invitations.isExpired(state.invitation, now)
        }
        if (expired && state.isLinger()) {
            // The linger after verification ended while locked; the partner is already Verified, or for the source of
            // a restore, the swap happens now (ADR-072 item 4).
            val comparing = state as PairingState.Comparing
            if (comparing.isRestoreSource()) {
                finishRestoreSwap(comparing)
            } else {
                records.clearPendingPairing()
                setPhase(PairingPhase.Idle)
            }
            state.close()
            identity.close()
            return
        }
        if (expired) {
            val hash = (state as? PairingState.Comparing)?.result?.partnerFingerprint?.toHex()
            val failure = if (state is PairingState.Comparing) {
                PairingFailure.VerificationTimedOut
            } else {
                PairingFailure.InvitationExpired
            }
            state.close()
            identity.close()
            discardRow(hash)
            trust.refresh()
            return setPhase(PairingPhase.Failed(failure))
        }
        if (!startRun(identity, state)) {
            state.close()
            identity.close()
            setPhase(PairingPhase.Failed(PairingFailure.Storage))
        }
    }

    /**
     * The row cannot be read right now. Before its clear-text deadline it is kept for the next unlock; after it, it
     * goes with any Unverified partner it pinned, so a broken Keystore cannot keep a partner pinned past the window
     * (re-review 3, L-4). A Verified partner (an expired linger row) is never touched.
     */
    private suspend fun keepUnreadable(deadline: Long) {
        if (clock.nowEpochMillis() < deadline) return setPhase(PairingPhase.Idle)
        runDiscard { records.discardUnverified(null) }
        trust.refresh()
        val verified = (records.partner() as? Outcome.Success)?.value?.verificationState == VerificationState.Verified
        setPhase(if (verified) PairingPhase.Idle else PairingPhase.Failed(PairingFailure.Storage))
    }

    /** On lock: stops the run and forgets secrets; the stored row stays for [resume]. */
    suspend fun pause(): Unit = mutex.withLock {
        session?.let { current ->
            val reason = current.abortReason
            if (reason != null && current.abortsSent < timings.abortRepeats) {
                // The partner must still hear the abort (re-review L4): the copies not yet sent, plus the last queued.
                stopWithDetachedAborts(current, reason, timings.abortRepeats - current.abortsSent + 1)
            } else {
                stopRun(current)
            }
        }
        trust.forget()
        setPhase(PairingPhase.Locked)
    }

    /**
     * Inviter: creates an invitation and starts listening (FR-PAIR-2, FR-PAIR-3). PEER_ALREADY_PAIRED while a partner
     * exists (FR-PAIR-6). Any earlier unfinished pairing on this phone is cancelled first.
     */
    suspend fun createInvitation(): Outcome<Unit> = mutex.withLock {
        if (!settleDiscard()) return failure(ErrorCode.STORAGE_IO)
        requireNoPartner()?.let { return it }
        session?.let { cancelLocked(it) }
        // A discard that failed just now would later delete the new row (re-review 3, L-3): stop here instead.
        if (pendingDiscard != null) return failure(ErrorCode.STORAGE_IO)
        val identity = when (val keys = identities.unlock()) {
            is Outcome.Failure -> return keys
            is Outcome.Success -> keys.value
        }
        val invitation = when (val created = Invitations.create(identity, clock.nowEpochMillis(), random)) {
            is Outcome.Failure -> {
                identity.close()
                return created
            }
            is Outcome.Success -> created.value
        }
        val state = PairingState.InviterWaiting(invitation)
        save(state)?.let {
            state.close()
            identity.close()
            return failure(it)
        }
        if (!startRun(identity, state)) {
            state.close()
            identity.close()
            records.clearPendingPairing()
            return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        }
        Outcome.Unit
    }

    /**
     * Source of a partner-assisted restore (ADR-072 item 2): a restore code for the Verified partner's new phone. The
     * caller has asked for the device credential just before. STORAGE_NOT_FOUND without a Verified partner. The
     * current partner stays paired until the new phone is verified and the linger ends (item 4).
     */
    suspend fun createRestoreInvitation(): Outcome<Unit> = mutex.withLock {
        if (!settleDiscard()) return failure(ErrorCode.STORAGE_IO)
        when (val partner = records.partner()) {
            is Outcome.Failure -> return partner
            is Outcome.Success -> if (partner.value?.verificationState != VerificationState.Verified) {
                return failure(ErrorCode.STORAGE_NOT_FOUND)
            }
        }
        session?.let { cancelLocked(it) }
        if (pendingDiscard != null) return failure(ErrorCode.STORAGE_IO)
        val identity = when (val keys = identities.unlock()) {
            is Outcome.Failure -> return keys
            is Outcome.Success -> keys.value
        }
        val invitation = when (
            val created = Invitations.create(identity, clock.nowEpochMillis(), random, restore = true)
        ) {
            is Outcome.Failure -> {
                identity.close()
                return created
            }
            is Outcome.Success -> created.value
        }
        val state = PairingState.InviterWaiting(invitation)
        save(state)?.let {
            state.close()
            identity.close()
            return failure(it)
        }
        if (!startRun(identity, state)) {
            state.close()
            identity.close()
            records.clearPendingPairing()
            return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        }
        Outcome.Unit
    }

    /**
     * Invitee: joins with an invitation's text (FR-PAIR-4). Errors are precise (ADR-044, ADR-045):
     * SIGNALING_INVITATION_INVALID, _EXPIRED, _USED or _SELF, PROTOCOL_UNSUPPORTED_VERSION, PEER_REVOKED,
     * PEER_ALREADY_PAIRED (same partner), CRYPTO_IDENTITY_CHANGED (a different identity while paired; call again
     * with [replacePartner] after the person chose to replace, which revokes the current partner first).
     */
    // Each check returns its own precise error.
    @Suppress("ReturnCount", "CyclomaticComplexMethod", "LongMethod")
    suspend fun join(text: CharSequence, replacePartner: Boolean = false): Outcome<Unit> = mutex.withLock {
        if (!settleDiscard()) return failure(ErrorCode.STORAGE_IO)
        val identity = when (val keys = identities.unlock()) {
            is Outcome.Failure -> return keys
            is Outcome.Success -> keys.value
        }
        val now = clock.nowEpochMillis()
        val invitation = when (val parsed = Invitations.parse(text, identity, now)) {
            is Outcome.Failure -> {
                identity.close()
                return parsed
            }
            is Outcome.Success -> parsed.value
        }
        fun fail(code: ErrorCode): Outcome<Unit> {
            invitation.close()
            identity.close()
            return failure(code)
        }
        fun fail(outcome: Outcome.Failure): Outcome<Unit> {
            invitation.close()
            identity.close()
            return outcome
        }
        val inviterHash = Invitations.inviterFingerprint(invitation).toHex()
        when (val revoked = records.isRevoked(inviterHash)) {
            is Outcome.Failure -> return fail(revoked)
            is Outcome.Success -> if (revoked.value) return fail(ErrorCode.PEER_REVOKED)
        }
        // Every check runs before anything changes (ADR-047 item 1); replacing commits in beginJoin below.
        val replacedHash = when (val partner = records.partner()) {
            is Outcome.Failure -> return fail(partner)
            is Outcome.Success -> partner.value?.let { current ->
                when {
                    // A restore code is for a phone without a partner (ADR-072 item 3).
                    invitation.restore -> return fail(ErrorCode.PEER_ALREADY_PAIRED)
                    current.identityHash == inviterHash -> return fail(ErrorCode.PEER_ALREADY_PAIRED)
                    !replacePartner -> return fail(ErrorCode.CRYPTO_IDENTITY_CHANGED)
                    else -> current.identityHash
                }
            }
        }
        val topic = when (val derived = Invitations.topic(invitation)) {
            is Outcome.Failure -> return fail(derived)
            is Outcome.Success -> derived.value
        }
        when (val used = records.isInvitationUsed(topic.value)) {
            is Outcome.Failure -> return fail(used)
            is Outcome.Success -> if (used.value) return fail(ErrorCode.SIGNALING_INVITATION_USED)
        }
        val start = when (val started = PairingHandshake.start(identity, random)) {
            is Outcome.Failure -> return fail(started)
            is Outcome.Success -> started.value
        }
        val state = PairingState.InviteeWaiting(invitation, start)
        val blob = wrapState(state) ?: run {
            state.close()
            identity.close()
            return failure(ErrorCode.CRYPTO_KEYSTORE_FAILURE)
        }
        // The run is opened first but sends nothing until the mutex is released, so persist-before-send holds. An
        // earlier pairing is left untouched until the commit succeeds (re-review M5): beginJoin overwrites its row and
        // removes the partner it pinned (that partner is the replaced one), so it is only stopped afterwards.
        val previous = session
        val current = openRun(identity, state) ?: run {
            session = previous
            state.close()
            identity.close()
            return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        }
        val committed = records.beginJoin(
            replacedHash = replacedHash,
            nowMillis = now,
            topic = topic.value,
            invitationExpiry = invitation.expiryMillis,
            wrappedState = blob,
            deadline = invitation.expiryMillis,
        )
        trust.refresh()
        if (committed is Outcome.Failure) {
            stopRun(current)
            session = previous
            if (previous == null) setPhase(PairingPhase.Idle)
            return committed
        }
        previous?.let { cancelLocked(it, discardStored = false) }
        resetResend(current)
        publishPhaseFor(state)
        Outcome.Unit
    }

    /** "It matches" (ADR-043 item 7). */
    suspend fun confirmMatch(): Unit = mutex.withLock {
        val current = session?.takeIf { it.isActive() } ?: return
        val comparing = current.state as? PairingState.Comparing ?: return
        if (comparing.ownConfirmed) return
        val next = comparing.with(ownConfirmed = true)
        if (next.partnerConfirmed) {
            // The token goes out only once this phone has stored the verification (ADR-047 item 3).
            if (!complete(current, next)) return
        } else {
            save(next)?.let { return handleStorageError(current, it) }
            current.state = next
            publishComparing(next)
        }
        sendOwnToken(current, next)
        resetResend(current)
    }

    /** "It does not match": abort on both phones with the security warning (ADR-043 item 7). */
    suspend fun rejectMatch(): Unit = mutex.withLock {
        val current = session?.takeIf { it.isActive() } ?: return
        val comparing = current.state as? PairingState.Comparing ?: return
        // After "It matches" the token is out; the screen offers Cancel instead (ADR-047 item 3).
        if (comparing.ownConfirmed) return
        endWithAbort(current, PairAbortReason.SasMismatch, PairingFailure.WordsDidNotMatch)
    }

    /** Cancels an unfinished pairing on both phones. A verified pairing is not affected. */
    suspend fun cancel(): Unit = mutex.withLock {
        session?.let { cancelLocked(it) }
        if (phaseState.value !is PairingPhase.Locked) setPhase(PairingPhase.Idle)
    }

    /** Leaves a Failed or Verified result screen. */
    suspend fun dismiss(): Unit = mutex.withLock {
        val current = phaseState.value
        if (current is PairingPhase.Failed || current is PairingPhase.Verified) setPhase(PairingPhase.Idle)
    }

    /**
     * "Remove partner" (ADR-045 item 4), confirmed by the person beforehand. With [block] that identity can never
     * pair with this phone again; without it the two can pair afresh (ADR-047 item 7).
     */
    suspend fun revokePartner(block: Boolean): Outcome<Unit> = mutex.withLock {
        session?.let { cancelLocked(it) }
        val revoked = records.revokePartner(clock.nowEpochMillis(), block)
        trust.refresh()
        if (phaseState.value !is PairingPhase.Locked) setPhase(PairingPhase.Idle)
        revoked
    }

    // ---- run loop ------------------------------------------------------------------------------------------------

    private suspend fun startRun(identity: LocalIdentityKeys, state: PairingState): Boolean {
        val current = openRun(identity, state) ?: return false
        resetResend(current)
        if (state.isLinger()) {
            // Resumed after a lock during the linger: answer the partner's repeats quietly (ADR-047 item 4).
            current.lingerUntil = (state as PairingState.Comparing).deadline
            setPhase(PairingPhase.Idle)
        } else {
            publishPhaseFor(state)
        }
        return true
    }

    /** Connects and starts the loops; publishes nothing. Null when a resource was unavailable (nothing kept). */
    private fun openRun(identity: LocalIdentityKeys, state: PairingState): Session? {
        val role = if (state.isInviterSide()) PairingRole.Inviter else PairingRole.Invitee
        val topic = (Invitations.topic(state.invitation) as? Outcome.Success)?.value ?: return null
        val cipher = SecretBytes.adopt(state.invitation.pairingSecret()).use { secret ->
            (PairingCipher.create(secret, role, clock, random) as? Outcome.Success)?.value
        } ?: return null
        fanout.ensureStarted(scope)
        val subscription = (fanout.subscribe(setOf(topic)) as? Outcome.Success)?.value ?: run {
            cipher.close()
            return null
        }
        val outbound = Channel<PairingMessage>(timings.outboundCapacity, BufferOverflow.DROP_OLDEST)
        val replies = TokenBucket(timings.replyRatePerSecond, timings.replyBurst, clock.monotonicNanos())
        val current = Session(identity, state, cipher, subscription, topic, outbound, replies)
        session = current
        current.job = scope.launch {
            launch { subscription.frames.collect { frame -> onFrame(current, frame.payload) } }
            launch {
                for (message in outbound) {
                    val sealed = cipher.seal(message)
                    if (sealed is Outcome.Success) subscription.publish(topic, sealed.value)
                }
            }
            while (isActive) {
                delay(timings.tick)
                onTick(current)
            }
        }
        return current
    }

    /**
     * Stops the run and zeroes its secrets; storage is not touched. Caller holds the mutex. [closeSubscription] false
     * leaves the connections to the caller, which closes them after a last publish. This cancels the run's job, so a
     * frame or tick handler (which runs inside it) may call it only through [handle], which finishes the handler.
     */
    private fun stopRun(current: Session, closeSubscription: Boolean = true) {
        if (session === current) session = null
        current.outbound.close()
        if (closeSubscription) current.subscription.close()
        current.cipher.close()
        current.state.close()
        current.identity.close()
        current.job?.cancel()
    }

    /**
     * Runs a frame or tick handler under the mutex to the end, even when it stops its own run: the handler's job is
     * cancelled by [stopRun], and without this its next suspension (a storage call) would throw before the final
     * phase is published, leaving the screen on a finished pairing (E2E finding: "It does not match" never reached
     * the inviter). The run's loops still end at their next suspension. Handlers never wait on the network (frames go
     * out through the outbound loop), only on local storage and the Keystore. A handler that hangs past
     * [HANDLER_TIMEOUT] fails the pairing closed (security review L3); storage transactions are atomic, so the row
     * stays consistent and is settled on the next resume.
     */
    private suspend fun handle(current: Session, block: suspend () -> Unit): Unit = mutex.withLock {
        withContext(NonCancellable) {
            val finished = withTimeoutOrNull(HANDLER_TIMEOUT) { block() } != null
            if (!finished && session === current) {
                logger?.log(LogLevel.Warn, TAG, STORAGE_FAILED, listOf(LogField.Code("code", ErrorCode.STORAGE_IO)))
                stopRun(current)
                setPhase(PairingPhase.Failed(PairingFailure.Storage))
            }
        }
    }

    private suspend fun onFrame(current: Session, frame: ByteArray): Unit =
        handle(current) { onFrameLocked(current, frame) }

    private suspend fun onFrameLocked(current: Session, frame: ByteArray) {
        if (session !== current) return
        val opened = when (val result = current.cipher.open(frame)) {
            is Outcome.Failure -> {
                // A frame that opened but does not decode came from a holder of the invitation: a security event.
                // Unauthentic, replayed or stale frames are noise: dropped and counted.
                val code = result.error.code
                if (code == ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID) {
                    securityEvent(current)
                } else {
                    current.dropped++
                }
                return
            }
            is Outcome.Success -> result.value
        }
        // A full replay guard (a flood): only frames the handshake secret authenticates may pass, because a holder of
        // the invitation cannot make them; they are checked in dispatch. Everything else counts (ADR-047 item 5).
        if (opened.guardFull && !isHandshakeAuthenticatable(opened.message)) return securityEvent(current)
        dispatch(current, opened.message)
    }

    @Suppress("CyclomaticComplexMethod")
    private suspend fun dispatch(current: Session, message: PairingMessage) {
        val state = current.state
        if (current.abortReason != null) return
        if (current.lingerUntil != null) {
            val comparing = state as? PairingState.Comparing ?: return
            when (message) {
                // Verified and lingering: answer the partner's repeats so its copy of the token arrives (item 9).
                is PairingMessage.PairVerified, is PairingMessage.PairConfirm -> reply(
                    current
                ) { ownTokenMessage(comparing) }
                is PairingMessage.PairAbort -> onLingerAbort(current, comparing, message)
                else -> current.dropped++
            }
            return
        }
        if (!sentByPartnerRole(state, message)) return securityEvent(current)
        when {
            message is PairingMessage.PairAbort -> onAbort(current, message)
            state is PairingState.InviterWaiting && message is PairingMessage.PairInit -> onInit(
                current,
                state,
                message
            )
            state is PairingState.InviterAnswered && message is PairingMessage.PairInit -> {
                // Single use (ADR-043 item 8): only a byte-identical repeat of the accepted PairInit is answered;
                // a different one is a second phone holding the invitation.
                if (message == state.responded.init) {
                    reply(current) { state.responded.response }
                } else {
                    securityEvent(current)
                }
            }
            state is PairingState.InviterAnswered && message is PairingMessage.PairConfirm ->
                onConfirm(current, state, message)
            state is PairingState.InviteeWaiting && message is PairingMessage.PairResponse ->
                onResponse(current, state, message)
            state is PairingState.Comparing && message is PairingMessage.PairVerified ->
                onPartnerVerified(current, state, message.token.toByteArray())
            state is PairingState.Comparing && message is PairingMessage.PairConfirm && state.ownConfirmed ->
                reply(current) { ownTokenMessage(state) }
            // A different PairInit after the inviter committed is a second phone holding the invitation (item 8).
            state is PairingState.Comparing && message is PairingMessage.PairInit && !isAcceptedInit(state, message) ->
                securityEvent(current)
            else -> current.dropped++
        }
    }

    private suspend fun onInit(current: Session, state: PairingState.InviterWaiting, init: PairingMessage.PairInit) {
        val hash = IdentityFingerprint.of(init.signingPublicKey.toByteArray(), init.agreementPublicKey.toByteArray())
            .toHex()
        when (val revoked = records.isRevoked(hash)) {
            is Outcome.Failure -> return handleStorageError(current, revoked.error.code)
            // A blocked identity never pairs again (ADR-045 item 3); its PairInit is not committed to.
            is Outcome.Success -> if (revoked.value) return securityEvent(current)
        }
        val responded = when (val result = PairingHandshake.respond(state.invitation, current.identity, init, random)) {
            is Outcome.Failure -> {
                // Our own identity or an unusable key: refused without committing, so the partner can still join.
                return securityEvent(current)
            }
            is Outcome.Success -> result.value
        }
        val next = PairingState.InviterAnswered(state.invitation, responded)
        save(next)?.let {
            responded.close()
            return handleStorageError(current, it)
        }
        current.state = next
        publishPhaseFor(next)
        current.outbound.trySend(responded.response)
    }

    private suspend fun onConfirm(
        current: Session,
        state: PairingState.InviterAnswered,
        confirm: PairingMessage.PairConfirm,
    ) {
        val result = when (val finished = PairingHandshake.finish(state.responded, confirm)) {
            is Outcome.Failure -> return endWithAbort(
                current,
                PairAbortReason.Failure,
                PairingFailure.SecurityCheckFailed
            )
            is Outcome.Success -> finished.value
        }
        val next = PairingState.Comparing(state.invitation, result, null, false, false, verifyDeadline())
        pin(current, next) ?: return
        state.responded.close()
        current.state = next
        trust.refresh()
        publishComparing(next)
    }

    private suspend fun onResponse(
        current: Session,
        state: PairingState.InviteeWaiting,
        response: PairingMessage.PairResponse,
    ) {
        val completed = PairingHandshake.complete(state.invitation, current.identity, state.start, response)
        val (confirm, result) = when (completed) {
            is Outcome.Failure -> return endWithAbort(
                current,
                PairAbortReason.Failure,
                PairingFailure.SecurityCheckFailed
            )
            is Outcome.Success -> completed.value
        }
        val next = PairingState.Comparing(state.invitation, result, confirm, false, false, verifyDeadline())
        pin(current, next) ?: return
        state.start.close()
        current.state = next
        trust.refresh()
        publishComparing(next)
        current.outbound.trySend(confirm)
        resetResend(current)
    }

    private suspend fun onPartnerVerified(current: Session, state: PairingState.Comparing, token: ByteArray) {
        try {
            if (!state.result.isPartnerVerifiedToken(token)) return securityEvent(current)
        } finally {
            token.fill(0)
        }
        if (!state.partnerConfirmed) {
            val next = state.with(partnerConfirmed = true)
            if (next.ownConfirmed) {
                if (!complete(current, next)) return
            } else {
                save(next)?.let { return handleStorageError(current, it) }
                current.state = next
                publishComparing(next)
            }
        }
        if (state.ownConfirmed) reply(current) { ownTokenMessage(state) }
    }

    /**
     * While comparing, only an abort carrying the partner's proof counts; anything else is a security event (ADR-047
     * item 2). Before the comparison nothing is pinned and an abort cannot be authenticated, so it ends the pairing
     * with wording that says so.
     */
    private suspend fun onAbort(current: Session, abort: PairingMessage.PairAbort) {
        val state = current.state
        val failure = if (state is PairingState.Comparing) {
            val proof = abort.proof?.toByteArray()
            val authentic = try {
                proof != null && state.result.isPartnerAbortProof(abort.reason, proof)
            } finally {
                proof?.fill(0)
            }
            if (!authentic) return securityEvent(current)
            when (abort.reason) {
                PairAbortReason.SasMismatch -> PairingFailure.PartnerSaidNoMatch
                PairAbortReason.Expired, PairAbortReason.Cancelled -> PairingFailure.PartnerCancelled
                PairAbortReason.Failure -> PairingFailure.SecurityCheckFailed
            }
        } else {
            when (abort.reason) {
                PairAbortReason.Expired, PairAbortReason.Cancelled -> PairingFailure.StoppedBeforeComparing
                // No honest phone reports a mismatch before the words exist.
                PairAbortReason.SasMismatch, PairAbortReason.Failure -> PairingFailure.SecurityCheckFailed
            }
        }
        discard(current.state)
        val interference = current.securityEvents > 0
        stopRun(current)
        trust.refresh()
        setPhase(PairingPhase.Failed(failure, interference))
    }

    /**
     * A proven abort while lingering (re-review M4, ADR-047 item 10): the partner cancelled or timed out after this
     * phone verified, so it will not be Verified. Roll back so both phones agree: the partner is removed (not
     * blocked). Only the partner of this handshake can make the proof; anything else is a security event.
     */
    private suspend fun onLingerAbort(
        current: Session,
        state: PairingState.Comparing,
        abort: PairingMessage.PairAbort
    ) {
        val proof = abort.proof?.toByteArray()
        val authentic = try {
            proof != null && state.result.isPartnerAbortProof(abort.reason, proof, acceptEarly = false)
        } finally {
            proof?.fill(0)
        }
        if (!authentic) return securityEvent(current)
        val failure = when (abort.reason) {
            PairAbortReason.SasMismatch -> PairingFailure.PartnerSaidNoMatch
            PairAbortReason.Expired, PairAbortReason.Cancelled -> PairingFailure.PartnerCancelled
            PairAbortReason.Failure -> PairingFailure.SecurityCheckFailed
        }
        // Bound to this handshake's partner, and retried before any resume if it fails (re-review 3, M-1 and L-1).
        val hash = state.result.partnerFingerprint.toHex()
        val removed = runDiscard { records.rollBackVerification(hash, clock.nowEpochMillis()) }
        val interference = current.securityEvents > 0
        stopRun(current)
        trust.refresh()
        setPhase(PairingPhase.Failed(if (removed) failure else PairingFailure.Storage, interference))
    }

    /**
     * Both confirmed: the partner becomes Verified and the pairing row becomes the linger row, in one transaction;
     * the phone then lingers (ADR-047 item 4). False, with the pairing ended, when that could not be stored: the
     * caller must then not send its token (ADR-047 item 3).
     */
    private suspend fun complete(current: Session, next: PairingState.Comparing): Boolean {
        val hash = next.result.partnerFingerprint.toHex()
        val lingerUntil = clock.nowEpochMillis() + timings.linger.inWholeMilliseconds
        val linger = next.with(deadline = lingerUntil)
        val blob = wrapState(linger) ?: run {
            handleStorageError(current, ErrorCode.CRYPTO_KEYSTORE_FAILURE)
            return false
        }
        val stored = if (next.isRestoreSource()) {
            // The swap waits for the end of the linger (ADR-072 item 4): only the linger row is stored now.
            records.savePendingPairing(blob, lingerUntil).let { saved ->
                if (saved is Outcome.Failure) saved else Outcome.Success(true)
            }
        } else {
            records.completeVerification(hash, blob, lingerUntil, restoreRequester = next.invitation.restore)
        }
        when (val done = stored) {
            is Outcome.Failure -> {
                handleStorageError(current, done.error.code)
                return false
            }
            is Outcome.Success -> if (!done.value) {
                // No Unverified row matched: it was discarded meanwhile. Never report Verified without it.
                handleStorageError(current, ErrorCode.STORAGE_CORRUPT)
                return false
            }
        }
        current.state = linger
        current.lingerUntil = lingerUntil
        trust.refresh()
        setPhase(PairingPhase.Verified)
        return true
    }

    private suspend fun onTick(current: Session): Unit = handle(current) { onTickLocked(current) }

    private suspend fun onTickLocked(current: Session) {
        if (session !== current) return
        val now = clock.nowEpochMillis()
        current.abortReason?.let { reason ->
            // The run stops on the tick after the last repeat, so the sender has published every copy (item 9).
            if (current.abortsSent >= timings.abortRepeats) return stopRun(current)
            if (now >= current.nextAbortAt) {
                abortMessage(current.state, reason)?.let(current.outbound::trySend)
                current.abortsSent++
                current.nextAbortAt = now + timings.abortSpacing.inWholeMilliseconds
            }
            return
        }
        current.lingerUntil?.let { until ->
            if (now >= until) {
                val state = current.state as? PairingState.Comparing
                if (state?.isRestoreSource() == true) {
                    finishRestoreSwap(state)
                } else {
                    records.clearPendingPairing()
                }
                stopRun(current)
            }
            return
        }
        when (val state = current.state) {
            is PairingState.Comparing -> if (now >= state.deadline) {
                return endWithAbort(current, PairAbortReason.Expired, PairingFailure.VerificationTimedOut)
            }
            else -> if (Invitations.isExpired(state.invitation, now)) {
                return endWithAbort(current, PairAbortReason.Expired, PairingFailure.InvitationExpired)
            }
        }
        if (now >= current.nextResendAt) resend(current, now)
    }

    private fun resend(current: Session, now: Long) {
        val schedule = when (val state = current.state) {
            is PairingState.InviteeWaiting -> {
                current.outbound.trySend(state.start.init)
                timings.initBackoff
            }
            is PairingState.Comparing -> {
                if (!state.partnerConfirmed) state.confirm?.let { current.outbound.trySend(it) }
                if (state.ownConfirmed && !state.partnerConfirmed) {
                    ownTokenMessage(
                        state
                    )?.let(current.outbound::trySend)
                }
                timings.compareBackoff
            }
            else -> return
        }
        val base = schedule[minOf(current.resendAttempt, schedule.size - 1)].inWholeMilliseconds
        // Jitter of up to a fifth, so two phones' repeats do not stay in lockstep.
        current.nextResendAt = now + base + random.nextLong(base / JITTER_DIVISOR + 1)
        current.resendAttempt++
    }

    private fun resetResend(current: Session) {
        current.resendAttempt = 0
        current.nextResendAt = clock.nowEpochMillis()
    }

    // ---- helpers -------------------------------------------------------------------------------------------------

    /** Sends PairAbort a few times, then stops; the unverified pairing is discarded now. Caller holds the mutex. */
    private suspend fun endWithAbort(current: Session, reason: PairAbortReason, failure: PairingFailure) {
        discard(current.state)
        current.abortReason = reason
        // The first copy goes now, not on the next tick, so a lock right after still lets it out (re-review L4).
        abortMessage(current.state, reason)?.let(current.outbound::trySend)
        current.abortsSent = 1
        current.nextAbortAt = clock.nowEpochMillis() + timings.abortSpacing.inWholeMilliseconds
        trust.refresh()
        setPhase(PairingPhase.Failed(failure, current.securityEvents > 0))
    }

    /**
     * Counts a frame that opened but failed a check (ADR-047 item 8). Past [PAIRING_POISON_THRESHOLD] the pairing ends
     * with the security warning. Caller holds the mutex.
     */
    private suspend fun securityEvent(current: Session) {
        current.securityEvents++
        logger?.log(
            LogLevel.Warn,
            TAG,
            SECURITY_EVENT,
            listOf(LogField.Number("events", current.securityEvents.toLong()))
        )
        if (current.securityEvents >= PAIRING_POISON_THRESHOLD && current.isActive()) {
            endWithAbort(current, PairAbortReason.Failure, PairingFailure.SecurityCheckFailed)
        }
    }

    /**
     * PairAbort with a proof bound to [reason] whenever this phone has the handshake secret (ADR-047 item 2): over
     * TH2 while comparing, over TH1 for an inviter still waiting for the PairConfirm (the invitee may already be
     * comparing). Before that no proof is possible.
     */
    private fun abortMessage(state: PairingState, reason: PairAbortReason): PairingMessage.PairAbort? {
        val proof = when (state) {
            is PairingState.Comparing -> state.result.ownAbortProof(reason)
            is PairingState.InviterAnswered -> state.responded.ownAbortProof(reason)
            else -> return PairingMessage.PairAbort(reason)
        }
        val bytes = (proof as? Outcome.Success)?.value ?: return null
        return PairingMessage.PairAbort(reason, WireBytes.of(bytes)).also { bytes.fill(0) }
    }

    /**
     * False for a message the partner's role never sends (re-review H1 item 4): the inviter only receives PairInit,
     * PairConfirm, PairVerified and PairAbort; the invitee only PairResponse, PairVerified and PairAbort. Such a frame
     * can only come from a holder of the invitation.
     */
    private fun sentByPartnerRole(state: PairingState, message: PairingMessage): Boolean = when (message) {
        is PairingMessage.PairVerified, is PairingMessage.PairAbort -> true
        is PairingMessage.PairInit, is PairingMessage.PairConfirm -> state.isInviterSide()
        is PairingMessage.PairResponse -> !state.isInviterSide()
    }

    /** A verified token or a proven abort: only the partner holding the handshake secret can make one. */
    private fun isHandshakeAuthenticatable(message: PairingMessage): Boolean =
        message is PairingMessage.PairVerified || (message is PairingMessage.PairAbort && message.proof != null)

    /** The inviter's partner keys are those of the PairInit it committed to; a repeat of that PairInit is honest. */
    private fun isAcceptedInit(state: PairingState.Comparing, init: PairingMessage.PairInit): Boolean =
        state.result.role == PairingRole.Inviter &&
            init.signingPublicKey.toByteArray().contentEquals(state.result.partnerSigningKey) &&
            init.agreementPublicKey.toByteArray().contentEquals(state.result.partnerAgreementKey)

    private fun Session.isActive(): Boolean = abortReason == null && lingerUntil == null

    private fun PairingState.isLinger(): Boolean = this is PairingState.Comparing && ownConfirmed && partnerConfirmed

    /**
     * Cancels [current] on both phones. [discardStored] false when the caller has already replaced the stored row
     * (join). A run that is already aborting only stops; a verified or lingering one stops without an abort.
     */
    private suspend fun cancelLocked(current: Session, discardStored: Boolean = true) {
        val comparing = current.state as? PairingState.Comparing
        val verified = comparing?.let { it.ownConfirmed && it.partnerConfirmed } == true
        if (current.lingerUntil != null || verified || current.abortReason != null) {
            stopRun(current)
            return
        }
        if (discardStored) discard(current.state)
        // The run cannot wait for the repeats; all copies are sealed now and published in the background.
        stopWithDetachedAborts(current, PairAbortReason.Cancelled, timings.abortRepeats)
        trust.refresh()
    }

    /**
     * Seals [copies] PairAbort frames now (the secrets go with the run), stops the run, and publishes them one
     * [PairingTimings.abortSpacing] apart in the background before closing the connections (ADR-043 item 9).
     */
    private fun stopWithDetachedAborts(current: Session, reason: PairAbortReason, copies: Int) {
        val frames = (0 until copies.coerceIn(0, timings.abortRepeats)).mapNotNull {
            abortMessage(
                current.state,
                reason
            )?.let { message -> (current.cipher.seal(message) as? Outcome.Success)?.value }
        }
        val subscription = current.subscription
        val topic = current.topic
        stopRun(current, closeSubscription = false)
        scope.launch {
            try {
                withTimeoutOrNull(CANCEL_PUBLISH_TIMEOUT) {
                    frames.forEachIndexed { index, frame ->
                        if (index > 0) delay(timings.abortSpacing)
                        subscription.publish(topic, frame)
                    }
                }
            } finally {
                subscription.close()
            }
        }
    }

    /**
     * Pins the partner Unverified with the Comparing state in one transaction; null when it failed (handled). The
     * source of a restore pins nothing: its partner stays until the swap (ADR-072 item 3), so only the state is saved.
     */
    private suspend fun pin(current: Session, next: PairingState.Comparing): Unit? {
        if (next.isRestoreSource()) {
            restoreRefusal(next)?.let { failure ->
                next.result.close()
                endWithAbort(current, PairAbortReason.Cancelled, failure)
                return null
            }
            return save(next)?.let {
                next.result.close()
                handleStorageError(current, it)
                null
            } ?: Unit
        }
        val partner = partnerEntity(next.result) ?: run {
            next.result.close()
            endWithAbort(current, PairAbortReason.Cancelled, PairingFailure.Storage)
            return null
        }
        val blob = wrapState(next) ?: run {
            next.result.close()
            endWithAbort(current, PairAbortReason.Cancelled, PairingFailure.Storage)
            return null
        }
        return when (val pinned = records.pinPartner(partner, blob, next.deadline)) {
            is Outcome.Success -> Unit
            is Outcome.Failure -> {
                next.result.close()
                handleStorageError(current, pinned.error.code)
                null
            }
        }
    }

    /**
     * Checked before the safety words, so the new phone never commits to a swap this phone would refuse (protocol
     * review M6, security review L3): there must be a Verified partner to replace, and the joining phone must not be
     * that partner (the lost phone joining its own restore code is a security event). Null when the restore may go on.
     */
    private suspend fun restoreRefusal(next: PairingState.Comparing): PairingFailure? {
        val partner = when (val read = records.partner()) {
            is Outcome.Failure -> return PairingFailure.Storage
            is Outcome.Success -> read.value
        }
        return when {
            partner == null || partner.verificationState != VerificationState.Verified -> PairingFailure.Storage
            partner.identityHash == next.result.partnerFingerprint.toHex() -> PairingFailure.SecurityCheckFailed
            else -> null
        }
    }

    private fun partnerEntity(result: HandshakeResult): PartnerEntity? {
        val fingerprint = result.partnerFingerprint
        val relationship = (result.relationshipSecret() as? Outcome.Success)?.value ?: return null
        val wrapped = relationship.use {
            wrapper.wrap(it, DomainLabel.WrapRelationshipSecret.associatedData(fingerprint.value))
        }
        val blob = (wrapped as? Outcome.Success)?.value ?: return null
        return PartnerEntity(
            identityHash = fingerprint.toHex(),
            nickname = "",
            signingPublicKey = result.partnerSigningKey,
            agreementPublicKey = result.partnerAgreementKey,
            wrappedRelationshipSecret = blob,
            verificationState = VerificationState.Unverified,
            pairedAt = clock.nowEpochMillis(),
            lastSeenAt = null,
            lastAppVersion = null,
        )
    }

    /** Persists [state]; returns the error code on failure. */
    private suspend fun save(state: PairingState): ErrorCode? {
        val blob = wrapState(state) ?: return ErrorCode.CRYPTO_KEYSTORE_FAILURE
        val deadline = (state as? PairingState.Comparing)?.deadline ?: state.invitation.expiryMillis
        return (records.savePendingPairing(blob, deadline) as? Outcome.Failure)?.error?.code
    }

    private fun wrapState(state: PairingState): ByteArray? {
        val encoded = (PairingStateCodec.encode(state) as? Outcome.Success)?.value ?: return null
        return SecretBytes.adopt(encoded).use { secret ->
            (wrapper.wrap(secret, DomainLabel.WrapPairingState.associatedData()) as? Outcome.Success)?.value
        }
    }

    private sealed interface Unwrapped {
        class State(val state: PairingState) : Unwrapped
        data object Transient : Unwrapped
        data object Corrupt : Unwrapped
    }

    /**
     * A failed authentication of the wrapped blob or an undecodable state is corruption; any other unwrap failure
     * (Keystore busy or unavailable) is transient and keeps the row (re-review L8, ADR-047 item 6).
     */
    private fun unwrapState(blob: ByteArray, identity: LocalIdentityKeys): Unwrapped {
        val secret = when (val unwrapped = wrapper.unwrap(blob, DomainLabel.WrapPairingState.associatedData())) {
            is Outcome.Success -> unwrapped.value
            // A failed authentication, or a key that is gone for good, can never succeed later (re-review 3, L-4).
            is Outcome.Failure -> return if (unwrapped.error.code in PERMANENT_UNWRAP_FAILURES) {
                Unwrapped.Corrupt
            } else {
                Unwrapped.Transient
            }
        }
        val decoded = secret.use { plain ->
            plain.read { PairingStateCodec.decode(it, identity, Brokers.defaults.size) }
        }
        return (decoded as? Outcome.Success)?.value?.let { Unwrapped.State(it) } ?: Unwrapped.Corrupt
    }

    /**
     * The end of a restore's linger on the source (ADR-072 item 4): the verified new identity replaces the old one,
     * which is blocked, and the history stays. A storage failure keeps the linger row, so the next unlock tries again;
     * a swap the database refuses (no Verified partner any more, or a blocked identity) ends the restore.
     */
    private suspend fun finishRestoreSwap(state: PairingState.Comparing) {
        // The pairing time is the old partner's, copied inside the swap's transaction: the same relationship, so the
        // history checks keep their coverage (security review L2).
        val partner = partnerEntity(state.result)?.copy(verificationState = VerificationState.Verified)
        if (partner == null) {
            setPhase(PairingPhase.Failed(PairingFailure.Storage))
            return
        }
        val now = clock.nowEpochMillis()
        val lineId = MessageId.of(now, random.nextBytes(MESSAGE_ID_RANDOM_BYTES)).text
        when (val swapped = records.replaceForRestore(partner, now, lineId)) {
            is Outcome.Failure -> {
                logger?.log(LogLevel.Warn, TAG, STORAGE_FAILED, listOf(LogField.Code("code", swapped.error.code)))
                setPhase(PairingPhase.Failed(PairingFailure.Storage))
            }
            is Outcome.Success -> {
                if (!swapped.value) {
                    records.clearPendingPairing()
                    setPhase(PairingPhase.Failed(PairingFailure.Storage))
                } else {
                    setPhase(PairingPhase.Idle)
                }
            }
        }
        trust.refresh()
    }

    private fun PairingState.isRestoreSource(): Boolean = invitation.restore && isInviterSide()

    /**
     * Removes the pairing row and, if [state] pinned one, its Unverified partner (never a Verified one). Before the
     * comparison nothing is pinned, so only the row goes (re-review L9).
     */
    private suspend fun discard(state: PairingState) {
        discardRow((state as? PairingState.Comparing)?.result?.partnerFingerprint?.toHex())
    }

    /** [hash] null: only the row. A failure is remembered and retried by [settleDiscard] (re-review M2). */
    private suspend fun discardRow(hash: String?) {
        val action: suspend () -> Outcome<Unit> = if (hash != null) {
            { records.discardUnverified(hash) }
        } else {
            { records.clearPendingPairing() }
        }
        runDiscard(action)
    }

    /** Runs [action]; on failure remembers it for [settleDiscard]. True when it succeeded. */
    private suspend fun runDiscard(action: suspend () -> Outcome<Unit>): Boolean {
        val done = action()
        if (done is Outcome.Failure) {
            logger?.log(LogLevel.Warn, TAG, STORAGE_FAILED, listOf(LogField.Code("code", done.error.code)))
            pendingDiscard = action
            return false
        }
        return true
    }

    /** True when no discard is outstanding (any earlier one has now succeeded). */
    private suspend fun settleDiscard(): Boolean {
        val action = pendingDiscard ?: return true
        if (action() is Outcome.Failure) return false
        pendingDiscard = null
        return true
    }

    /** STORAGE_LOCKED means the lock is closing storage: pause and keep the row. Anything else fails the pairing. */
    private suspend fun handleStorageError(current: Session, code: ErrorCode) {
        if (code == ErrorCode.STORAGE_LOCKED) {
            stopRun(current)
            setPhase(PairingPhase.Locked)
            return
        }
        logger?.log(LogLevel.Warn, TAG, STORAGE_FAILED, listOf(LogField.Code("code", code)))
        endWithAbort(current, PairAbortReason.Cancelled, PairingFailure.Storage)
    }

    /** The stored state is unreadable: which partner it pinned is unknown, so any Unverified partner goes. */
    private suspend fun failStored(hash: String?) {
        runDiscard { records.discardUnverified(hash) }
        trust.refresh()
        setPhase(PairingPhase.Failed(PairingFailure.Storage))
    }

    private suspend fun requireNoPartner(): Outcome<Unit>? = when (val partner = records.partner()) {
        is Outcome.Failure -> partner
        is Outcome.Success -> if (partner.value != null) failure(ErrorCode.PEER_ALREADY_PAIRED) else null
    }

    private fun reply(current: Session, message: () -> PairingMessage?) {
        if (!current.replies.tryAcquire(clock.monotonicNanos())) return
        message()?.let(current.outbound::trySend)
    }

    private fun sendOwnToken(current: Session, state: PairingState.Comparing) {
        ownTokenMessage(state)?.let(current.outbound::trySend)
    }

    private fun ownTokenMessage(state: PairingState.Comparing): PairingMessage.PairVerified? {
        val token = (state.result.ownVerifiedToken() as? Outcome.Success)?.value ?: return null
        return PairingMessage.PairVerified(WireBytes.of(token)).also { token.fill(0) }
    }

    private fun verifyDeadline(): Long = clock.nowEpochMillis() + timings.verifyWindow.inWholeMilliseconds

    private fun publishPhaseFor(state: PairingState) {
        when (state) {
            is PairingState.InviterWaiting -> setPhase(inviting(state, connecting = false))
            is PairingState.InviterAnswered -> setPhase(inviting(state, connecting = true))
            is PairingState.InviteeWaiting -> setPhase(
                PairingPhase.Joining(state.invitation.expiryMillis, state.invitation.restore),
            )
            is PairingState.Comparing -> publishComparing(state)
        }
    }

    private fun inviting(state: PairingState, connecting: Boolean): PairingPhase {
        val encoded = InvitationCodec.encode(state.invitation)
        val code = try {
            InvitationCodec.toText(encoded, state.invitation.restore)
        } finally {
            encoded.fill(0)
        }
        return PairingPhase.Inviting(code, state.invitation.expiryMillis, connecting, state.invitation.restore)
    }

    private fun publishComparing(state: PairingState.Comparing) = setPhase(
        PairingPhase.Comparing(
            state.result.safetyWords.words,
            state.ownConfirmed,
            state.partnerConfirmed,
            state.deadline,
            restore = state.invitation.restore,
            restoreSource = state.isRestoreSource(),
        ),
    )

    private fun setPhase(next: PairingPhase) {
        phaseState.value = next
    }

    private fun PairingState.isInviterSide(): Boolean = when (this) {
        is PairingState.InviterWaiting, is PairingState.InviterAnswered -> true
        is PairingState.InviteeWaiting -> false
        is PairingState.Comparing -> result.role == PairingRole.Inviter
    }

    private companion object {
        val TAG = LogTag.of("Pairing")
        val STORAGE_FAILED = LogEvent.of("pairing.storageFailed")
        val SECURITY_EVENT = LogEvent.of("pairing.securityEvent")
        const val JITTER_DIVISOR = 5

        /** MessageId's random part, for the restore's chat line. */
        const val MESSAGE_ID_RANDOM_BYTES = 10
        val CANCEL_PUBLISH_TIMEOUT = 10.seconds
        val HANDLER_TIMEOUT = 30.seconds
        val PERMANENT_UNWRAP_FAILURES = setOf(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, ErrorCode.CRYPTO_KEY_UNAVAILABLE)
    }
}
