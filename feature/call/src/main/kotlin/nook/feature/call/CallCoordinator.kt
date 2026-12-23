package nook.feature.call

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.log.LogField
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.identity.IdentityFingerprint
import nook.core.crypto.identity.LocalIdentityKeys
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.protocol.signaling.SignalingMessage
import nook.core.rtc.CallEnd
import nook.core.rtc.CallView
import nook.core.rtc.ChatInbound
import nook.core.rtc.ChatLink
import nook.core.rtc.ChatSend
import nook.core.rtc.ChatTransport
import nook.core.rtc.PartnerFeatures
import nook.core.rtc.PathKind
import nook.core.rtc.PeerIdentity
import nook.core.rtc.PeerSessionManager
import nook.core.rtc.PeerState
import nook.core.rtc.RoomView
import nook.core.rtc.RtcEngine
import nook.core.rtc.SignalingPort
import nook.core.rtc.quality.AudioProfile
import nook.core.rtc.quality.DeviceState
import nook.core.rtc.quality.QualityControls
import nook.core.rtc.quality.QualityView
import nook.core.rtc.quality.VideoPreset
import nook.core.signaling.BrokerFanout
import nook.core.signaling.BrokerState
import nook.core.signaling.RoomTopics
import nook.core.signaling.SessionNonce
import nook.core.signaling.SignalingChannel
import nook.core.signaling.SignalingKeyring
import nook.core.signaling.SignalingOpener
import nook.core.signaling.SignalingSealer
import nook.core.signaling.SignalingStats
import nook.core.signaling.VerifiedSignal
import nook.core.storage.StorageSession
import nook.core.storage.db.PartnerEntity
import nook.core.storage.db.SessionLogEntity
import nook.core.storage.db.VerificationState
import nook.core.storage.partner.IdentityStore
import nook.core.storage.partner.PartnerCapability
import nook.core.storage.partner.PartnerRecords
import nook.core.storage.partner.PartnerStatus
import nook.core.storage.partner.PartnerTrust
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** What the diagnostics screen shows (UX_SPEC.md section 3.8): counts and states only, never an address. */
data class CallDiagnostics(
    val listening: Boolean = false,
    val brokersConnected: Int = 0,
    val brokersTotal: Int = 0,
    val signaling: SignalingStats = SignalingStats(),
    val recentCalls: List<CallRecord> = emptyList(),
)

/** One past call from the local session log: when, how long, how it ended and the path. No address, no content. */
data class CallRecord(val startedAtMillis: Long, val durationMillis: Long?, val endCode: Int?, val path: String?)

/**
 * The room connection (ADR-061): owns the one [PeerSessionManager] and decides when room signaling listens.
 *
 * - **Listening:** only while storage is unlocked, the partner is verified and Nook is in the foreground, or while a
 *   call is active (so a call survives backgrounding and the app lock). A closed app does not ring; that needs the
 *   Companion Link (later milestone, ADR-060).
 * - **Keys:** listening holds its own unlock of the identity keys and a copy of the relationship secret, zeroed
 *   when listening stops. Each call attempt gets another fresh unlock, owned and zeroed by the session manager.
 * - **Trust:** calls are allowed only for a verified partner (PartnerCapability.Calls); losing verification or the
 *   partner hangs up at once.
 *
 * All listening changes run under one mutex, so start and stop never interleave. Thread-safe.
 */
// Every argument is a distinct collaborator of the room connection.
@Suppress("LongParameterList")
class CallCoordinator(
    private val session: StorageSession,
    private val records: PartnerRecords,
    private val identities: IdentityStore,
    private val trust: PartnerTrust,
    private val fanout: BrokerFanout,
    private val settings: ConnectionSettingsStore,
    engine: RtcEngine,
    private val device: CallDeviceMonitor?,
    private val clock: NookClock,
    private val random: SecureRandomSource,
    private val scope: CoroutineScope,
    appVersionCode: Long,
    private val logger: NookLogger,
    /** Whether this person shares that Nook is open (COUPLE_FEATURES.md section 4); off until known. */
    private val presenceShared: Flow<Boolean>,
) : QualityControls, ChatTransport {
    /** The signaling stack of one listening period; everything here is zeroed or closed by [close]. */
    private class Listening(
        val keys: LocalIdentityKeys,
        val keyring: SignalingKeyring,
        val topics: RoomTopics,
        val channel: SignalingChannel,
        val relay: Job,
    ) {
        // Each step stands alone: a throwing channel close must not skip zeroing the keyring and identity keys.
        fun close() = closeEach(
            listOf({ relay.cancel() }, channel::close, keyring::close, topics::close, keys::close),
        )
    }

    /** Bridges the session manager to whichever signaling channel is listening now. */
    private inner class RelayPort : SignalingPort {
        val inbox = Channel<VerifiedSignal>(RELAY_CAPACITY)
        override val incoming: Flow<VerifiedSignal> = inbox.receiveAsFlow()

        override suspend fun send(message: SignalingMessage, nonce: SessionNonce): Outcome<Unit> {
            val channel = listening?.channel ?: return failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)
            return channel.send(message, nonce)
        }
    }

    private val mutex = Mutex()
    private val port = RelayPort()
    private val foreground = MutableStateFlow(false)
    private val listeningState = MutableStateFlow(false)
    private val chatOpen = MutableStateFlow(false)
    private val diagnosticsState = MutableStateFlow(CallDiagnostics())

    @Volatile private var listening: Listening? = null
    private var callStartedAt: Long? = null
    private var callPath: PathKind = PathKind.Unknown

    private val manager = PeerSessionManager(
        scope = scope,
        signaling = port,
        engine = engine,
        callsAllowed = { trust.check(PartnerCapability.Calls) },
        identity = ::peerIdentity,
        iceConfig = settings::iceConfig,
        clock = clock,
        random = random,
        appVersionCode = appVersionCode,
        logger = logger,
        device = device?.state ?: MutableStateFlow(DeviceState()),
        // This build carries shared collections sync in the chat ratchet (ADR-066); announced so the partner uses it.
        localFeatures = ProtocolFeatures.SHARED_SYNC,
    )

    val view: StateFlow<CallView> = manager.view
    val diagnostics: StateFlow<CallDiagnostics> = diagnosticsState.asStateFlow()

    /** Starts following storage, trust, foreground and the call. Call once. */
    fun start() {
        manager.start()
        scope.launch {
            combine(session.isUnlocked, trust.status, foreground, manager.view) { unlocked, status, front, call ->
                val verified = (status as? PartnerStatus.Paired)?.verified == true
                RoomPolicy.wanted(unlocked, verified, front, call.state.isActive())
            }.distinctUntilChanged().collect { wanted -> apply(wanted) }
        }
        scope.launch { manager.view.collect(::record) }
        // The quiet chat session (ADR-065): kept while Nook is open and listening and no call is active; left at
        // once otherwise. A call carries chat itself. A quiet session shows the partner that Nook is open, so it is
        // kept only while presence is shared or the chat itself is on screen (rule 11, COUPLE_FEATURES.md 4).
        scope.launch {
            val callActive = manager.view.map { it.state.isActive() }.distinctUntilChanged()
            val visible = combine(presenceShared, chatOpen) { shared, open -> shared || open }
            combine(listeningState, foreground, callActive, visible) { listen, front, call, show ->
                listen && front && !call && show
            }
                .distinctUntilChanged()
                .collectLatest { wanted -> if (wanted) keepQuietSession() else manager.leaveRoom() }
        }
        device?.let { monitor ->
            // The phone's network, heat and battery are watched only while a call is active.
            scope.launch {
                manager.view.map { it.state.isActive() }.distinctUntilChanged().collect { active ->
                    if (active) monitor.start() else monitor.stop()
                }
            }
            scope.launch { monitor.networkChanges.collect { manager.onNetworkChanged() } }
        }
        scope.launch {
            fanout.health.collect { brokers ->
                diagnosticsState.value = diagnosticsState.value.copy(
                    brokersConnected = brokers.count { it.state == BrokerState.Connected },
                    brokersTotal = brokers.size,
                )
            }
        }
    }

    /** Whether Nook is visible (from the process lifecycle in the app module). */
    fun setForeground(visible: Boolean) {
        foreground.value = visible
    }

    fun call() = manager.call()

    override val link: StateFlow<ChatLink?> get() = manager.link

    override val room: StateFlow<RoomView> get() = manager.room

    override val inbound: Flow<ChatInbound> get() = manager.chatInbound

    override val partnerFeatures: StateFlow<PartnerFeatures?> get() = manager.partnerFeatures

    override suspend fun sendChat(epoch: Int, payload: ByteArray): ChatSend = manager.sendChat(epoch, payload)

    override fun abortChat(epoch: Int, security: Boolean) = manager.abortChat(epoch, security)

    override fun setChatOpen(open: Boolean) {
        chatOpen.value = open
    }

    /**
     * Opens quiet sessions until cancelled (the policy changed). The partner's phone joins when Nook is open there;
     * when it is not, the announcement ends after its wait and is repeated after [QuietBackoff]. The partner opening
     * Nook announces too, so the repeat only covers a lost announcement. A security failure stops it until the
     * policy changes again (Nook goes to the background and is opened again): a hostile or broken peer is never
     * retried in a loop.
     */
    private suspend fun keepQuietSession() {
        var failures = 0
        while (true) {
            manager.connectRoom()
            val began = withTimeoutOrNull(QUIET_START) { manager.room.first { it.state.isActive() } }
            var connected = false
            if (began != null) {
                manager.room.takeWhile { it.state.isActive() }.collect { view ->
                    connected = connected || view.state == PeerState.Connected
                }
            }
            val ended = manager.room.value
            // The session manager no longer joins either (security review M1); the safety notice stays up.
            if (ended.securityAlert) return
            val outcome = when {
                // A session that failed after connecting (the partner's ended as a security failure) backs off like
                // any failure rather than reconnecting within seconds (protocol review N-H2).
                ended.state == PeerState.Failed -> QuietBackoff.Outcome.Failed
                connected -> QuietBackoff.Outcome.Connected
                began == null || ended.unanswered -> QuietBackoff.Outcome.Unanswered
                else -> QuietBackoff.Outcome.Failed
            }
            failures = if (outcome == QuietBackoff.Outcome.Failed) failures + 1 else 0
            val jitter = random.nextLong(QuietBackoff.JITTER_MILLIS.toLong()).toInt()
            delay(QuietBackoff.next(outcome, failures, jitter))
        }
    }

    fun decline() = manager.decline()

    fun hangup() = manager.hangup()

    fun setMicrophone(on: Boolean) = manager.setMicrophone(on)

    fun setCamera(on: Boolean) = manager.setCamera(on)

    fun switchCamera() = manager.switchCamera()

    fun setSpeakerphone(on: Boolean) = manager.setSpeakerphone(on)

    fun setCovered(on: Boolean) = manager.setCovered(on)

    override fun setLowData(on: Boolean) = manager.setLowData(on)

    override fun setPreset(preset: VideoPreset) = manager.setPreset(preset)

    override fun setAudioProfile(profile: AudioProfile) = manager.setAudioProfile(profile)

    override val call: StateFlow<CallView> get() = manager.view

    /** The Quality Lab's live view (CALL_QUALITY.md section 6); memory only. */
    override val quality: StateFlow<QualityView?> get() = manager.quality

    /** Reads the recent calls into [diagnostics]. O(cap) with the session log capped by storage. */
    suspend fun refreshDiagnostics() {
        val calls = session.withStorage { storage ->
            storage.database.logDao().recentSessionLogs(RECENT_CALLS).map {
                CallRecord(it.startAt, it.endAt?.let { end -> end - it.startAt }, it.endReasonCode, it.icePath)
            }
        }
        val stats = listening?.channel?.stats?.value ?: SignalingStats()
        diagnosticsState.value = diagnosticsState.value.copy(
            listening = listening != null,
            signaling = stats,
            recentCalls = (calls as? Outcome.Success)?.value.orEmpty(),
        )
    }

    /**
     * Fails closed (security review N-M1): if anything here throws, listening stops (keys zeroed) and any call is
     * hung up, so a fault can never leave signaling listening or keys resident after a lock. The next change of
     * lock, trust or foreground state tries again.
     */
    // Deliberately broad: any failure while applying the policy must end in the closed state.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun apply(wanted: RoomPolicy.Wanted) = mutex.withLock {
        try {
            if (wanted.endCall) manager.hangup()
            if (wanted.listen && listening == null) {
                listening = openListening()
            } else if (!wanted.listen) {
                closeListening()
            }
        } catch (cancelled: CancellationException) {
            closeListening()
            throw cancelled
        } catch (_: Exception) {
            manager.hangup()
            closeListening()
            logger.debug(TAG, FAULT)
        }
        diagnosticsState.value = diagnosticsState.value.copy(listening = listening != null)
        listeningState.value = listening != null
        logger.debug(TAG, LISTENING) { listOf(LogField.Flag("on", listening != null)) }
    }

    private fun closeListening() {
        // A quiet session never outlives listening (security review L5); a call is left to its own rules.
        manager.leaveRoom()
        val current = listening
        listening = null
        current?.let { runCatching { it.close() } }
    }

    /** Builds one listening period's signaling stack; null (logged by code) if any part is unavailable. */
    private suspend fun openListening(): Listening? {
        val keys = (identities.unlock() as? Outcome.Success)?.value ?: return null
        val partner = verifiedPartner() ?: return null.also { keys.close() }
        val keyring = when (
            val created = SignalingKeyring.create(keys, partner.signingPublicKey, partner.agreementPublicKey)
        ) {
            is Outcome.Failure -> return null.also { keys.close() }
            is Outcome.Success -> created.value
        }
        val relationship = (unwrapRelationship(partner) as? Outcome.Success)?.value ?: run {
            keyring.close()
            keys.close()
            return null
        }
        var topics: RoomTopics? = null
        var channel: SignalingChannel? = null
        var opened: Listening? = null
        try {
            val roomTopics = relationship.use { RoomTopics(it, keys.fingerprint, keyring.partner) }
                .also { topics = it }
            val signaling = SignalingChannel(
                fanout,
                roomTopics,
                SignalingSealer(keyring, random),
                SignalingOpener(keyring, clock),
                clock,
            ).also { channel = it }
            fanout.ensureStarted(scope)
            signaling.start(scope)
            // Back-pressure: a full inbox suspends this relay (the channel's own buffer then fills and drops),
            // never the session manager.
            val relay = scope.launch { signaling.incoming.collect { port.inbox.send(it) } }
            opened = Listening(keys, keyring, roomTopics, signaling, relay)
        } finally {
            // Fail closed: if any step threw or was cancelled, close what was built, newest first, so a fault
            // never leaves identity or signaling keys in memory.
            if (opened == null) {
                closeEach(
                    listOfNotNull(channel?.let { it::close }, topics?.let { it::close }, keyring::close, keys::close),
                )
            }
        }
        return opened
    }

    private suspend fun verifiedPartner(): PartnerEntity? =
        (records.partner() as? Outcome.Success)?.value?.takeIf { it.verificationState == VerificationState.Verified }

    private fun unwrapRelationship(partner: PartnerEntity) = session.identityWrapper.unwrap(
        partner.wrappedRelationshipSecret,
        DomainLabel.WrapRelationshipSecret.associatedData(
            IdentityFingerprint.of(partner.signingPublicKey, partner.agreementPublicKey).value,
        ),
    )

    /** A fresh unlock for one attempt; the session manager owns and zeroes it. */
    private suspend fun peerIdentity(): Outcome<PeerIdentity> {
        val partner = when (val row = records.partner()) {
            is Outcome.Failure -> return row
            is Outcome.Success -> row.value ?: return failure(ErrorCode.PEER_NO_PARTNER)
        }
        val keys = when (val unlocked = identities.unlock()) {
            is Outcome.Failure -> return unlocked
            is Outcome.Success -> unlocked.value
        }
        return when (val relationship = unwrapRelationship(partner)) {
            is Outcome.Failure -> relationship.also { keys.close() }
            is Outcome.Success -> Outcome.Success(
                PeerIdentity(keys, partner.signingPublicKey, partner.agreementPublicKey, relationship.value),
            )
        }
    }

    /** Appends one session-log row per connected call (DATA_MODEL.md: no addresses, path kind only). */
    private suspend fun record(view: CallView) {
        val started = callStartedAt
        when {
            view.state == PeerState.Connected && started == null -> {
                callStartedAt = view.connectedAtMillis ?: clock.nowEpochMillis()
                callPath = view.path
            }
            view.state == PeerState.Connected -> if (view.path != PathKind.Unknown) callPath = view.path
            started != null && !view.state.isActive() -> {
                callStartedAt = null
                val entry = SessionLogEntity(
                    startAt = started,
                    endAt = clock.nowEpochMillis(),
                    endReasonCode = view.error?.stableId ?: endCode(view.lastEnd),
                    icePath = callPath.name,
                    averageRttMs = null,
                    worstRttMs = null,
                    modeFlags = 0,
                )
                session.withStorage { it.database.logDao().appendSessionLog(entry) }
            }
        }
    }

    private fun endCode(end: CallEnd): Int = end.ordinal

    private fun PeerState.isActive(): Boolean = this != PeerState.Idle && this != PeerState.Failed

    private companion object {
        const val RELAY_CAPACITY = 64
        const val RECENT_CALLS = 20
        val QUIET_START = 5.seconds
        val TAG = LogTag.of("RoomConnection")
        val LISTENING = LogEvent.of("room.listening")
        val FAULT = LogEvent.of("room.fault")
    }
}

/**
 * When the room connection listens and when it ends a call (ADR-061). Pure, so the policy is tested directly.
 * - Listening needs unlocked storage and a verified partner, and either Nook in the foreground or an active call.
 * - A call ends at once when storage locks or the partner is no longer verified (security review N-M2): this does
 *   not depend on any other feature forgetting the trust state on lock.
 */
internal object RoomPolicy {
    data class Wanted(val listen: Boolean, val endCall: Boolean)

    fun wanted(unlocked: Boolean, verified: Boolean, foreground: Boolean, callActive: Boolean): Wanted = Wanted(
        listen = unlocked && verified && (foreground || callActive),
        endCall = callActive && (!unlocked || !verified),
    )
}

/**
 * When the next quiet session is announced (ADR-065). Pure, so it is tested directly.
 * - After a session that connected and ended: soon (the partner may just have switched apps), [RECONNECT].
 * - After failures: doubling from [RECONNECT] up to [MAX_BACKOFF], so an attacker breaking sessions cannot make
 *   the phone announce in a tight loop.
 * - After an announcement nobody answered: [REANNOUNCE] plus jitter (the partner's own opening announces too).
 */
internal object QuietBackoff {
    val RECONNECT = 3.seconds
    val MAX_BACKOFF = 60.seconds
    val REANNOUNCE = 90.seconds
    const val JITTER_MILLIS = 30_000

    /** How the last quiet session ended. */
    enum class Outcome {
        /** It connected and later ended: reconnect soon. */
        Connected,

        /** Nobody joined (Nook is not open on the partner's phone), or it never started: announce again later. */
        Unanswered,

        /** It was answered but failed to connect: exponential back-off. */
        Failed,
    }

    /** ADR-065: 3 s after a session; 90 to 120 s after an unanswered one; 6 s doubling to 60 s after failures. */
    fun next(outcome: Outcome, failures: Int, jitterMillis: Int): Duration {
        val jitter = jitterMillis.coerceIn(0, JITTER_MILLIS).milliseconds
        return when (outcome) {
            Outcome.Connected -> RECONNECT
            Outcome.Unanswered -> REANNOUNCE + jitter
            Outcome.Failed -> minOf(RECONNECT * (1 shl failures.coerceIn(0, MAX_DOUBLINGS)), MAX_BACKOFF)
        }
    }

    private const val MAX_DOUBLINGS = 5
}

/** Runs every close step even if earlier ones throw, so secrets later in the list are still zeroed. O(steps). */
internal fun closeEach(steps: List<() -> Unit>) {
    steps.forEach { step -> runCatching(step) }
}
