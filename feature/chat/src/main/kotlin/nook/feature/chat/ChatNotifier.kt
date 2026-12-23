package nook.feature.chat

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import nook.core.common.result.Outcome
import nook.core.storage.db.ChatSettingKeys

/**
 * The chat notification (FR-CHAT-9): always the same words, "New message", never a name, never content, never a
 * count; hidden on a secure lock screen; none while the chat is on screen; none at all when the person turned them
 * off. One notification is replaced, never stacked.
 */
class ChatNotifier(private val context: Context, private val store: ChatStore) {
    private val hiddenState = MutableStateFlow(false)

    /** The chat screen is showing (then nothing is posted, and opening it clears the notification). */
    @Volatile var chatVisible: Boolean = false

    /** The person's choice to hide message notifications entirely. */
    val hidden: StateFlow<Boolean> = hiddenState.asStateFlow()

    /** Reads the stored choice (after unlock). */
    suspend fun load() {
        (store.transaction { it.setting(HIDDEN) } as? Outcome.Success)?.value?.let { hiddenState.value = it == ON }
    }

    suspend fun setHidden(hidden: Boolean) {
        hiddenState.value = hidden
        store.transaction { it.putSetting(HIDDEN, if (hidden) ON else OFF) }
        if (hidden) clear()
    }

    fun onIncoming(count: Int) {
        val wanted = count > 0 && !chatVisible && !hiddenState.value
        if (!wanted || !allowed()) return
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
            .setContentTitle(context.getString(R.string.chat_notification))
            // Private: a secure lock screen shows only that Nook has a notification.
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        // The permission was checked just above; a revocation racing that check throws here and posts nothing.
        try {
            NotificationManagerCompat.from(context).notify(NOTIFICATION_ID, notification)
        } catch (_: SecurityException) {
            // Nothing was posted, which is all a revoked permission asks for.
        }
    }

    fun clear() {
        NotificationManagerCompat.from(context).cancel(NOTIFICATION_ID)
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
            context.getString(R.string.chat_channel_name),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            lockscreenVisibility = NotificationCompat.VISIBILITY_PRIVATE
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
    }

    private companion object {
        const val CHANNEL_ID = "nook.chat"
        const val NOTIFICATION_ID = 2
        const val REQUEST_OPEN = 20
        const val HIDDEN = ChatSettingKeys.NOTIFICATIONS_HIDDEN
        const val ON = "1"
        const val OFF = "0"
    }
}
