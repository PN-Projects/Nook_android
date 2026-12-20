package nook.app.di

import android.util.Log
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import nook.core.common.log.LogEvent
import nook.core.common.log.LogField
import nook.core.common.log.LogLevel
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.formatLogLine
import javax.inject.Inject
import javax.inject.Singleton

/** Debug-only logcat sink. Lines are built from typed safe fields, so no content or address can reach it. */
class LogcatLogger @Inject constructor() : NookLogger {
    override fun isEnabled(level: LogLevel): Boolean = true

    override fun log(level: LogLevel, tag: LogTag, event: LogEvent, fields: List<LogField>) {
        val line = formatLogLine(event, fields)
        val name = "Nook/" + tag.name
        when (level) {
            LogLevel.Debug -> Log.d(name, line)
            LogLevel.Info -> Log.i(name, line)
            LogLevel.Warn -> Log.w(name, line)
            LogLevel.Error -> Log.e(name, line)
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class LoggingModule {
    @Binds
    @Singleton
    abstract fun logger(impl: LogcatLogger): NookLogger
}
