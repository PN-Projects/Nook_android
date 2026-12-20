package nook.app

import android.os.Process
import kotlin.system.exitProcess

/**
 * Release crash policy (CLAUDE.md rule 2, INTIMATE_MEDIA_PROTECTION.md leak path 17). The platform's default handler
 * writes the exception, including its message, to logcat; release builds never delegate to it. The process ends
 * immediately instead. A redacted local CrashRecord (error family and stack signature only) is added with storage.
 */
internal object CrashPolicy {
    private const val CRASH_EXIT_STATUS = 10

    fun install() {
        Thread.setDefaultUncaughtExceptionHandler { _, _ ->
            Process.killProcess(Process.myPid())
            exitProcess(CRASH_EXIT_STATUS)
        }
    }
}
