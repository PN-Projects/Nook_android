package nook.app.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import nook.core.common.log.NoOpLogger
import nook.core.common.log.NookLogger
import javax.inject.Singleton

/** Release builds log nothing (SECURITY_AND_THREAT_MODEL.md section 5). */
@Module
@InstallIn(SingletonComponent::class)
abstract class LoggingModule {
    @Binds
    @Singleton
    abstract fun logger(impl: NoOpLogger): NookLogger
}
