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
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import nook.core.common.egress.EgressPolicy
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.DeliveryHold
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.crypto.keystore.AndroidKeystoreKeyWrapper
import nook.core.crypto.keystore.WrappingPolicy
import nook.core.rtc.ChatTransport
import nook.core.rtc.TransferTransport
import nook.core.rtc.WatchTransport
import nook.core.rtc.quality.QualityControls
import nook.core.rtc.webrtc.CallVideo
import nook.core.rtc.webrtc.WebRtcEngine
import nook.core.signaling.BrokerFanout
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
import java.io.File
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
        return Mailbox(sending, receiving, companion.enabled, fanout, clock, random, scope, logger)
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
            delivery = delivery,
        ).also { coordinator ->
            coordinator.start()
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

    /** One ringer for the process: the room connection and the Companion Link share its single sound. */
    @Provides
    @Singleton
    fun callRinger(@ApplicationContext context: Context): CallRinger = CallRinger(context)

    private const val MAILBOX_SEND_FILE = "mailbox-send.key"
    private const val MAILBOX_SEND_ALIAS = "mailbox.send"
    private const val MAILBOX_RECEIVE_FILE = "mailbox-receive.key"
    private const val MAILBOX_RECEIVE_ALIAS = "mailbox.receive"
    private val TAG = LogTag.of("RoomConnection")
    private val FAULT = LogEvent.of("room.fault")
}
