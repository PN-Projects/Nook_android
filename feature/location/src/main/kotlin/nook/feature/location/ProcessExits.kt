package nook.feature.location

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi

/**
 * Why Nook's previous process ended, as far as location needs it (ADR-106 amendment, security re-review M-B): a share
 * whose process the person stopped (force stop in Settings, or the Task Manager stop) ends for good, and its Stop is
 * owed. Faked in tests.
 */
fun interface ProcessExits {
    /** Whether the previous process was stopped by the person at or after [wallMillis] (wall clock). */
    fun stoppedByUserSince(wallMillis: Long): Boolean
}

/**
 * [ProcessExits] from Android's record of past exits (Android 11 and later; earlier versions do not keep one, so the
 * answer there is false and the interrupted share waits for the person's choice, which is safe either way).
 */
internal class PlatformProcessExits(context: Context) : ProcessExits {
    private val context = context.applicationContext

    override fun stoppedByUserSince(wallMillis: Long): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        val manager = context.getSystemService(ActivityManager::class.java) ?: return false
        return lastExitByUser(manager, wallMillis)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun lastExitByUser(manager: ActivityManager, wallMillis: Long): Boolean {
        val last = runCatching { manager.getHistoricalProcessExitReasons(context.packageName, 0, 1).firstOrNull() }
            .getOrNull() ?: return false
        // Force stop from Settings, and the stop in the system's Task Manager.
        val byUser = last.reason == ApplicationExitInfo.REASON_USER_REQUESTED ||
            last.reason == ApplicationExitInfo.REASON_USER_STOPPED
        return byUser && last.timestamp >= wallMillis
    }
}
