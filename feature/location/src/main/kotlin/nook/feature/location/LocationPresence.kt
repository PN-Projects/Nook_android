package nook.feature.location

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

/** The location notification's channel and id, shared by [LocationService] and [LocationPresence]. */
internal object LocationNotices {
    const val CHANNEL_ID = "nook_location"
    const val NOTIFICATION_ID = 4_206
}

/**
 * [SharerPresence] over [LocationService] (security review H2): [shown] is true only while the service holds its
 * foreground notification *and* that notification was last verified on screen: notifications on for Nook, the location
 * channel not blocked, and the notification among Nook's active ones. The engine verifies every second and before
 * every update, so a notification turned off, blocked or swiped away stops sampling within a second; one swiped away
 * (possible from Android 14) is posted again at once, and one that cannot be shown at all ends the share.
 */
@Singleton
class LocationPresence @Inject constructor(
    @ApplicationContext private val context: Context,
) : SharerPresence {
    private val shownState = MutableStateFlow(false)
    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var foreground = false

    @Volatile
    private var repost: (() -> Unit)? = null

    override val shown: StateFlow<Boolean> = shownState.asStateFlow()

    /**
     * Asks Android to start the service. Only called while a Nook screen is visible (the platform's rule for a
     * location service); refused (too late, or the permission was revoked) means false, and nothing samples.
     */
    override fun show(): Boolean = try {
        ContextCompat.startForegroundService(context, Intent(context, LocationService::class.java))
        true
    } catch (_: IllegalStateException) {
        false // ForegroundServiceStartNotAllowedException.
    } catch (_: SecurityException) {
        false
    }

    override fun canShow(): Boolean {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return false
        // A channel that does not exist yet is created at the default (low) importance when the service posts.
        val channel = manager.getNotificationChannel(LocationNotices.CHANNEL_ID) ?: return true
        return channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    override fun verify(): IndicatorCheck {
        val check = when {
            !canShow() -> IndicatorCheck.Blocked
            !foreground -> IndicatorCheck.NotRunning
            posted() -> IndicatorCheck.Visible
            else -> IndicatorCheck.Missing
        }
        shownState.value = check == IndicatorCheck.Visible
        if (check == IndicatorCheck.Missing) repost?.let { post -> main.post { post() } }
        return check
    }

    /** Whether the notification is among Nook's active ones; false when Android cannot tell (fail closed). */
    private fun posted(): Boolean = runCatching {
        context.getSystemService(NotificationManager::class.java)?.activeNotifications
            ?.any { it.id == LocationNotices.NOTIFICATION_ID } == true
    }.getOrDefault(false)

    /** Set by [LocationService] only, after a successful startForeground; [post] re-posts the notification. */
    internal fun started(post: () -> Unit) {
        repost = post
        foreground = true
        verify()
    }

    /** Set by [LocationService] only, before the notification goes: sampling stops first. */
    internal fun stopped() {
        foreground = false
        repost = null
        shownState.value = false
    }
}
