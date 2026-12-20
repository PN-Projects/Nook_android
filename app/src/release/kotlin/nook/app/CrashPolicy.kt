package nook.app

import android.os.Process
import kotlin.system.exitProcess

/**
 * Release crash policy (CLAUDE.md rule 2, INTIMATE_MEDIA_PROTECTION.md leak path 17).
 *
 * What it does: ends the process immediately instead of delegating to the platform's default handler, which would
 * also hand the crash (stack trace and message) to ActivityManager for the crash dialog and the system DropBox.
 *
 * What it cannot do: since Android 8.0 the runtime logs "FATAL EXCEPTION" with the exception message to logcat before
 * any app handler runs, and no public API removes that logger. The residual risk and its mitigations are in ADR-034:
 * exceptions never carry content in their messages, and failures become typed NookErrors at coroutine and component
 * boundaries so they do not reach the thread at all. A redacted local CrashRecord is added with storage (M1).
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
