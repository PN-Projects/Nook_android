package nook.feature.call

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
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
import nook.core.common.egress.EgressPolicy
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.rtc.ChatTransport
import nook.core.rtc.quality.QualityControls
import nook.core.rtc.webrtc.CallVideo
import nook.core.rtc.webrtc.WebRtcEngine
import nook.core.signaling.BrokerFanout
import nook.core.storage.StorageSession
import nook.core.storage.partner.IdentityStore
import nook.core.storage.partner.PartnerRecords
import nook.core.storage.partner.PartnerTrust
import nook.core.storage.sharing.SharedItem
import nook.core.storage.sharing.SharingSettings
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

    @Provides
    @Singleton
    fun connectionSettings(session: StorageSession, egress: EgressPolicy): ConnectionSettingsStore =
        ConnectionSettingsStore(session, egress)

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
    ): CallCoordinator {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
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
            // ENGINEERING_STANDARDS 2.10: a fault in one job of the room connection is logged (no details) and
            // never takes the app down; the session manager supervises its own loops (review L-10).
            scope = CoroutineScope(
                SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ -> logger.debug(TAG, FAULT) },
            ),
            appVersionCode = PackageInfoCompat.getLongVersionCode(info),
            logger = logger,
            presenceShared = sharing.shared(SharedItem.Presence),
        ).also { it.start() }
    }

    private val TAG = LogTag.of("RoomConnection")
    private val FAULT = LogEvent.of("room.fault")
}
