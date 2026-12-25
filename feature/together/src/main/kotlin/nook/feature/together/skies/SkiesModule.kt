package nook.feature.together.skies

import android.content.Context
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.DispatcherProvider
import nook.core.shared.SharedEngine
import nook.core.shared.SharedType
import nook.core.storage.StorageSession
import nook.core.storage.sharing.SharingSettings
import javax.inject.Singleton

/**
 * Two Skies bindings (ADR-092). The skies collection type joins the shared engine's registry through the app's
 * `Set<SharedType>` multibinding (ADR-088), so the app never lists it; the publisher is created at launch by the
 * application (one injected field) and keeps this phone's share equal to the person's choices while Nook runs.
 */
@Module
@InstallIn(SingletonComponent::class)
object SkiesModule {
    @Provides
    @IntoSet
    fun skyType(): SharedType = SkyCollections.type

    @Provides
    @Singleton
    fun skyBoard(engine: SharedEngine): SkyBoard = SharedSkyBoard(engine)

    @Provides
    @Singleton
    fun zoneSource(@ApplicationContext context: Context): ZoneSource = SystemZoneSource(context)

    @Provides
    @Singleton
    fun sleepHours(session: StorageSession, dispatchers: DispatcherProvider, logger: NookLogger): SleepHours =
        SleepHours(DatabaseSleepRow(session, dispatchers), session.isUnlocked, scope(dispatchers, logger))

    @Provides
    @Singleton
    // Every argument is a distinct collaborator of the publisher.
    @Suppress("LongParameterList")
    fun skyPublisher(
        board: SkyBoard,
        sharing: SharingSettings,
        hours: SleepHours,
        zones: ZoneSource,
        session: StorageSession,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
    ): SkyPublisher = SkyPublisher(
        board = board,
        sharing = sharing,
        sleep = hours.state,
        // The shared collection reads as empty behind the lock screen; deciding then would add a second item.
        visible = session.contentShown,
        zoneNow = zones::now,
        zoneChanges = zones.changes,
        scope = scope(dispatchers, logger),
        logger = logger,
    ).also { it.start() }

    private fun scope(dispatchers: DispatcherProvider, logger: NookLogger) = CoroutineScope(
        SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ -> logger.debug(TAG, FAULT) },
    )

    private val TAG = LogTag.of("Skies")
    private val FAULT = LogEvent.of("skies.fault")
}
