package nook.feature.planner.dates

import android.Manifest
import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import nook.core.common.platform.NotificationQuiet
import nook.core.designsystem.secure.DiscreetNotice
import nook.core.designsystem.secure.NoticeText
import nook.core.storage.notice.NoticeMirror
import nook.feature.planner.R

/**
 * "A date is coming up" (ADR-110 item 3): the same words for every date, never its title, kind, time or a name; private
 * on a secure lock screen; none while Nook is on screen or a Private call runs (ADR-096); none when the person hid
 * Nook's notifications, or before that choice was ever read (fail closed, ADR-083). Discreet mode (ADR-098) turns it
 * into "New activity". One notification, replaced, never stacked. The channel has a neutral name.
 */
class AndroidPlanNotifier(context: Context) {
    private val context = context.applicationContext

    fun announce() {
        val choice = NoticeMirror(context)
        val wanted = choice.known() && !choice.hidden() && !NotificationQuiet.quiet.value
        if (!wanted || inForeground() || !allowed()) return
        ensureChannel()
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
        val open = PendingIntent.getActivity(
            context,
            REQUEST_OPEN,
            launch,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(nook.core.assets.R.drawable.ic_launcher_monochrome)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .let { builder ->
                val text = NoticeText(
                    context.getString(R.string.dates_notification),
                    null,
                    NotificationCompat.VISIBILITY_PRIVATE,
                )
                DiscreetNotice.apply(builder, context, text)
            }
            .build()
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // A revocation raced the check above: nothing was posted, which is all it asks for.
        }
    }

    private fun inForeground(): Boolean {
        val state = ActivityManager.RunningAppProcessInfo()
        ActivityManager.getMyMemoryState(state)
        return state.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
    }

    private fun allowed(): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun ensureChannel() {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.dates_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private companion object {
        const val CHANNEL_ID = "nook.plans"
        const val NOTIFICATION_ID = 4_601
        const val REQUEST_OPEN = 4_603
    }
}
