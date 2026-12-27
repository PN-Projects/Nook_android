package nook.feature.watch.listen

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Whether Listen together's foreground service and its "Listening together" notification are on screen (ADR-118,
 * security review M, as [ListenIndicator] decides). [shown] is true only while the service holds its foreground
 * notification *and* that notification was last verified on screen: notifications on for Nook, the nook.listen channel
 * not blocked, and the notification among Nook's active ones. It is verified right after startForeground, every
 * [VERIFY_MILLIS] while the service runs, and whenever Nook leaves the front ([verify]). Music plays while Nook is out
 * of sight only while [shown] is true; otherwise the out-of-sight rule of ADR-075 holds (nothing plays unseen), so a
 * service Android refused, a blocked channel or a notification Android cannot account for fails closed. Main thread
 * except [verify], which is thread-safe. O(n) per check for the n notifications Nook shows (a handful).
 */
@Singleton
class ListenPresence @Inject constructor(@ApplicationContext private val context: Context) : ListenShowing {
    private val shownState = MutableStateFlow(false)
    override val shown: StateFlow<Boolean> = shownState.asStateFlow()
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var foreground = false

    @Volatile
    private var repost: (() -> Unit)? = null

    private val recheck = object : Runnable {
        override fun run() {
            if (!foreground) return
            verify()
            main.postDelayed(this, VERIFY_MILLIS)
        }
    }

    /** Starts the service; called while Nook is in front (the person started or joined). False when Android refused. */
    override fun show(): Boolean = try {
        ContextCompat.startForegroundService(context, Intent(context, ListenService::class.java))
        true
    } catch (_: IllegalStateException) {
        false
    } catch (_: SecurityException) {
        false
    }

    /** Ends the service and its notification; out-of-sight playback stops first. */
    override fun hide() {
        stopped()
        runCatching { context.stopService(Intent(context, ListenService::class.java)) }
    }

    /** Notifications are on for Nook and the nook.listen channel is not blocked; false when Android cannot tell. */
    fun canShow(): Boolean {
        val manager = NotificationManagerCompat.from(context)
        val enabled = runCatching { manager.areNotificationsEnabled() }.getOrDefault(false)
        val importance = runCatching { manager.getNotificationChannel(CHANNEL_ID)?.importance }
            .getOrElse { return false }
        return ListenIndicator.canShow(enabled, importance)
    }

    /** Checks the notification now and sets [shown] from that alone. One swiped away is posted again. */
    fun verify(): ListenIndicator.Check {
        val check = ListenIndicator.check(canShow(), foreground, posted())
        shownState.value = check == ListenIndicator.Check.Visible
        if (check == ListenIndicator.Check.Missing) repost?.let { post -> main.post { post() } }
        return check
    }

    /** Whether the notification is among Nook's active ones; false when Android cannot tell (fail closed). */
    private fun posted(): Boolean = runCatching {
        context.getSystemService(NotificationManager::class.java)?.activeNotifications
            ?.any { it.id == NOTIFICATION_ID } == true
    }.getOrDefault(false)

    /** Set by [ListenService] only, after a successful startForeground; [post] re-posts the notification in place. */
    internal fun started(post: () -> Unit) {
        repost = post
        foreground = true
        verify()
        main.removeCallbacks(recheck)
        main.postDelayed(recheck, VERIFY_MILLIS)
    }

    /** Set by [ListenService] only, before the notification goes: out-of-sight playback stops first. */
    internal fun stopped() {
        foreground = false
        repost = null
        main.removeCallbacks(recheck)
        shownState.value = false
    }

    companion object {
        const val NOTIFICATION_ID = 4_701
        const val CHANNEL_ID = "nook.listen"

        /** How often the notification is checked while the service runs. */
        const val VERIFY_MILLIS = 1_000L
    }
}

/** What Listen together's runner needs of its notification (ADR-118): [ListenPresence] on a phone, a fake in tests. */
interface ListenShowing {
    /** The notification was last verified on screen: music may play while Nook is out of sight. */
    val shown: StateFlow<Boolean>

    /** Starts the service from a visible screen; false when Android refused. */
    fun show(): Boolean

    /** Ends the service; out-of-sight playback stops first. */
    fun hide()
}

/**
 * Whether Listen together's notification counts as on screen (ADR-118 item 2, security review M). Pure, O(1): the only
 * inputs are what Android reports, so every unknown is passed in as "not shown" by the caller (fail closed).
 */
object ListenIndicator {
    enum class Check {
        /** On screen: music may play while Nook is out of sight. */
        Visible,

        /** Notifications are off for Nook, or the nook.listen channel is blocked. */
        Blocked,

        /** The service is not in the foreground. */
        NotRunning,

        /** In the foreground, yet the notification is not among Nook's active ones (swiped away, or not yet up). */
        Missing,
    }

    /**
     * Notifications are on ([notificationsEnabled]) and the channel is not blocked. [channelImportance] is null for a
     * channel not created yet: the service creates it at low importance when it posts, so that is not a block.
     */
    fun canShow(notificationsEnabled: Boolean, channelImportance: Int?): Boolean =
        notificationsEnabled && channelImportance != NotificationManagerCompat.IMPORTANCE_NONE

    fun check(canShow: Boolean, foreground: Boolean, posted: Boolean): Check = when {
        !canShow -> Check.Blocked
        !foreground -> Check.NotRunning
        posted -> Check.Visible
        else -> Check.Missing
    }
}
