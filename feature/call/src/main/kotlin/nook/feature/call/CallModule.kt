package nook.feature.call

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import nook.core.common.egress.EgressPolicy
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.DeliveryHold
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.NotificationQuiet
import nook.core.common.platform.SecureRandomSource
import nook.core.crypto.DomainLabel
import nook.core.crypto.keystore.AndroidKeystoreKeyWrapper
import nook.core.crypto.keystore.WrappingPolicy
import nook.core.designsystem.secure.ScreenCapture
import nook.core.rtc.ChatTransport
import nook.core.rtc.LocationMailbox
import nook.core.rtc.LocationTransport
import nook.core.rtc.OverlayTransport
import nook.core.rtc.TransferTransport
import nook.core.rtc.WatchTransport
import nook.core.rtc.overlay.LiveReactions
import nook.core.rtc.overlay.LiveText
import nook.core.rtc.overlay.OverlayRefusal
import nook.core.rtc.quality.AudioProfile
import nook.core.rtc.quality.QualityControls
import nook.core.rtc.webrtc.CallVideo
import nook.core.rtc.webrtc.WebRtcEngine
import nook.core.signaling.BrokerFanout
import nook.core.signaling.mailbox.EarlyInbox
import nook.core.signaling.mailbox.Mailbox
import nook.core.storage.StorageLayout
import nook.core.storage.StorageSession
import nook.core.storage.notice.NoticeMirror
import nook.core.storage.partner.IdentityStore
import nook.core.storage.partner.PartnerRecords
import nook.core.storage.partner.PartnerTrust
import nook.core.storage.sharing.SharedItem
import nook.core.storage.sharing.SharingSettings
import nook.feature.call.companion.CompanionSettings
import nook.feature.call.companion.CompanionState
import nook.feature.call.companion.KeystoreMailboxVault
import nook.feature.call.companion.MailboxLocationLink
import nook.feature.call.extras.CallExtras
import nook.feature.call.mode.CallConsentGate
import nook.feature.call.mode.CallModeControls
import nook.feature.call.mode.CallModes
import nook.feature.call.notes.CallNoteLines
import nook.feature.call.notes.CallNoteStore
import nook.feature.call.notes.CallNotes
import nook.feature.call.notes.RoomCallNoteStore
import java.io.File
import java.time.ZoneId
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object CallModule {
    /** The native engine; also the source of call video for the screen. Loads nothing until the first call. */
    @Provides
    @Singleton
    fun webRtcEngine(@ApplicationContext context: Context): WebRtcEngine = WebRtcEngine(context)

    @Provides
    fun callVideo(engine: WebRtcEngine): CallVideo = engine

    /** What the Quality Lab may read and change (feature:qualitylab depends on core:rtc only). */
    @Provides
    fun qualityControls(coordinator: CallCoordinator): QualityControls = coordinator

    /** The chat pipe (feature:chat depends on core modules only, ADR-065). */
    @Provides
    fun chatTransport(coordinator: CallCoordinator): ChatTransport = coordinator

    /** The attachment pipe, the same session's transfer channel (ADR-068). */
    @Provides
    fun transferTransport(coordinator: CallCoordinator): TransferTransport = coordinator

    /** Watch Together's pipe, the same session's control channel (ADR-075). */
    @Provides
    fun watchTransport(coordinator: CallCoordinator): WatchTransport = coordinator

    /** Live reactions' pipe, the same session's overlay channel (ADR-090). */
    @Provides
    fun overlayTransport(coordinator: CallCoordinator): OverlayTransport = coordinator

    /** Live location's pipe, the same session's location channel (ADR-106); feature:location takes it from here. */
    @Provides
    fun locationTransport(coordinator: CallCoordinator): LocationTransport = coordinator

    /** Location's mailbox path (ADR-117): fed by the Companion Link's inbox; feature:location publishes on it. */
    @Provides
    @Singleton
    fun mailboxLocationLink(mailbox: Mailbox): MailboxLocationLink = MailboxLocationLink(mailbox)

    @Provides
    fun locationMailbox(link: MailboxLocationLink): LocationMailbox = link

    /**
     * Live reactions for every screen that floats them (ADR-090): the call and the player share one source, so
     * feature:watch takes it from here without importing this feature. Its faults are dropped quietly (no details).
     */
    @Provides
    @Singleton
    fun liveReactions(
        overlay: OverlayTransport,
        clock: NookClock,
        random: SecureRandomSource,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
        // ADR-119: overlay types 3 and 4 go to the call extras, after the overlay's own checks, and both read the one
        // refusal record, so a malformed payload of any type turns the whole overlay off.
        extras: CallExtras,
        refusal: OverlayRefusal,
    ): LiveReactions {
        val scope = CoroutineScope(
            SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ -> logger.debug(TAG, FAULT) },
        )
        return LiveReactions(overlay, clock, random, scope, setOf(extras), refusal)
    }

    /**
     * On-screen text over a film (ADR-113): rides the same overlay as live reactions, which reads it for both, so
     * feature:watch takes it from here without importing this feature. Its faults are dropped quietly (no details).
     */
    @Provides
    @Singleton
    fun liveText(
        reactions: LiveReactions,
        overlay: OverlayTransport,
        clock: NookClock,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
    ): LiveText {
        val scope = CoroutineScope(
            SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ -> logger.debug(TAG, FAULT) },
        )
        return LiveText(reactions, overlay, clock, scope)
    }

    @Provides
    @Singleton
    fun connectionSettings(session: StorageSession, egress: EgressPolicy): ConnectionSettingsStore =
        ConnectionSettingsStore(session, egress)

    /**
     * The mailbox key tiers (ADR-067), each its own Keystore key in the no-backup key directory, gone with every other
     * key on a wipe (see KeystoreMailboxVault):
     *
     * - sending: needs an unlocked device (least privilege: calls are placed only then);
     * - receiving: no user authentication, so the Companion Link opens invitations while the phone is locked; kept
     *   only while "Ring when Nook is closed" is on, and shredded when it is turned off.
     */
    @Provides
    @Singleton
    @Suppress("LongParameterList") // Dagger provider: each argument is one injected dependency.
    fun mailbox(
        @ApplicationContext context: Context,
        fanout: BrokerFanout,
        clock: NookClock,
        random: SecureRandomSource,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
        companion: CompanionSettings,
        early: EarlyInbox,
    ): Mailbox {
        val keys = StorageLayout.of(context).keyDirectory
        val sending = KeystoreMailboxVault(
            File(keys, MAILBOX_SEND_FILE),
            AndroidKeystoreKeyWrapper(MAILBOX_SEND_ALIAS, WrappingPolicy(unlockedDeviceRequired = true)),
            dispatchers,
        )
        val receiving = KeystoreMailboxVault(
            File(keys, MAILBOX_RECEIVE_FILE),
            AndroidKeystoreKeyWrapper(MAILBOX_RECEIVE_ALIAS, WrappingPolicy()),
            dispatchers,
        )
        val scope = CoroutineScope(
            SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ -> logger.debug(TAG, FAULT) },
        )
        return Mailbox(sending, receiving, companion.enabled, fanout, clock, random, scope, logger, early = early)
    }

    /**
     * Short messages kept for the chat while Nook is closed (ADR-086), write-only while closed: the sealed box under a
     * Keystore key with no user authentication (the service appends to it in the background), the private key that
     * opens it under a second key usable only while the device is unlocked. On only while the Companion Link and
     * "Receive short messages while Nook is closed" are both on; turned off, both records are crypto-shredded. The
     * chat moves the messages in after an unlock.
     */
    @Provides
    @Singleton
    fun earlyInbox(
        @ApplicationContext context: Context,
        clock: NookClock,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
        random: SecureRandomSource,
        companion: CompanionSettings,
    ): EarlyInbox {
        val directory = StorageLayout.of(context).keyDirectory
        val box = KeystoreMailboxVault(
            File(directory, EARLY_INBOX_FILE),
            AndroidKeystoreKeyWrapper(EARLY_INBOX_ALIAS, WrappingPolicy()),
            dispatchers,
            associatedData = DomainLabel.WrapEarlyInbox.associatedData(),
            maxBlob = EarlyInbox.MAX_BOX.toLong() + KeystoreMailboxVault.WRAP_OVERHEAD,
        )
        // Security review M2: what is kept cannot be read back while the device is locked.
        val keys = KeystoreMailboxVault(
            File(directory, EARLY_KEYS_FILE),
            AndroidKeystoreKeyWrapper(EARLY_KEYS_ALIAS, WrappingPolicy(unlockedDeviceRequired = true)),
            dispatchers,
            associatedData = DomainLabel.WrapEarlyKeys.associatedData(),
            maxBlob = EarlyInbox.KEYS_SIZE.toLong() + KeystoreMailboxVault.WRAP_OVERHEAD,
        )
        val scope = CoroutineScope(
            SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ -> logger.debug(TAG, FAULT) },
        )
        val on = combine(companion.enabled, companion.earlyTexts) { link, texts -> link && texts }
            .stateIn(scope, SharingStarted.Eagerly, companion.enabled.value && companion.earlyTexts.value)
        return EarlyInbox(box, keys, on, clock, random, scope, logger)
    }

    @Provides
    @Singleton
    fun companionSettings(@ApplicationContext context: Context): CompanionSettings = CompanionSettings(context)

    /** The one room connection for the life of the process (ADR-061). */
    @Provides
    @Singleton
    // Every argument is a distinct collaborator of the room connection.
    @Suppress("LongParameterList")
    fun callCoordinator(
        @ApplicationContext context: Context,
        session: StorageSession,
        records: PartnerRecords,
        identities: IdentityStore,
        trust: PartnerTrust,
        fanout: BrokerFanout,
        settings: ConnectionSettingsStore,
        engine: WebRtcEngine,
        clock: NookClock,
        random: SecureRandomSource,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
        sharing: SharingSettings,
        mailbox: Mailbox,
        ringer: CallRinger,
        companion: CompanionSettings,
        delivery: DeliveryHold,
        consent: CallConsentGate,
    ): CallCoordinator {
        val notices = NoticeMirror(context)
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        // ENGINEERING_STANDARDS 2.10: a fault in one job of the room connection is logged (no details) and never takes
        // the app down; the session manager supervises its own loops (review L-10).
        val scope = CoroutineScope(
            SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ -> logger.debug(TAG, FAULT) },
        )
        return CallCoordinator(
            session = session,
            records = records,
            identities = identities,
            trust = trust,
            fanout = fanout,
            settings = settings,
            engine = PermittedEngine(engine) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED
            },
            device = CallDeviceMonitor(context),
            clock = clock,
            random = random,
            scope = scope,
            appVersionCode = PackageInfoCompat.getLongVersionCode(info),
            logger = logger,
            presenceShared = sharing.shared(SharedItem.Presence),
            mailbox = mailbox,
            // Announced only when a Waiting would show here (security review M2, round 2): the link switched on and
            // running, notifications allowed, and message notifications not hidden. Read at each session's start.
            alertsOn = {
                companion.enabled.value && CompanionState.status.value.running &&
                    NotificationManagerCompat.from(context).areNotificationsEnabled() && !notices.hidden()
            },
            // ADR-086: only with the alerts above (the coordinator never announces it alone).
            textsOn = { companion.earlyTexts.value },
            delivery = delivery,
            // ADR-121: an Intimacy call's Pause forbids the camera; its call keeps no session-log row.
            cameraAllowed = { !consent.veiled.value },
            recorded = { !consent.unrecorded },
        ).also { coordinator ->
            coordinator.start()
            // ADR-121: a Pause turns this phone's camera off at once; "on" stays refused until it is lifted.
            scope.launch { consent.veiled.filter { it }.collect { coordinator.setCamera(false) } }
            // ADR-083: a ringing call rings the phone (ringtone and vibration by the ringer mode) until it is answered,
            // declined, cancelled or times out.
            scope.launch {
                // The same test as the call screen's: an incoming call not yet running (round 3, L6).
                coordinator.view.map { it.incomingCall && !it.state.isActive() }
                    .distinctUntilChanged()
                    .collect { ringing -> ringer.ring(CallRinger.Source.Room, ringing) }
            }
        }
    }

    /**
     * The call's Date Mode (ADR-096), one for the process like the room connection. Main thread: a Private call holds
     * ScreenCapture's protection, which is UI state. Faults are logged without details and never end the app.
     */
    @Provides
    @Singleton
    fun callModes(coordinator: CallCoordinator, clock: NookClock, logger: NookLogger): CallModes {
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Main.immediate +
                CoroutineExceptionHandler { _, _ -> logger.debug(TAG, MODE_FAULT) },
        )
        val controls = object : CallModeControls {
            override val active = coordinator.view.map { it.state.isActive() }

            override fun audioProfile(): AudioProfile = coordinator.view.value.audioProfile

            override fun lowData(): Boolean = coordinator.view.value.lowData

            override fun setCamera(on: Boolean) = coordinator.setCamera(on)

            override fun setAudioProfile(profile: AudioProfile) = coordinator.setAudioProfile(profile)

            override fun call() = coordinator.call()

            override fun hangup() = coordinator.hangup()
        }
        // A Private call holds the secure flag and the notification quiet (ADR-096) for exactly as long as it runs.
        return CallModes(
            controls,
            clock,
            ZoneId::systemDefault,
            scope,
            ScreenCapture::protect,
            NotificationQuiet::hold,
        ).also { it.start() }
    }

    /** Call notes' storage (ADR-114): the encrypted database, this phone only. */
    @Provides
    @Singleton
    fun callNoteStore(session: StorageSession, dispatchers: DispatcherProvider): CallNoteStore =
        RoomCallNoteStore(session, dispatchers)

    /**
     * Private call notes (ADR-114), one for the process. The chat's "Call note" lines come through [CallNoteLines],
     * which the app binds to the chat engine. Faults are logged without details and never end the app.
     */
    @Provides
    @Singleton
    @Suppress("LongParameterList") // Dagger provider: each argument is one injected dependency.
    fun callNotes(
        store: CallNoteStore,
        lines: CallNoteLines,
        random: SecureRandomSource,
        clock: NookClock,
        modes: CallModes,
        coordinator: CallCoordinator,
        session: StorageSession,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
    ): CallNotes {
        val scope = CoroutineScope(
            SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ -> logger.debug(TAG, NOTE_FAULT) },
        )
        return CallNotes(
            store = store,
            lines = lines,
            random = random,
            clock = clock,
            modes = modes.state,
            inCall = coordinator.view.map { it.state.isActive() },
            unlocked = session.isUnlocked,
            scope = scope,
        ).also { it.start() }
    }

    /** One ringer for the process: the room connection and the Companion Link share its single sound. */
    @Provides
    @Singleton
    fun callRinger(@ApplicationContext context: Context): CallRinger = CallRinger(context)

    private const val MAILBOX_SEND_FILE = "mailbox-send.key"
    private const val MAILBOX_SEND_ALIAS = "mailbox.send"
    private const val MAILBOX_RECEIVE_FILE = "mailbox-receive.key"
    private const val MAILBOX_RECEIVE_ALIAS = "mailbox.receive"
    private const val EARLY_INBOX_FILE = "early-inbox.key"
    private const val EARLY_INBOX_ALIAS = "early.inbox"
    private const val EARLY_KEYS_FILE = "early-keys.key"
    private const val EARLY_KEYS_ALIAS = "early.keys"
    private val TAG = LogTag.of("RoomConnection")
    private val FAULT = LogEvent.of("room.fault")
    private val MODE_FAULT = LogEvent.of("call.modeFault")
    private val NOTE_FAULT = LogEvent.of("call.noteFault")
}
