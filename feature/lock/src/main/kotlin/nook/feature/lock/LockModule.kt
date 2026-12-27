package nook.feature.lock

import android.content.Context
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import nook.core.common.log.NookLogger
import nook.core.common.platform.DeliveryHold
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.PickerTrips
import nook.core.storage.StorageSession
import javax.inject.Provider
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object LockModule {
    @Provides
    @Singleton
    fun appLockController(
        session: StorageSession,
        @ApplicationContext context: Context,
        clock: NookClock,
        dispatchers: DispatcherProvider,
        delivery: DeliveryHold,
        beforeClose: Provider<Set<@JvmSuppressWildcards BeforeStorageCloses>>,
    ): AppLockController = AppLockController(
        StorageSessionLockable(session),
        AndroidDeviceSecurity(context),
        clock,
        dispatchers,
        delivery,
        { beforeClose.get() },
    )

    /** Features announce picker trips; the app lock is the only one that acts on them (ADR-077). */
    @Provides
    fun pickerTrips(controller: AppLockController): PickerTrips = controller

    /**
     * Panic lock (ADR-098). Participants come from the app module, which joins the features; they are built only when
     * a panic finds content that may be on screen, never just because the tile was shown.
     */
    @Provides
    @Singleton
    fun panicLock(
        controller: AppLockController,
        participants: Provider<Set<@JvmSuppressWildcards PanicParticipant>>,
        dispatchers: DispatcherProvider,
        logger: NookLogger,
    ): PanicLock = PanicLock(
        controller,
        { participants.get() },
        CoroutineScope(SupervisorJob() + dispatchers.default),
        logger,
    )

    /** One per process: the panic's secure flag below Android 13 outlives a recreated activity (ADR-098 item 2f). */
    @Provides
    @Singleton
    fun panicRecentsGuard(): PanicRecentsGuard = PanicRecentsGuard.forThisPhone()
}

/** An empty set is valid: with no participant a panic still hides, locks and leaves. */
@Module
@InstallIn(SingletonComponent::class)
interface PanicParticipantsModule {
    @Multibinds
    fun participants(): Set<PanicParticipant>

    /** An empty set is valid too: a lock then closes storage right after hiding content, as before. */
    @Multibinds
    fun beforeStorageCloses(): Set<BeforeStorageCloses>
}

/** The plain launcher icon's Android parts (ADR-112). */
@Module
@InstallIn(SingletonComponent::class)
interface LauncherIconModule {
    @Binds
    fun components(components: AndroidLauncherComponents): LauncherComponents

    @Binds
    fun intent(intent: PreferencesLauncherIntent): LauncherIntent
}
