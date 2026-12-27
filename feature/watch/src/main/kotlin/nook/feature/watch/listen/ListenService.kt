package nook.feature.watch.listen

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.annotation.OptIn
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaStyleNotificationHelper
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import nook.core.designsystem.secure.DiscreetMode
import nook.core.designsystem.secure.DiscreetNotice
import nook.core.designsystem.secure.NoticeText
import nook.core.designsystem.secure.OwnedNotice
import nook.feature.watch.R
import nook.feature.watch.WatchCoordinator
import javax.inject.Inject

/**
 * Listen together in the background (ADR-118): a foreground service of type mediaPlayback whose notification says only
 * "Listening together" (never a file name, a track number or the partner's name), with a Media3 [MediaSession] so a
 * headset, the lock screen or a watch can play, pause and skip. The session's player is [ListenSessionPlayer], which
 * reflects the coordinator's state and routes every control through the shared timeline.
 *
 * - Started only by [ListenPresence.show] while Nook is in front; never restarted by the system (START_NOT_STICKY).
 * - Music plays out of sight only while this service is promoted ([ListenPresence.shown]); it stops itself when the
 *   playlist ends, and "Leave" in the notification ends it for both phones.
 * - Music plays out of sight only while [ListenPresence] verified this notification on screen (security review M):
 *   [ListenPresence.started] checks it after startForeground and every second after, and a blocked channel or
 *   notifications turned off end out-of-sight playback for both.
 * - Discreet mode (ADR-098 item 7): the notification says only the neutral discreet title, with no body, is secret on
 *   the lock screen and carries no media style, so the system draws no media player for it; the session's published
 *   title becomes the neutral title too. Posted again in place, never withdrawn (OwnedNotice, ADR-102).
 *
 * Security: not exported (manifest); every pending intent is explicit and immutable. No MediaSessionService is
 * declared, so no app can bind to Nook to find the session. A controller that obtains the session's token (the
 * system UI, a Bluetooth or car display, a notification-listener app) can connect with Media3's default rules and read
 * only what [ListenPublication] publishes: a neutral title, a coarse duration, the position and play state.
 */
@OptIn(UnstableApi::class)
@AndroidEntryPoint
class ListenService : Service() {
    @Inject
    lateinit var coordinator: WatchCoordinator

    @Inject
    lateinit var presence: ListenPresence

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val notice = OwnedNotice(ListenPresence.NOTIFICATION_ID)
    private var session: MediaSession? = null
    private var player: ListenSessionPlayer? = null
    private var watching: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_LEAVE -> {
                coordinator.leaveListening()
                if (!notice.isShowing) stopSelfResult(startId)
                return START_NOT_STICKY
            }
            ACTION_DISMISSED -> {
                if (notice.isShowing) post() else stopSelfResult(startId)
                return START_NOT_STICKY
            }
        }
        if (session == null) {
            val shared = ListenSessionPlayer(
                coordinator.listenControls,
                getString(R.string.listen_notice_title),
                getString(nook.core.designsystem.R.string.discreet_notification_title),
                DiscreetMode.on.value,
            )
            player = shared
            session = runCatching {
                // No artwork is ever loaded: Media3's own loader could fetch a URL (ADR-118).
                val builder = MediaSession.Builder(this, shared).setId(SESSION_ID).setBitmapLoader(NoArtwork)
                openApp()?.let { builder.setSessionActivity(it) }
                builder.build()
            }.getOrNull()
        }
        if (!promote()) {
            stop()
            return START_NOT_STICKY
        }
        presence.started(::post)
        if (watching?.isActive != true) {
            watching = scope.launch {
                launch {
                    DiscreetMode.on.collect { discreet ->
                        // What Bluetooth, car and lock-screen displays read follows the mode at once (ADR-098 item 7).
                        player?.discreet(discreet)
                        if (notice.needsRepost(discreet)) post()
                    }
                }
                coordinator.listenSnapshot.collect { snapshot ->
                    if (snapshot == null) stop() else player?.update(snapshot)
                }
            }
        }
        return START_NOT_STICKY
    }

    /** False when Android refuses the service (started too late after leaving the screen). */
    private fun promote(): Boolean = try {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        } else {
            0
        }
        val discreet = DiscreetMode.on.value
        notice.claim()
        ServiceCompat.startForeground(this, ListenPresence.NOTIFICATION_ID, notification(discreet), type)
        notice.posted(discreet)
        true
    } catch (_: IllegalStateException) {
        notice.ended()
        false
    } catch (_: SecurityException) {
        notice.ended()
        false
    }

    /** Main thread: the notification again, in place, while the service shows it. */
    private fun post() {
        if (!notice.isShowing) return
        val discreet = DiscreetMode.on.value
        val posted = runCatching {
            getSystemService(NotificationManager::class.java)
                ?.notify(ListenPresence.NOTIFICATION_ID, notification(discreet))
        }.isSuccess
        if (posted) notice.posted(discreet)
    }

    private fun stop() {
        // Out-of-sight playback stops before the indicator goes.
        presence.stopped()
        notice.ended()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        presence.stopped()
        notice.ended()
        scope.cancel()
        session?.release()
        session = null
        player?.release()
        player = null
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(ListenPresence.NOTIFICATION_ID) }
        super.onDestroy()
    }

    /** Android 15 may end a media service after its allowance out of sight: the music pauses for both, cleanly. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        coordinator.pause()
        stop()
    }

    private fun notification(discreet: Boolean): Notification {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(
                ListenPresence.CHANNEL_ID,
                getString(R.string.listen_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
                setSound(null, null)
            },
        )
        val builder = NotificationCompat.Builder(this, ListenPresence.CHANNEL_ID)
            .setSmallIcon(nook.core.assets.R.drawable.ic_launcher_monochrome)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setContentIntent(openApp())
            .addAction(0, getString(R.string.listen_leave), leaveIntent())
            .setDeleteIntent(dismissedIntent())
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        // The single place for the words (ADR-098 item 5): private on the lock screen, or under discreet mode only the
        // neutral title, no body, secret on the lock screen. Marked owner-reposted (ADR-102).
        val ordinary = ListenNotice.ordinary(getString(R.string.listen_notice_title))
        DiscreetNotice.applyOwned(builder, this, ordinary, discreet)
        // Under discreet mode no media style: no lock-screen or Quick Settings media player is drawn from it, so the
        // locked phone shows neither the kind of event nor controls that pause or skip for both phones.
        val media = session?.takeIf { ListenNotice.mediaStyle(discreet) }
        media?.let { builder.setStyle(MediaStyleNotificationHelper.MediaStyle(it)) }
        return builder.build()
    }

    private fun leaveIntent(): PendingIntent = PendingIntent.getService(
        this,
        REQUEST_LEAVE,
        Intent(this, ListenService::class.java).setAction(ACTION_LEAVE),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun dismissedIntent(): PendingIntent = PendingIntent.getService(
        this,
        REQUEST_DISMISSED,
        Intent(this, ListenService::class.java).setAction(ACTION_DISMISSED),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun openApp(): PendingIntent? = packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
        PendingIntent.getActivity(this, REQUEST_OPEN, launch, PendingIntent.FLAG_IMMUTABLE)
    }

    private companion object {
        const val SESSION_ID = "nook.listen"
        const val ACTION_LEAVE = "nook.feature.watch.listen.LEAVE"
        const val ACTION_DISMISSED = "nook.feature.watch.listen.DISMISSED"
        const val REQUEST_LEAVE = 1
        const val REQUEST_OPEN = 2
        const val REQUEST_DISMISSED = 3
    }
}

/**
 * The words and style of Listen together's notification (ADR-118, ADR-098 item 7). Pure, O(1): the ordinary form is a
 * fixed string resource, private on the lock screen; [DiscreetNotice.content] turns it into the neutral title, no body
 * and secret visibility under discreet mode, and then no media style is attached ([mediaStyle]).
 */
object ListenNotice {
    fun ordinary(title: String): NoticeText = NoticeText(title, null, NotificationCompat.VISIBILITY_PRIVATE)

    /** The notification carries the media session's style (lock-screen and Quick Settings player) only outside it. */
    fun mediaStyle(discreet: Boolean): Boolean = !discreet
}
