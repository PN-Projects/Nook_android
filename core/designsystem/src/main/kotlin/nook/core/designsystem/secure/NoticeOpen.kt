package nook.core.designsystem.secure

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build

/**
 * The intent a notification opens Nook with (ADR-112). The launcher entry is one of two activity aliases that the
 * plain-icon switch enables and disables, and a posted notification keeps its PendingIntent: one naming an alias would
 * do nothing once that alias is disabled (the long-lived Companion Link notice above all). So the alias the launcher
 * would start now is resolved to the activity it opens, which is never disabled, and the notification names that.
 *
 * Null when Nook has no launcher entry at all (then nothing is posted, as before). Two binder calls; the same thread
 * rules as the getLaunchIntentForPackage call it wraps.
 */
object NoticeOpen {
    // PackageManager may throw for its own package (binder failure); a notice without a way to open Nook is not posted.
    @Suppress("TooGenericExceptionCaught")
    fun intent(context: Context): Intent? = try {
        val pm = context.packageManager
        pm.getLaunchIntentForPackage(context.packageName)?.let { launch ->
            val entry = launch.component ?: return@let launch
            val target = activityInfo(pm, entry).targetActivity
            Intent(launch).setComponent(ComponentName(entry.packageName, targetClass(entry.className, target)))
        }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    } catch (_: RuntimeException) {
        null
    }

    @Suppress("DEPRECATION")
    private fun activityInfo(pm: PackageManager, component: ComponentName): ActivityInfo =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getActivityInfo(component, PackageManager.ComponentInfoFlags.of(0))
        } else {
            pm.getActivityInfo(component, 0)
        }

    /** An alias names the activity it opens; a plain activity names none and is used as it is. O(1). */
    fun targetClass(entryClass: String, targetActivity: String?): String =
        if (targetActivity.isNullOrBlank()) entryClass else targetActivity
}
