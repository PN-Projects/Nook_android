package nook.app.di

import android.os.SystemClock
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import nook.core.common.egress.EgressPolicy
import nook.core.common.platform.DefaultDispatcherProvider
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.JvmSecureRandomSource
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.platform.SystemNookClock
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
}

@Module
@InstallIn(SingletonComponent::class)
object CoreProviders {
    /**
     * The runtime egress gate. Empty until Settings and the signaling layer (M2) populate it from the configured
     * endpoints, so until then every host-name connection attempt is denied.
     */
    @Provides
    @Singleton
    fun egressPolicy(): EgressPolicy = EgressPolicy()
}
