package nook.app.di

import android.content.Context
import android.os.SystemClock
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import nook.app.BuildConfig
import nook.app.network.AndroidNetworkMonitor
import nook.core.common.egress.EgressPolicy
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.DefaultDispatcherProvider
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.JvmSecureRandomSource
import nook.core.common.platform.NetworkStatus
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.platform.SystemNookClock
import nook.core.common.result.Outcome
import nook.core.common.result.getOrElse
import nook.core.crypto.identity.IdentityKeyManager
import nook.core.history.HistoryEngine
import nook.core.history.HistorySyncPort
import nook.core.history.RestoreEngine
import nook.core.history.RestoreMediaGrant
import nook.core.history.RestoreSyncPort
import nook.core.history.RoomHistoryStore
import nook.core.history.RoomRestoreStore
import nook.core.history.archive.ArchiveExporter
import nook.core.history.archive.ArchiveImporter
import nook.core.history.archive.ArchiveStaging
import nook.core.history.archive.ArchiveStore
import nook.core.history.archive.FileArchiveStaging
import nook.core.history.archive.EarlierHistory
import nook.core.history.archive.RoomArchiveStore
import nook.core.rtc.IceDefaults
import nook.core.shared.RoomSharedStore
import nook.core.shared.SharedEngine
import nook.core.shared.SharedSyncPort
import nook.core.shared.SharedTypes
import nook.core.signaling.BrokerFanout
import nook.core.signaling.Brokers
import nook.core.storage.StorageSession
import nook.core.storage.db.VerificationState
import nook.core.storage.partner.IdentityStore
import nook.core.storage.partner.PartnerRecords
import nook.core.storage.partner.PartnerTrust
import nook.core.storage.partner.RoomPartnerRecords
import nook.core.storage.sharing.SharingSettings
import nook.core.update.AppUpdates
import nook.core.update.AppUpdatesFactory
import nook.core.update.ReleaseHosts
import nook.core.update.UpdateConfig
import javax.inject.Inject
import javax.inject.Singleton

/** Android clock: boot-elapsed time keeps counting through deep sleep, which sealed-item tamper checks rely on. */
class AndroidNookClock @Inject constructor() : SystemNookClock() {
    override fun bootElapsedMillis(): Long = SystemClock.elapsedRealtime()
}

@Module
@InstallIn(SingletonComponent::class)
abstract class CoreBindings {
    @Binds
    @Singleton
    abstract fun dispatchers(impl: DefaultDispatcherProvider): DispatcherProvider

    @Binds
    @Singleton
    abstract fun clock(impl: AndroidNookClock): NookClock

    @Binds
    @Singleton
    abstract fun random(impl: JvmSecureRandomSource): SecureRandomSource

    /** Coarse online flag for the UI (ADR-051); the same monitor triggers signaling reconnects. */
    @Binds
    abstract fun networkStatus(impl: AndroidNetworkMonitor): NetworkStatus
}

@Module
@InstallIn(SingletonComponent::class)
object CoreProviders {
    /**
     * The runtime egress gate (FR-SEC-8): exactly the configured rendezvous brokers, the public STUN servers (M4,
     * ADR-061; they learn only this phone's public address) and, in official builds, the GitHub release hosts
     * (ADR-057). A TURN server joins only when the person saves one (ConnectionSettingsStore), which keeps every
     * other endpoint: EgressPolicy.update replaces the whole set.
     */
    @Provides
    @Singleton
    fun egressPolicy(): EgressPolicy = EgressPolicy(
        Brokers.defaults.toSet() + IceDefaults.stun +
            // GitHub release hosts only in official builds, where the updater is on (ADR-057).
            if (BuildConfig.UPDATES_ENABLED) ReleaseHosts.egressEndpoints else emptySet(),
    )

    /**
     * Multi-broker signaling (ADR-041). Built here, started by the peer session (M4) only while signaling is needed.
     * Hostname verification is HiveMQ's own on every API level (see HiveMqTransport).
     */
    @Provides
    @Singleton
    fun brokerFanout(policy: EgressPolicy, clock: NookClock, random: SecureRandomSource): BrokerFanout {
        val brokers = Brokers.mqttBrokers(Brokers.defaults, policy, random)
        val allowed = brokers.getOrElse { error("Invariant: default brokers are allowed by the default policy") }
        return BrokerFanout(allowed, clock, random)
    }

    /**
     * In-app updates (ADR-057): on only in official CI release builds (BuildConfig.UPDATES_ENABLED); every other
     * build gets the disabled updater, which makes no request at all.
     */
    @Provides
    @Singleton
    fun updateConfig(): UpdateConfig = UpdateConfig(
        enabled = BuildConfig.UPDATES_ENABLED,
        versionName = BuildConfig.VERSION_NAME,
        versionCode = BuildConfig.VERSION_CODE,
        applicationId = BuildConfig.APPLICATION_ID,
        releasesRepo = BuildConfig.RELEASES_REPO,
        artifactName = BuildConfig.RELEASE_ARTIFACT,
    )

    @Provides
    @Singleton
    fun appUpdates(
        @ApplicationContext context: Context,
        config: UpdateConfig,
        egress: EgressPolicy,
        dispatchers: DispatcherProvider,
        clock: NookClock,
    ): AppUpdates = AppUpdatesFactory.create(context, config, egress, dispatchers, clock)

    /** The one storage session: database and vault keys live here between unlock and lock (ADR-036). */
    @Provides
    @Singleton
    fun storageSession(
        @ApplicationContext context: Context,
        random: SecureRandomSource,
        dispatchers: DispatcherProvider,
    ): StorageSession = StorageSession(context, random, dispatchers)

    /** Partner, identity and pairing rows in the encrypted database (ADR-045). */
    @Provides
    @Singleton
    fun partnerRecords(session: StorageSession): PartnerRecords = RoomPartnerRecords(session)

    /** What this person shares with the partner (COUPLE_FEATURES.md section 4); read by chat and calls alike. */
    @Provides
    @Singleton
    fun sharingSettings(session: StorageSession, dispatchers: DispatcherProvider): SharingSettings =
        // Follows lock and unlock for the life of the process; a fault there leaves every item off (fail private).
        SharingSettings(session, dispatchers, CoroutineScope(SupervisorJob() + dispatchers.default))

    /** The one trust policy every feature checks (ADR-045 item 2). */
    @Provides
    @Singleton
    fun partnerTrust(records: PartnerRecords): PartnerTrust = PartnerTrust(records)

    /** The long-term identity, wrapped by the Keystore "identity" key (ADR-045 item 5). */
    @Provides
    @Singleton
    fun identityStore(
        records: PartnerRecords,
        session: StorageSession,
        random: SecureRandomSource,
        clock: NookClock,
    ): IdentityStore = IdentityStore(records, IdentityKeyManager(session.identityWrapper, random, clock))

    /**
     * The one shared collections engine (M5A, ADR-066), carried by chat's ratchet. Features register their collection
     * types here as they arrive (COUPLE_FEATURES.md section 2); none is registered yet, so the engine only exchanges
     * empty summaries with the partner.
     */
    @Provides
    @Singleton
    fun sharedEngine(
        session: StorageSession,
        dispatchers: DispatcherProvider,
        random: SecureRandomSource,
        clock: NookClock,
        logger: NookLogger,
    ): SharedEngine {
        // ENGINEERING_STANDARDS 2.10: a fault is logged by code only and never takes the app down.
        val scope = CoroutineScope(
            SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ -> logger.debug(SHARED, FAULT) },
        )
        return SharedEngine(
            RoomSharedStore(session, dispatchers),
            SharedTypes(emptyList()),
            random,
            clock,
            scope,
            logger,
        ).also { it.start() }
    }

    @Provides
    fun sharedSyncPort(engine: SharedEngine): SharedSyncPort = engine

    /**
     * The history mirror checks (M6B, ADR-071), carried by chat's ratchet. They cover only messages since the pairing
     * with the verified partner: nothing from before it, and nothing while the partner is unverified.
     */
    @Provides
    @Singleton
    fun historyEngine(
        session: StorageSession,
        records: PartnerRecords,
        dispatchers: DispatcherProvider,
        random: SecureRandomSource,
        clock: NookClock,
        logger: NookLogger,
    ): HistoryEngine {
        // ENGINEERING_STANDARDS 2.10: a fault is logged by code only and never takes the app down.
        val faults = CoroutineExceptionHandler { _, _ -> logger.debug(HISTORY, HISTORY_FAULT) }
        val scope = CoroutineScope(SupervisorJob() + dispatchers.default + faults)
        val since: suspend () -> Long? = {
            (records.partner() as? Outcome.Success)?.value
                ?.takeIf { it.verificationState == VerificationState.Verified }?.pairedAt
        }
        return HistoryEngine(RoomHistoryStore(session, dispatchers), since, random, clock, scope, logger)
            .also { it.start() }
    }

    @Provides
    fun historySyncPort(engine: HistoryEngine): HistorySyncPort = engine

    /**
     * Partner-assisted restore (M6B, ADR-072), carried by chat's ratchet. Who restores from whom is recorded by the
     * pairing coordinator; the engine reads it again whenever the partner changes, so the screens follow.
     */
    @Provides
    @Singleton
    fun restoreEngine(
        session: StorageSession,
        trust: PartnerTrust,
        dispatchers: DispatcherProvider,
        random: SecureRandomSource,
        clock: NookClock,
        logger: NookLogger,
    ): RestoreEngine {
        // ENGINEERING_STANDARDS 2.10: a fault is logged by code only and never takes the app down.
        val faults = CoroutineExceptionHandler { _, _ -> logger.debug(RESTORE, RESTORE_FAULT) }
        val scope = CoroutineScope(SupervisorJob() + dispatchers.default + faults)
        return RestoreEngine(RoomRestoreStore(session, dispatchers), random, clock, scope, logger).also { engine ->
            engine.start()
            scope.launch { trust.status.collect { engine.refresh() } }
        }
    }

    @Provides
    fun restoreSyncPort(engine: RestoreEngine): RestoreSyncPort = engine

    /** ADR-073: the transfer engine serves restored files only through the restore engine's grant. */
    @Provides
    fun restoreMediaGrant(engine: RestoreEngine): RestoreMediaGrant = engine

    /** Encrypted archives (ADR-082): files stream through the vault; free space is the no-backup directory's. */
    @Provides
    @Singleton
    fun archiveStore(
        @ApplicationContext context: Context,
        session: StorageSession,
        dispatchers: DispatcherProvider,
        clock: NookClock,
    ): ArchiveStore = RoomArchiveStore(session, dispatchers, clock) { context.noBackupFilesDir.usableSpace }

    @Provides
    fun archiveExporter(store: ArchiveStore, random: SecureRandomSource, clock: NookClock): ArchiveExporter =
        ArchiveExporter(store, random, clock)

    @Provides
    fun archiveImporter(store: ArchiveStore, clock: NookClock): ArchiveImporter = ArchiveImporter(store, clock)

    /**
     * Pass one's staged copy (ADR-082): still encrypted under the archive key, in the never backed up private
     * directory. A copy left behind by a process death is deleted here, before anything can use it.
     */
    @Provides
    @Singleton
    fun archiveStaging(@ApplicationContext context: Context): ArchiveStaging =
        FileArchiveStaging(java.io.File(context.noBackupFilesDir, FileArchiveStaging.NAME)).also { it.delete() }

    @Provides
    fun earlierHistory(session: StorageSession, dispatchers: DispatcherProvider): EarlierHistory =
        EarlierHistory(session, dispatchers)

    private val SHARED = LogTag.of("Shared")
    private val FAULT = LogEvent.of("shared.fault")
    private val HISTORY = LogTag.of("History")
    private val HISTORY_FAULT = LogEvent.of("history.fault")
    private val RESTORE = LogTag.of("Restore")
    private val RESTORE_FAULT = LogEvent.of("restore.fault")
}
