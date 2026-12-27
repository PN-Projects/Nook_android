package nook.feature.sealed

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
import nook.core.designsystem.secure.NoticeOpen
import nook.core.designsystem.secure.NoticeText
import nook.core.storage.notice.NoticeMirror

/**
 * "Something for you" (COUPLE_FEATURES.md C1): the same words for every letter, never its text, the sender's name or
 * a count; private on a secure lock screen; none while Nook is on screen or a Private call runs (ADR-096); none when
 * the person chose to hide Nook's notifications (the choice mirrored outside the database, ADR-083), or before that
 * choice was ever read (fail closed). One notification, replaced, never stacked; withdrawn on the next pass once
 * notifications are hidden. The channel has a neutral name, since system settings show it.
 */
class AndroidRevealNotifier(context: Context) : RevealNotifier {
    private val context = context.applicationContext

    override fun announce() {
        val choice = NoticeMirror(context)
        // Nothing during a Private call (ADR-096): the letter waits in Nook, which shows it on the next open.
        val wanted = choice.known() && !choice.hidden() && !NotificationQuiet.quiet.value
        if (!wanted || inForeground() || !allowed()) return
        ensureChannel()
        val launch = NoticeOpen.intent(context) ?: return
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
                // Discreet mode (ADR-098): "New activity", hidden on the lock screen.
                val ordinary = context.getString(R.string.sealed_notification)
                val text = NoticeText(ordinary, null, NotificationCompat.VISIBILITY_PRIVATE)
                DiscreetNotice.apply(builder, context, text)
            }
            .build()
        // The permission was checked just above; a revocation racing that check throws here and posts nothing.
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Nothing was posted, which is all a revoked permission asks for.
        }
    }

    override fun clear() {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
    }

    /** One preference read (cached by the platform) and, when hidden or never read, one cancel. O(1). */
    override fun clearIfHidden() {
        val choice = NoticeMirror(context)
        if (!choice.known() || choice.hidden()) clear()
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
            context.getString(R.string.sealed_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private companion object {
        const val CHANNEL_ID = "nook.sealed"
        const val NOTIFICATION_ID = 4_401
        const val REQUEST_OPEN = 4_403
    }
}
