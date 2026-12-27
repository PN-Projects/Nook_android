package nook.feature.call

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.collections.BoundedRecentSet
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.log.LogField
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.DeliveryHold
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.identity.IdentityFingerprint
import nook.core.crypto.identity.LocalIdentityKeys
import nook.core.protocol.WireBytes
import nook.core.protocol.mailbox.MailboxMessage
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.protocol.signaling.SignalingEnvelope
import nook.core.protocol.signaling.SignalingMessage
import nook.core.rtc.CallEnd
import nook.core.rtc.CallView
import nook.core.rtc.ChatInbound
import nook.core.rtc.ChatLink
import nook.core.rtc.ChatSend
import nook.core.rtc.ChatTransport
import nook.core.rtc.LocationInbound
import nook.core.rtc.LocationTransport
import nook.core.rtc.OverlayInbound
import nook.core.rtc.OverlayTransport
import nook.core.rtc.PartnerFeatures
import nook.core.rtc.PathKind
import nook.core.rtc.PeerIdentity
import nook.core.rtc.PeerSessionManager
import nook.core.rtc.PeerState
import nook.core.rtc.RoomView
import nook.core.rtc.RtcEngine
import nook.core.rtc.SignalingPort
import nook.core.rtc.StreamInbound
import nook.core.rtc.TransferInbound
import nook.core.rtc.TransferTransport
import nook.core.rtc.WatchInbound
import nook.core.rtc.WatchTransport
import nook.core.rtc.quality.AudioProfile
import nook.core.rtc.quality.DeviceState
import nook.core.rtc.quality.QualityControls
import nook.core.rtc.quality.QualityView
import nook.core.rtc.quality.VideoPreset
import nook.core.rtc.session.MailboxSeedMaterial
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
import nook.core.signaling.mailbox.Mailbox
import nook.core.signaling.manual.ManualExchange
import nook.core.signaling.manual.ManualOutbound
import nook.core.storage.StorageSession
import nook.core.storage.db.PartnerEntity
import nook.core.storage.db.SessionLogEntity
import nook.core.storage.db.VerificationState
import nook.core.storage.partner.IdentityStore
import nook.core.storage.partner.PartnerCapability
import nook.core.storage.partner.PartnerRecords
import nook.core.storage.partner.PartnerStatus
import nook.core.storage.partner.PartnerTrust
import nook.feature.call.byhand.answerFor
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** What the diagnostics screen shows (UX_SPEC.md section 3.8): counts and states only, never an address. */
data class CallDiagnostics(
    val listening: Boolean = false,
    val brokersConnected: Int = 0,
    val brokersTotal: Int = 0,
    val signaling: SignalingStats = SignalingStats(),
    val recentCalls: List<CallRecord> = emptyList(),
)

/**
 * A call by hand on this phone (ADR-116): [offerer] shows its code first; [code] is this phone's code as it is made;
 * [partnerCodeRead] once the partner's code was read and verified.
 */
data class ByHandView(val offerer: Boolean, val code: ManualOutbound, val partnerCodeRead: Boolean)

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
// Every argument is a distinct collaborator of the room connection; its functions are the room connection's one
// confinement domain (listening, the session manager's callbacks and the mailbox hand-offs).
@Suppress("LongParameterList", "TooManyFunctions")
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
    private val presenceShared: StateFlow<Boolean>,
    /** The asynchronous mailbox (ADR-067): seeded by every confirmed session, invites a closed partner app. */
    private val mailbox: Mailbox? = null,
    /** Whether this phone's Companion Link is on now: announced in each session as ProtocolFeatures.ALERTS. */
    private val alertsOn: () -> Boolean = { false },
    /** Whether this phone keeps short messages while closed (ADR-086): announced as SMALL_CHAT, only with ALERTS. */
    private val textsOn: () -> Boolean = { false },
    /** ADR-084: keeps a session that is up while something is on its way after Nook leaves the screen. */
    private val delivery: DeliveryHold? = null,
    /**
     * ADR-121: an outside consent hold (Intimacy Mode's Pause, through CallConsentGate) may forbid the camera; a
     * request to turn it on is then ignored. Turning it off is always allowed.
     */
    private val cameraAllowed: () -> Boolean = { true },
    /** ADR-121: false while the call must keep no session-log row (an Intimacy call, like a Private call's notes). */
    private val recorded: () -> Boolean = { true },
) : QualityControls, ChatTransport, TransferTransport, WatchTransport, OverlayTransport, LocationTransport {
    /** The signaling stack of one listening period; everything here is zeroed or closed by [close]. */
    private class Listening(
        val keys: LocalIdentityKeys,
        val keyring: SignalingKeyring,
        val topics: RoomTopics,
        val channel: SignalingChannel,
        val relay: Job,
        /** The channel's own sealer and opener: a code by hand shares its counter and replay window (ADR-116). */
        val sealer: SignalingSealer,
        val opener: SignalingOpener,
        /** This phone offers in a call by hand (the glare rule: the identity that sorts lower). */
        val offerer: Boolean,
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

        /** ADR-116: the Offer or Answer of a call by hand becomes this phone's code instead of a broker frame. */
        override suspend fun sendByHand(message: SignalingMessage, nonce: SessionNonce): Outcome<Unit> {
            val exchange = byHandExchange.value ?: return failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)
            return exchange.stage(message, nonce)
        }

        /** The partner's clock lead this listening period's opener learned (review round 2, L-3a); else 0. */
        override val partnerAheadMillis: Long get() = listening?.opener?.learnedSkewMillis ?: 0L
    }

    private val mutex = Mutex()

    /** The manual exchange of the call by hand under way, if any (ADR-116); closed with its listening period. */
    private val byHandExchange = MutableStateFlow<ManualExchange?>(null)
    private val partnerCodeRead = MutableStateFlow(false)
    private val port = RelayPort()

    /**
     * Nook's place on screen and what a delivery hold keeps, written as one value (ADR-084, protocol review M1): the
     * room connection never sees "not in front" before "held", or the reverse, so a hold never loses the session it
     * was meant to keep and a return never tears down a live one.
     */
    private val presence = MutableStateFlow(Presence(front = false, held = false))

    private val chatOpen = MutableStateFlow(false)
    private val watching = MutableStateFlow(false)

    /** A picker opened from Nook is in front (WatchTransport.setPicking): ADR-077's bounded quiet-session hold. */
    private val pickerHold = PickerHold(scope, WatchTransport.PICKER_HOLD_MILLIS) {
        // Read synchronously, at the moment the picker opens (security re-review L-1).
        presenceShared.value || chatOpen.value || watching.value
    }
    private val picking = pickerHold.picking

    private val listeningState = MutableStateFlow(false)
    private val diagnosticsState = MutableStateFlow(CallDiagnostics())
    private val pendingRing = MutableStateFlow<PendingRing?>(null)

    /** Each placed call's invitation send, so its Cancel follows it and only when it went out (review M1, L6). */
    private val invites = object : LinkedHashMap<SessionNonce, Deferred<Boolean>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SessionNonce, Deferred<Boolean>>) =
            size > RECENT_INVITES
    }

    /** Invitations the caller cancelled, and the newest send time taken: guarded by [invitations]. */
    private val cancelled = BoundedRecentSet<SessionNonce>(RECENT_INVITES)
    private var newestInvitation = Long.MIN_VALUE
    private val invitations = Any()

    @Volatile private var listening: Listening? = null

    /** The partner identity [listening] was built for. */
    private var listeningFor: String? = null
    private var callStartedAt: Long? = null
    private var callPath: PathKind = PathKind.Unknown

    /** Whether the current call must keep no session-log row, as decided when it connected (ADR-121). */
    private var callUnrecorded = false

    private val manager = PeerSessionManager(
        scope = scope,
        signaling = port,
        engine = engine,
        callsAllowed = { trust.check(PartnerCapability.Calls) },
        identity = ::peerIdentity,
        mayRing = { session.contentShown.value },
        iceConfig = settings::iceConfig,
        clock = clock,
        random = random,
        appVersionCode = appVersionCode,
        logger = logger,
        device = device?.state ?: MutableStateFlow(DeviceState()),
        // Shared sync (ADR-066), attachments (ADR-068), stickers (ADR-070), history checks (ADR-071), restore
        // (ADR-072), restored media (ADR-073), Watch Together in both modes (ADR-075, ADR-076), together signals
        // (ADR-087), live reactions (ADR-090), capture notices (ADR-101), restored shared collections (ADR-103),
        // buddy backup (ADR-104), live location (ADR-106; part 2's mailbox path and Find each other, ADR-117, bit 33,
        // the mailbox path riding the mailbox), on-screen text over a film (ADR-113, bit 32: minor-2 partners only),
        // listen and look together (ADR-118, bit 34) and the call extras (ADR-119, bit 35): all ride the session's
        // own channels.
        localFeatures = ProtocolFeatures.SHARED_SYNC or ProtocolFeatures.ATTACHMENTS or ProtocolFeatures.STICKERS or
            ProtocolFeatures.HISTORY or ProtocolFeatures.RESTORE or ProtocolFeatures.RESTORE_MEDIA or
            ProtocolFeatures.WATCH or ProtocolFeatures.WATCH_STREAM or ProtocolFeatures.TOGETHER or
            ProtocolFeatures.OVERLAY or ProtocolFeatures.CAPTURE_NOTICE or ProtocolFeatures.RESTORE_SHARED or
            ProtocolFeatures.BUDDY or ProtocolFeatures.LOCATION or ProtocolFeatures.LOCATION_MAILBOX or
            ProtocolFeatures.OVERLAY_TEXT or ProtocolFeatures.LISTEN_VIEW or ProtocolFeatures.CALL_EXTRAS,
        statusFeatures = {
            when {
                !alertsOn() -> 0L
                textsOn() -> ProtocolFeatures.ALERTS or ProtocolFeatures.SMALL_CHAT
                else -> ProtocolFeatures.ALERTS
            }
        },
        mailboxSeeds = ::adoptMailboxSeed,
        placedCalls = ::invite,
        cancelledInvitations = ::cancelInvitation,
    )

    val view: StateFlow<CallView> = manager.view
    val diagnostics: StateFlow<CallDiagnostics> = diagnosticsState.asStateFlow()

    /**
     * Whether Nook keeps its room, and whether that shows (one value from one combine, so the two never disagree):
     * - kept: Nook in front, a picker it opened in front (ADR-077), or a delivery hold keeping the session that is up
     *   (ADR-084). A hold never starts a session: with no link it adds nothing, and a link that drops is not rebuilt.
     * - visible: the partner may see Nook open (presence shared, the chat or a film open, a picker, or the hold).
     */
    private fun stay(wish: Flow<Boolean>): Flow<Stay> =
        combine(presence, picking, manager.link, wish) { place, pick, link, wanted ->
            val held = place.held && link != null
            Stay(kept = place.front || pick || held, visible = wanted || pick || held)
        }.distinctUntilChanged()

    /** The hold ended: the session it kept is let go, unless a newer hold already runs. */
    private fun letGo(place: Presence, hold: DeliveryHold): Presence =
        if (hold.holding.value) place else place.copy(held = false)

    /** Starts following storage, trust, foreground and the call. Call once. */
    fun start() {
        manager.start()
        val wish = combine(presenceShared, chatOpen, watching) { shared, open, watch -> shared || open || watch }
        val stays = stay(wish)
        val kept = stays.map { it.kept }.distinctUntilChanged()
        // The hold's end while away lets go of the session; a newer hold already running keeps it.
        delivery?.let { hold ->
            scope.launch {
                hold.holding.collect { holding ->
                    if (!holding) presence.update { place -> letGo(place, hold) }
                }
            }
        }
        scope.launch {
            combine(session.isUnlocked, session.contentShown, trust.status, kept, manager.view) {
                    unlocked, shown, status, front, call ->
                val verified = (status as? PartnerStatus.Paired)?.verified == true
                // The partner's identity is part of the policy: a restore swaps it while it stays Verified (ADR-072
                // amendment item 15), and nothing keyed to the old identity may outlive that.
                val partner = (status as? PartnerStatus.Paired)?.identityHash?.takeIf { verified }
                RoomPolicy.wanted(unlocked, verified, front, call.state.isActive(), shown) to partner
            }.distinctUntilChanged().collect { (wanted, partner) -> apply(wanted, partner) }
        }
        scope.launch { manager.view.collect(::record) }
        // ADR-116: an exchange lives only as long as its call by hand; a code is never made for another call.
        scope.launch {
            manager.view.map { it.byHand && it.state.isActive() }.distinctUntilChanged().collect { live ->
                if (!live) closeByHand()
            }
        }
        scope.launch {
            // Content shown, not just storage open: a mailbox invitation that arrives during a delivery hold waits for
            // the unlock as it would with storage locked, never rings into a call the policy ends (round 3, M1).
            combine(session.contentShown, trust.status, pendingRing) { shown, status, ring ->
                ring.takeIf { shown && (status as? PartnerStatus.Paired)?.verified == true }
            }.collect { ring ->
                if (ring == null) return@collect
                pendingRing.compareAndSet(ring, null)
                // Rings only for what is left of the caller's wait, measured from when the caller sent it (H2, M-B).
                val remaining = ring.untilMillis - clock.nowEpochMillis()
                if (remaining > 0) manager.ringFromMailbox(ring.nonce, remaining.milliseconds, ring.sentAt)
            }
        }
        // A removed, unverified or replaced partner can no longer reach this phone through the mailbox (ADR-067). A
        // status flow may skip a short-lived None, so a pairing under another identity wipes too (security review L7).
        mailbox?.let { box -> scope.launch { wipeMailboxOnTrustLoss(box) } }
        // The quiet chat session (ADR-065): kept while Nook is open and listening and no call is active; left at
        // once otherwise. A call carries chat itself. A quiet session shows the partner that Nook is open, so it is
        // kept only while presence is shared or the chat itself is on screen (rule 11, COUPLE_FEATURES.md 4).
        scope.launch {
            val callActive = manager.view.map { it.state.isActive() }.distinctUntilChanged()
            // The chat counts as closed while the picker covers it; the pick itself is the wish to talk.
            // A picker only keeps a session already wished for (security review M1): it never starts one, so with
            // presence off, opening it from anywhere but an open chat or watch session shows nothing to the partner.
            combine(listeningState, stays, callActive) { listen, stay, call ->
                listen && stay.kept && !call && stay.visible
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
        // ADR-084: the app lock starts any delivery hold just before this, synchronously. Only a session wished for at
        // the moment Nook left (presence shared, or the chat or a film open now or within the last seconds) is kept.
        val hold = delivery
        val held = !visible && hold != null && hold.holding.value && wished()
        presence.value = Presence(front = visible, held = held)
        // The hold may have ended between the read and the write; its end collector then saw nothing to let go of
        // (protocol review round 3, M1). Checked again after the write, so a held flag never outlives its hold.
        if (hold == null || !held) return
        if (!hold.holding.value) presence.update { place -> place.copy(held = false) }
    }

    fun call() = manager.call()

    /**
     * What a call by hand shows (ADR-116): this phone's role, its code once sealed, and whether the partner's code was
     * read. Null while no exchange exists.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    val byHand: StateFlow<ByHandView?> = byHandExchange
        .flatMapLatest { exchange ->
            if (exchange == null) {
                flowOf(null)
            } else {
                combine(exchange.outbound, partnerCodeRead) { code, read -> ByHandView(exchange.offerer, code, read) }
            }
        }
        .stateIn(scope, SharingStarted.Eagerly, null)

    /**
     * Whether listening is on but no rendezvous broker is connected: after [HELPER_GRACE] this is the "can't reach the
     * meeting point" state in which Connect by hand is offered (ADR-116).
     */
    val brokersUnreachable: Flow<Boolean> = combine(listeningState, fanout.health) { listen, brokers ->
        listen && brokers.none { it.state == BrokerState.Connected }
    }.distinctUntilChanged()

    /**
     * Connect by hand (ADR-116): a call whose Offer and Answer travel as codes the two people pass between the phones,
     * for networks where no broker can be reached. Needs listening (the keys of this unlock period); the code is made
     * by the listening period's own sealer and read by its own opener, so every check of a broker frame applies. False
     * when it cannot start now (locked, no verified partner).
     *
     * One exchange per call by hand (review L-1): it is made under the listening mutex, so it never belongs to a
     * listening period that is closing; a second tap while one exists keeps it (and any code it already staged); and
     * when the session manager does not start a call by hand (a ringing or confirmed call, a refused partner) or does
     * not answer within [BY_HAND_ANSWER] (review round 2, L-1), the exchange it was made for is closed at once instead
     * of waiting for listening to close, so the next tap makes a fresh one. A call by hand the manager started after
     * that wait finds no exchange for its code and fails, which the call screen shows.
     *
     * Refused codes are counted in the statistics of the listening period whose opener reads them, and only the code
     * parser's and the opener's own refusals (review round 2, L-5).
     */
    fun connectByHand(): Boolean {
        if (listening == null) return false
        scope.launch {
            val exchange = mutex.withLock {
                val current = listening ?: return@withLock null
                if (byHandExchange.value != null) return@withLock null
                ManualExchange(
                    current.sealer,
                    current.opener,
                    clock,
                    scope,
                    current.offerer,
                    rejected = current.channel::recordRejected,
                ).also {
                    byHandExchange.value = it
                    partnerCodeRead.value = false
                }
            } ?: return@launch
            val started = withTimeoutOrNull(BY_HAND_ANSWER) { manager.connectByHand().await() }
            if (started != true) closeByHand(exchange)
        }
        return true
    }

    /**
     * Reads the partner's code, from pasted text ([text]) or a scanned envelope ([envelope]); null when the call by
     * hand took it, else why it was refused: the opener's own error (signature, freshness, replay; or a malformed
     * code), counted by the exchange in its listening channel's statistics as a broker frame's would be (review L-3,
     * L-5), or PROTOCOL_INVALID_FIELD for a verified code this call by hand did not take (another step, an ended
     * attempt), or SIGNALING_WAIT_TIMEOUT when the session has not answered yet: the code is then still being
     * checked, and marked read if it is taken later ([answerFor], review round 2, L-2).
     * Call it off the main thread: opening a code is CPU work (Base32, HKDF, Ed25519, AEAD) under the opener's lock.
     */
    suspend fun readCode(text: CharSequence? = null, envelope: ByteArray? = null): ErrorCode? {
        val exchange = byHandExchange.value ?: return ErrorCode.SIGNALING_ALL_BROKERS_DOWN
        val opened = when {
            envelope != null -> exchange.openEnvelope(envelope)
            text != null -> exchange.open(text)
            else -> return ErrorCode.PROTOCOL_MALFORMED
        }
        return when (opened) {
            is Outcome.Failure -> opened.error.code
            is Outcome.Success -> {
                val taken = manager.acceptByHand(opened.value)
                answerFor(taken, scope, BY_HAND_ANSWER, BY_HAND_LATE) {
                    (byHandExchange.value === exchange).also { current -> if (current) partnerCodeRead.value = true }
                }
            }
        }
    }

    /** Closes [only] if it is still the exchange (null: whichever there is). */
    private fun closeByHand(only: ManualExchange? = null) {
        val closed = if (only == null) {
            byHandExchange.getAndUpdate { null }
        } else {
            only.takeIf { byHandExchange.compareAndSet(it, null) }
        }
        closed?.close()
        if (only == null || closed != null) partnerCodeRead.value = false
    }

    override val link: StateFlow<ChatLink?> get() = manager.link

    override val room: StateFlow<RoomView> get() = manager.room

    override val inbound: Flow<ChatInbound> get() = manager.chatInbound

    override val partnerFeatures: StateFlow<PartnerFeatures?> get() = manager.partnerFeatures

    override suspend fun sendChat(epoch: Int, payload: ByteArray): ChatSend = manager.sendChat(epoch, payload)

    override val transferInbound: Flow<TransferInbound> get() = manager.transferInbound

    override suspend fun sendTransfer(epoch: Int, payload: ByteArray): ChatSend = manager.sendTransfer(epoch, payload)

    override val watchInbound: Flow<WatchInbound> get() = manager.watchInbound

    override val linkDegraded: StateFlow<Boolean> get() = manager.linkDegraded

    override suspend fun sendWatch(epoch: Int, payload: ByteArray): ChatSend = manager.sendWatch(epoch, payload)

    override val streamInbound: Flow<StreamInbound> get() = manager.streamInbound

    override suspend fun sendStream(epoch: Int, payload: ByteArray): ChatSend = manager.sendStream(epoch, payload)

    override val streamClosed: StateFlow<Int?> get() = manager.streamClosed

    override val overlayInbound: Flow<OverlayInbound> get() = manager.overlayInbound

    override val overlayClosed: StateFlow<Int?> get() = manager.overlayClosed

    override suspend fun sendOverlay(epoch: Int, payload: ByteArray): ChatSend = manager.sendOverlay(epoch, payload)

    override val locationInbound: Flow<LocationInbound> get() = manager.locationInbound

    override val locationClosed: StateFlow<Int?> get() = manager.locationClosed

    override suspend fun sendLocation(epoch: Int, payload: ByteArray): ChatSend = manager.sendLocation(epoch, payload)

    override fun setStreaming(active: Boolean) = manager.setStreaming(active)

    override fun abortChat(epoch: Int, security: Boolean) = manager.abortChat(epoch, security)

    override fun setChatOpen(open: Boolean) {
        if (!open && chatOpen.value) wishEndedAt = clock.bootElapsedMillis()
        chatOpen.value = open
    }

    /** Boot-elapsed time the chat or a film last left the screen: the screen leaves a moment before the process. */
    @Volatile
    private var wishEndedAt = Long.MIN_VALUE / 2

    private fun wished(): Boolean = presenceShared.value || chatOpen.value || watching.value ||
        clock.bootElapsedMillis() - wishEndedAt <= RECENT_WISH_MILLIS

    override fun setWatching(active: Boolean) {
        val was = watching.value
        if (was && !active) wishEndedAt = clock.bootElapsedMillis()
        watching.value = active
        pickerHold.watchingChanged(was, active)
    }

    /** The screen turned off: a picker hold ends, as the app lock's trip does (ADR-077, security review M-1). */
    fun screenOff() = pickerHold.screenOff()

    override fun setPicking(active: Boolean) = pickerHold.set(active)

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

    /** Turns the camera on or off; "on" is ignored while a consent hold forbids it (ADR-121). */
    fun setCamera(on: Boolean) {
        if (on && !cameraAllowed()) return
        manager.setCamera(on)
    }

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
    private suspend fun apply(wanted: RoomPolicy.Wanted, partner: String?) = mutex.withLock {
        try {
            if (wanted.endCall) manager.hangup()
            if (RoomPolicy.mustRebuild(listening != null, listeningFor, partner)) {
                // Another identity (a restore's swap): end the call and the session with the old phone, and drop its
                // keyring, topics and relationship secret, before listening for the new one (security review H1).
                manager.hangup()
                closeListening()
            }
            if (wanted.listen && listening == null) {
                listening = openListening()
                listeningFor = partner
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
        // The code's sealer and opener belong to this listening period (ADR-116).
        closeByHand()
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
            val sealer = SignalingSealer(keyring, random)
            val opener = SignalingOpener(keyring, clock)
            val signaling = SignalingChannel(fanout, roomTopics, sealer, opener, clock).also { channel = it }
            fanout.ensureStarted(scope)
            signaling.start(scope)
            // Back-pressure: a full inbox suspends this relay (the channel's own buffer then fills and drops),
            // never the session manager.
            val relay = scope.launch { signaling.incoming.collect { port.inbox.send(it) } }
            // The glare rule of PeerIdentity.isOfferer, from the same two fingerprints.
            val offerer = keys.fingerprint.toHex() < keyring.partner.toHex()
            opened = Listening(keys, keyring, roomTopics, signaling, relay, sealer, opener, offerer)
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

    /**
     * ADR-067: a confirmed session reseeds the mailbox, only for a verified partner. The wipe epoch is captured here,
     * on the session loop, so an unpairing after this point refuses the seeding (security review M3). Runs off the
     * session loop; the seed is zeroed whatever happens, even if the launch is cancelled before it runs (L8).
     */
    private fun adoptMailboxSeed(material: MailboxSeedMaterial) {
        val box = mailbox ?: return material.close()
        if ((trust.status.value as? PartnerStatus.Paired)?.verified != true) return material.close()
        val epoch = box.epoch()
        scope.launch {
            material.use { seed ->
                val adopted = box.adopt(seed.generation, seed.seed, seed.initiator, epoch)
                if (adopted is Outcome.Failure) logger.debug(TAG, MAILBOX_SEED_FAILED)
            }
        }.invokeOnCompletion { material.close() }
    }

    /**
     * The Companion Link was turned off: crypto-shreds the mailbox's receiving tier on this coordinator's scope, so
     * leaving the screen cannot cancel it (ADR-067, security review L-7).
     */
    fun stopMailboxReceiving() {
        val box = mailbox ?: return
        scope.launch {
            if (box.stopReceiving() is Outcome.Failure) logger.debug(TAG, MAILBOX_WIPE_FAILED)
        }
    }

    /**
     * Wipes the mailbox whenever the partner is removed, unverified or replaced by another identity. The last partner
     * is remembered through a "no partner" state, so pairing someone else after it still counts as a replacement, and
     * a wipe that failed is tried again at every later status (security review round 4, L-1).
     */
    private suspend fun wipeMailboxOnTrustLoss(box: Mailbox) {
        var pairedWith: String? = null
        var wipeOwed = false
        trust.status.collect { status ->
            val replaced = status is PartnerStatus.Paired && pairedWith != null && pairedWith != status.identityHash
            if (status is PartnerStatus.Paired) pairedWith = status.identityHash
            // A restore's swap records the wipe it owes, so a status flow that skipped the old identity (a cold start
            // straight into the swap) still wipes (security review M3, ADR-072 amendment item 15).
            val restored = (records.mailboxWipeOwed() as? Outcome.Success)?.value == true
            val wipe = replaced || restored || !mayReachByMailbox(status)
            if (wipe || wipeOwed) wipeOwed = !wipeMailbox(box)
            if (restored && !wipeOwed) records.clearMailboxWipeOwed()
        }
    }

    /** Crypto-shreds the mailbox, retrying a failed wipe with back-off (security review M3). True when it worked. */
    private suspend fun wipeMailbox(box: Mailbox): Boolean {
        repeat(WIPE_ATTEMPTS) { attempt ->
            if (box.wipe() is Outcome.Success) return true
            delay(WIPE_BACKOFF * (attempt + 1))
        }
        logger.debug(TAG, MAILBOX_WIPE_FAILED)
        return false
    }

    /**
     * ADR-067: a call this phone places also goes to the partner's mailbox, for a Nook that is closed there. Once a
     * broker took it, the call waits longer and repeats its signaling Hello (protocol review H2).
     */
    private fun invite(nonce: SessionNonce) {
        val box = mailbox ?: return
        val bytes = nonce.bytes.toByteArray()
        val sending = scope.async {
            val sentAt = clock.nowEpochMillis()
            when (box.send(MailboxMessage.Hello(sentAt, bytes))) {
                is Outcome.Failure -> false.also { logger.debug(TAG, MAILBOX_SEND_FAILED) }
                // The call waits exactly as long as the invitation rings on the partner's phone (protocol review M-B).
                is Outcome.Success -> true.also {
                    val left = sentAt + INVITATION_LIFETIME.inWholeMilliseconds - clock.nowEpochMillis()
                    manager.invitationSent(nonce, left.milliseconds)
                }
            }
        }
        synchronized(invites) { invites[nonce] = sending }
    }

    /**
     * An invited call this phone gave up before the partner joined (ADR-067): the mailbox tells a partner whose Nook
     * is closed, so the notification stops ringing there (protocol review M-B).
     */
    private fun cancelInvitation(nonce: SessionNonce) {
        val box = mailbox ?: return
        val sending = synchronized(invites) { invites.remove(nonce) } ?: return
        val bytes = nonce.bytes.toByteArray()
        scope.launch {
            // After the invitation itself, and only if it went out: never a Cancel ahead of its Hello (review L6).
            if (!sending.await()) return@launch
            if (box.send(MailboxMessage.Cancel(clock.nowEpochMillis(), bytes)) is Outcome.Failure) {
                logger.debug(TAG, MAILBOX_SEND_FAILED)
            }
        }
    }

    /**
     * The caller gave up the invited call under [nonce] (a mailbox Cancel, ADR-067): a held invitation for it is
     * dropped, and it stops ringing and never rings again.
     */
    fun cancelFromMailbox(nonce: ByteArray) {
        if (nonce.size != SignalingEnvelope.SESSION_NONCE_SIZE) return
        val session = SessionNonce.of(WireBytes.of(nonce))
        synchronized(invitations) { cancelled.add(session) }
        pendingRing.update { held -> held?.takeUnless { it.nonce == session } }
        manager.cancelMailboxRing(session)
    }

    /**
     * A call invitation from the mailbox (ADR-067), sent at [sentAt] by the caller's clock. Kept (one, the newest)
     * until storage is unlocked and the partner verified, then rings under the caller's nonce if nothing else is going
     * on, for what is left of the caller's wait. Returns when the invitation ends (epoch milliseconds), or null when
     * it is malformed, already over, or this phone may not ring for the partner now: the Companion Link then posts no
     * notification.
     */
    fun ringFromMailbox(nonce: ByteArray, sentAt: Long): Long? {
        if (nonce.size != SignalingEnvelope.SESSION_NONCE_SIZE) return null
        val now = clock.nowEpochMillis()
        // Overflow-safe: a sentAt near Long.MAX_VALUE is refused rather than wrapping (protocol review L-F).
        if (sentAt > now + INVITATION_LIFETIME.inWholeMilliseconds) return null
        val until = sentAt + INVITATION_LIFETIME.inWholeMilliseconds
        if (until <= now || view.value.state.isActive()) return null
        // While storage is locked the partner's status reads Unknown: the invitation is held, and the session manager
        // checks the Calls capability again before it rings (security review M-2, protocol review H-new). A known
        // status refuses at once when the partner is gone or unverified, or calls are not allowed.
        val status = trust.status.value
        if (status !is PartnerStatus.Unknown) {
            if (!mayReachByMailbox(status) || trust.check(PartnerCapability.Calls) is Outcome.Failure) return null
        }
        val session = SessionNonce.of(WireBytes.of(nonce))
        // Never a notification for a call that is over: cancelled (a Cancel can overtake its Hello), ended or
        // declined here, or older than an invitation already taken (protocol review M3, security review L-5).
        val taken = synchronized(invitations) {
            // Ordering matters only against an invitation still held or ringing, so a partner clock corrected back
            // never blocks later calls (protocol review N5).
            if (pendingRing.value == null && !view.value.incomingCall) newestInvitation = Long.MIN_VALUE
            val over = session in cancelled || manager.hasEnded(session) || sentAt < newestInvitation
            if (!over) newestInvitation = sentAt
            !over
        }
        if (!taken) return null
        // One held invitation, the newest by the caller's clock.
        pendingRing.value = PendingRing(session, sentAt, until)
        return until
    }

    private class PendingRing(val nonce: SessionNonce, val sentAt: Long, val untilMillis: Long)

    /**
     * Whether a mailbox Waiting may show its notice (ADR-083, security review L3): the same trust rule as a ring, so
     * a partner that is gone or no longer verified cannot alert. Unknown while storage is locked: the frame was
     * already authenticated against the pairing's mailbox keys, which a new pairing replaces.
     */
    fun mayAlertFromMailbox(): Boolean = mayReachByMailbox(trust.status.value)

    /** The mailbox serves only a verified partner; [PartnerStatus.Unknown] (storage locked) is decided later. */
    private fun mayReachByMailbox(status: PartnerStatus): Boolean =
        status is PartnerStatus.Unknown || (status as? PartnerStatus.Paired)?.verified == true

    /** Appends one session-log row per connected call (DATA_MODEL.md: no addresses, path kind only). */
    private suspend fun record(view: CallView) {
        val started = callStartedAt
        when {
            view.state == PeerState.Connected && started == null -> {
                callStartedAt = view.connectedAtMillis ?: clock.nowEpochMillis()
                callPath = view.path
                callUnrecorded = !recorded()
            }
            view.state == PeerState.Connected -> if (view.path != PathKind.Unknown) callPath = view.path
            started != null && !view.state.isActive() -> {
                callStartedAt = null
                // ADR-121: an Intimacy call keeps no record; unrecorded at its start or at its end is enough.
                val unrecorded = callUnrecorded || !recorded()
                callUnrecorded = false
                if (unrecorded) return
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

        /** The chat or a film that left the screen this recently still counts as the wish to talk (ADR-084). */
        const val RECENT_WISH_MILLIS = 3_000L
        val QUIET_START = 5.seconds

        /** The session loop answers a by-hand step within one turn; past this something is wrong (ADR-116). */
        val BY_HAND_ANSWER = 5.seconds

        /** A code whose answer is late is still awaited this long, then forgotten (review round 2, L-2). */
        val BY_HAND_LATE = 1.minutes

        /**
         * How long a mailbox invitation lives after it was sent: the caller waits until then (at most
         * [nook.core.rtc.SessionTimeouts.invitedWait]) and the partner's phone rings until then, both measured from
         * the send (protocol review M-B). By the caller's clock, so a skew between the phones shortens or lengthens
         * the ring by that skew (normally seconds).
         */
        val INVITATION_LIFETIME = 90.seconds
        const val WIPE_ATTEMPTS = 3

        /** Recent invitations remembered for Cancel ordering and refusal; a couple places a few calls at most. */
        const val RECENT_INVITES = 8
        val WIPE_BACKOFF = 2.seconds
        val TAG = LogTag.of("RoomConnection")
        val LISTENING = LogEvent.of("room.listening")
        val FAULT = LogEvent.of("room.fault")
        val MAILBOX_SEED_FAILED = LogEvent.of("mailbox.seedFailed")
        val MAILBOX_SEND_FAILED = LogEvent.of("mailbox.sendFailed")
        val MAILBOX_WIPE_FAILED = LogEvent.of("mailbox.wipeFailed")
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

    /**
     * [shown]: content may show (StorageSession.contentShown). False while a delivery hold keeps storage open behind
     * the lock screen (ADR-084): the screen locked, so a call ends then too, as ADR-061 requires (security review
     * H-N1); the hold keeps only delivery, never a microphone or camera.
     */
    fun wanted(
        unlocked: Boolean,
        verified: Boolean,
        foreground: Boolean,
        callActive: Boolean,
        shown: Boolean = unlocked,
    ): Wanted = Wanted(
        listen = unlocked && verified && (foreground || callActive),
        endCall = callActive && (!unlocked || !verified || !shown),
    )

    /**
     * Listening built for [listeningFor] must be torn down, with any call on it, when the Verified partner is now
     * [partner]: a restore's swap changes the identity while it stays Verified (ADR-072 amendment item 15).
     */
    fun mustRebuild(listening: Boolean, listeningFor: String?, partner: String?): Boolean =
        listening && listeningFor != partner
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

/** Nook's place on screen, and whether a delivery hold keeps the session it left (ADR-084). */
private data class Presence(val front: Boolean, val held: Boolean)

/** Whether Nook keeps its room, and whether the partner may see it open. */
private data class Stay(val kept: Boolean, val visible: Boolean)
