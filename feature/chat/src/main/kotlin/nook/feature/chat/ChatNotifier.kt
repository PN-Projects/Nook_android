package nook.feature.chat

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nook.core.common.platform.NotificationQuiet
import nook.core.common.result.Outcome
import nook.core.designsystem.secure.DiscreetNotice
import nook.core.designsystem.secure.NoticeOpen
import nook.core.designsystem.secure.NoticeText
import nook.core.storage.db.ChatSettingKeys
import nook.core.storage.notice.NoticeMirror

/**
 * The chat notification (FR-CHAT-9): always the same words, "New message", never a name, never content, never a
 * count; hidden on a secure lock screen; none while the chat is on screen; none during a Private call
 * ([NotificationQuiet], ADR-096); none at all when the person turned them off. One notification is replaced, never
 * stacked.
 */
class ChatNotifier(private val context: Context, private val store: ChatStore) {
    /**
     * The choice to hide notifications, mirrored outside the encrypted database (ADR-083): a closed, locked Nook must
     * honour it for the Companion Link's alert before anything can be decrypted. One flag with no content; the phone
     * wipe deletes every preference file. Until a first unlock has written it, the alert counts as hidden (fail closed,
     * security review H1): an install that never read its choice must not announce anything.
     */
    private val mirror = NoticeMirror(context)
    private val hiddenState = MutableStateFlow(mirror.known() && mirror.hidden())

    /** Orders [load] and [setHidden], so the stored choice and its mirror never disagree (security review L8). */
    private val choice = Mutex()

    /** Boot-elapsed time of the last Waiting notice posted (null before any). */
    @Volatile
    private var lastWaitingAt: Long? = null

    /** The chat screen is showing (then nothing is posted, and opening it clears the notification). */
    @Volatile var chatVisible: Boolean = false

    /** The person's choice to hide message notifications entirely. */
    val hidden: StateFlow<Boolean> = hiddenState.asStateFlow()

    /** Reads the stored choice (after unlock). */
    suspend fun load() = choice.withLock {
        val stored = store.transaction { it.setting(HIDDEN) } as? Outcome.Success ?: return@withLock
        remember(stored.value == ON)
    }

    /**
     * Hiding takes effect everywhere first, before the database write; showing again only after that write succeeds,
     * so a failed write never leaves the closed-app alert more permissive than the stored choice.
     */
    suspend fun setHidden(hidden: Boolean) = choice.withLock {
        if (hidden) {
            remember(true)
            clear()
        }
        val saved = store.transaction { it.putSetting(HIDDEN, if (hidden) ON else OFF) }
        if (!hidden && saved is Outcome.Success) remember(false)
    }

    /**
     * The partner's phone says something waits (ADR-083, from the Companion Link while Nook may be closed and locked):
     * the same neutral notification as a stored message, under the same rules, and only once this install has read
     * the person's choice at least once.
     */
    fun onWaiting() {
        if (!mirror.known() || mirror.hidden()) return
        // The sender spaces its alerts; this phone does too, so a modified partner build cannot make it chime again
        // after every dismissal (security review L6, round 2).
        val now = SystemClock.elapsedRealtime()
        val last = lastWaitingAt
        if (last != null && now - last < WAITING_GAP_MILLIS) return
        lastWaitingAt = now
        onIncoming(1)
    }

    fun onIncoming(count: Int) {
        val wanted = shouldPost(count, chatVisible, hiddenState.value, NotificationQuiet.quiet.value)
        if (!wanted || !allowed()) return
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
                // Private: a secure lock screen shows only that Nook has a notification. Discreet mode: "New
                // activity", hidden on the lock screen (ADR-098).
                val ordinary = context.getString(R.string.chat_notification)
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

    private fun remember(hidden: Boolean) {
        hiddenState.value = hidden
        mirror.remember(hidden)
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

    internal companion object {
        /**
         * Whether a message notice may be posted (pure, tested): something arrived, the chat is not on screen, the
         * person did not hide notices, and no Private call is running ([quiet], ADR-096). O(1).
         */
        fun shouldPost(count: Int, chatVisible: Boolean, hidden: Boolean, quiet: Boolean): Boolean =
            count > 0 && !chatVisible && !hidden && !quiet

        private const val CHANNEL_ID = "nook.chat"
        private const val NOTIFICATION_ID = 2
        private const val REQUEST_OPEN = 20
        private const val HIDDEN = ChatSettingKeys.NOTIFICATIONS_HIDDEN
        private const val ON = "1"
        private const val OFF = "0"
        private const val WAITING_GAP_MILLIS = 60_000L
    }
}
