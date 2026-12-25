package nook.feature.sealed

import android.content.Context
import android.provider.Settings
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
import nook.core.common.platform.NookClock
import nook.core.shared.SharedEngine
import nook.core.shared.SharedType
import nook.core.storage.StorageSession
import java.time.ZoneId
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object SealedModule {
    /** The sealed collection joins the shared engine's registry through the app's multibinding (ADR-088, ADR-089). */
    @Provides
    @IntoSet
    fun sealedType(): SharedType = SealedCollection.TYPE

    /**
     * Sealed letters (ADR-089), over the one shared collections engine. Started here, so it runs from the first
     * injection (the application) for the life of the process; it works only while content may be shown.
     */
    @Provides
    @Singleton
    fun sealedReveals(
        @ApplicationContext context: Context,
        engine: SharedEngine,
        session: StorageSession,
        clock: NookClock,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
    ): SealedReveals {
        // ENGINEERING_STANDARDS 2.10: a fault is logged by code only and never takes the app down.
        val scope = CoroutineScope(
            SupervisorJob() + dispatchers.default + CoroutineExceptionHandler { _, _ -> logger.debug(TAG, FAULT) },
        )
        val resolver = context.applicationContext.contentResolver
        return SealedReveals(
            box = SharedLetterBox(engine),
            store = RoomSealedLocalStore(session),
            contentShown = session.contentShown,
            time = PhoneTime(
                clock,
                bootCount = { Settings.Global.getInt(resolver, Settings.Global.BOOT_COUNT, -1).takeIf { it >= 0 } },
                currentZone = { ZoneId.systemDefault() },
            ),
            scheduler = AlarmRevealScheduler(context),
            notifier = AndroidRevealNotifier(context),
            scope = scope,
            logger = logger,
        ).also { it.start() }
    }

    private val TAG = LogTag.of("Sealed")
    private val FAULT = LogEvent.of("sealed.scopeFault")
}
