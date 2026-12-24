package nook.feature.lock

import android.content.Context
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.PickerTrips
import nook.core.storage.StorageSession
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
    ): AppLockController = AppLockController(
        StorageSessionLockable(session),
        AndroidDeviceSecurity(context),
        clock,
        dispatchers
    )

    /** Features announce picker trips; the app lock is the only one that acts on them (ADR-077). */
    @Provides
    fun pickerTrips(controller: AppLockController): PickerTrips = controller
}

/** Connects the controller to the process lifecycle. Call once from Application.onCreate (main thread). */
object AppLockLifecycle {
    fun install(controller: AppLockController) {
        ProcessLifecycleOwner.get().lifecycle.addObserver(
            object : DefaultLifecycleObserver {
                override fun onStart(owner: LifecycleOwner) = controller.processStarted()

                override fun onStop(owner: LifecycleOwner) = controller.processStopped()
            },
        )
    }
}
