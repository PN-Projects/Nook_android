package nook.feature.location

import android.app.KeyguardManager
import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.map
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.location.LocationSource
import nook.core.location.PlatformBatterySource
import nook.core.location.PlatformLocationSource
import nook.core.rtc.LocationMailbox
import nook.core.rtc.LocationTransport
import nook.core.storage.StorageSession
import nook.core.storage.partner.PartnerStatus
import nook.core.storage.partner.PartnerTrust
import nook.core.storage.sharing.SharingSettings
import javax.inject.Singleton

/**
 * Wires live location (ADR-106, ADR-117): the platform location manager (never Play Services), the encrypted
 * database's rows, the session's location channel (bound by feature:call's coordinator, as [LocationTransport]), the
 * mailbox path ([LocationMailbox], also from feature:call) and the visible service. One engine for the app, so a
 * share outlives any screen.
 */
@Module
@InstallIn(SingletonComponent::class)
object LocationModule {
    @Provides
    @Singleton
    fun locationRows(session: StorageSession, dispatchers: DispatcherProvider): LocationRows =
        DatabaseLocationRows(session, dispatchers)

    @Provides
    @Singleton
    fun locationSettings(
        rows: LocationRows,
        session: StorageSession,
        sharing: SharingSettings,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
    ): LocationSettings = LocationSettings(rows, session.isUnlocked, sharing.paused, scope(dispatchers, logger))

    /** The platform location manager, shared by the engine and the Location screen's own-position reading. */
    @Provides
    @Singleton
    fun locationSource(@ApplicationContext context: Context): LocationSource = PlatformLocationSource(context)

    @Provides
    @Singleton
    // Every argument is a distinct collaborator of the engine.
    @Suppress("LongParameterList")
    fun locationEngine(
        @ApplicationContext context: Context,
        transport: LocationTransport,
        mailbox: LocationMailbox,
        source: LocationSource,
        rows: LocationRows,
        settings: LocationSettings,
        presence: LocationPresence,
        session: StorageSession,
        trust: PartnerTrust,
        clock: NookClock,
        random: SecureRandomSource,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
    ): LocationEngine = LocationEngine(
        transport = transport,
        source = source,
        battery = PlatformBatterySource(context),
        rows = rows,
        // Outside the database, so a stop is final even while Nook is locked (ADR-106 amendment).
        ledger = KeystoreShareLedger(context, dispatchers),
        exits = PlatformProcessExits(context),
        lines = DatabaseLocationLines(session, dispatchers, clock, random),
        settings = settings,
        presence = presence,
        clock = clock,
        random = random,
        scope = scope(dispatchers, logger),
        logger = logger,
        unlocked = session.isUnlocked,
        // A verified partner only, like chat and calls; unknown while storage is locked (no change then).
        paired = trust.status.map { status ->
            when (status) {
                PartnerStatus.Unknown -> null
                is PartnerStatus.Paired -> status.verified
                else -> false
            }
        },
        // The mailbox path (ADR-117), carried by feature:call's Companion Link and mailbox.
        mailbox = mailbox,
        deviceLocked = deviceLock(context),
    ).also { it.start() }

    /**
     * Whether the phone is locked now: its lock screen shows (secure or not) or it needs its PIN, pattern or password.
     * Unknown (no keyguard service) reads as locked: fail closed. Read on demand, never cached, so a lock that has
     * just happened is seen by the next send (security review: Android 8 has no unlocked-device Keystore keys).
     */
    private fun deviceLock(context: Context): () -> Boolean {
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        return { keyguard == null || keyguard.isKeyguardLocked || keyguard.isDeviceLocked }
    }

    private fun scope(dispatchers: DispatcherProvider, logger: NookLogger) = CoroutineScope(
        SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ -> logger.debug(TAG, FAULT) },
    )

    private val TAG = LogTag.of("Location")
    private val FAULT = LogEvent.of("location.fault")
}
