package nook.feature.call

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import nook.core.designsystem.secure.DiscreetMode
import nook.core.designsystem.secure.DiscreetNotice
import nook.core.designsystem.secure.NoticeOpen
import nook.core.designsystem.secure.NoticeText
import nook.core.designsystem.secure.OwnedNotice
import nook.feature.call.mode.CallModes
import nook.feature.call.mode.CallNotification
import javax.inject.Inject

/**
 * Keeps an active call alive while Nook is in the background (ADR-061). It holds no keys and no call state: the room
 * connection owns both. Its notification is neutral and low importance: no partner name and no content, and it is
 * hidden on the lock screen (VISIBILITY_SECRET). The only action ends the call. Not exported: only Nook's own
 * intents and its notification's immutable pending intents reach it.
 *
 * Discreet mode (ADR-102): this service alone posts its notification again in the neutral form when the mode turns on,
 * and only while it is in the foreground. Its post, re-post and stop all run on the main thread, so a re-post can never
 * follow its stopForeground and leave a notification nobody owns.
 */
@AndroidEntryPoint
class CallService : Service() {
    @Inject
    lateinit var coordinator: CallCoordinator

    @Inject
    lateinit var modes: CallModes

    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** Main thread only: whether the notification shows, and in which form (ADR-102). */
    private val notice = OwnedNotice(NOTIFICATION_ID)

    /** Main thread: the re-post follows every post and stop in order. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onCreate() {
        super.onCreate()
        scope.launch { DiscreetMode.on.collect { repostIfNeeded() } }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_HANG_UP) {
            coordinator.hangup()
            stop()
            return START_NOT_STICKY
        }
        val types = foregroundTypes(this)
        if (types == 0 || !promote(types)) stop() else acquireLocks()
        // Never restarted by the system: a call cannot outlive the process that holds its keys.
        return START_NOT_STICKY
    }

    /** False when Android refuses the foreground service (for example started from the background). */
    private fun promote(types: Int): Boolean = try {
        val discreet = DiscreetMode.on.value
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(discreet), types)
        notice.posted(discreet)
        // The mode may have turned on after it was read: the notification then goes neutral at once.
        repostIfNeeded()
        true
    } catch (_: IllegalStateException) {
        false
    } catch (_: SecurityException) {
        false
    }

    /**
     * Main thread. Posts the notification again in place, neutral, only while this service still shows it (ADR-102):
     * never after [stop] or [onDestroy]. A refused re-post is tried once more on the next main-loop turn (security
     * review L4); if that fails too the ordinary words stay, which never name anyone, until the next post: a
     * foreground-service notification cannot be withdrawn while its service runs.
     */
    private fun repostIfNeeded(retry: Boolean = true) {
        if (!notice.needsRepost(DiscreetMode.on.value)) return
        val posted = try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(discreet = true))
            true
        } catch (_: RuntimeException) {
            false
        }
        if (posted) {
            notice.posted(neutral = true)
        } else if (retry) {
            // Dispatched, not immediate: the next turn of the main loop, still ordered with stop() and onDestroy().
            scope.launch(Dispatchers.Main) { repostIfNeeded(retry = false) }
        }
    }

    private fun stop() {
        // Before the notification goes: from here no re-post can bring it back (ADR-102).
        notice.ended()
        releaseLocks()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Every exit (hang-up, the system stopping the service, the process ending its call) releases both locks. */
    override fun onDestroy() {
        notice.ended()
        scope.cancel()
        // A stopService from outside removed the notification before this ran; a re-post in that instant would have
        // posted it again with nobody to remove it, so it goes here, after which nothing re-posts (ADR-102).
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
        releaseLocks()
        super.onDestroy()
    }

    /**
     * Keeps the radio and the audio threads awake for the call only (CALL_QUALITY.md section 5, ADR-063): a
     * low-latency Wi-Fi lock (high-performance before Android 10) and a partial CPU wake lock. Not reference
     * counted, so a repeated start holds each once. The wake lock carries a timeout at the call limit as a backstop:
     * even if every release path were missed it cannot outlive the longest call.
     */
    private fun acquireLocks() {
        if (wifiLock == null) {
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = applicationContext.getSystemService(WifiManager::class.java)
                ?.createWifiLock(mode, LOCK_TAG)
                ?.apply {
                    setReferenceCounted(false)
                    runCatching { acquire() }
                }
        }
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, LOCK_TAG)
                ?.apply {
                    setReferenceCounted(false)
                    runCatching { acquire(MAX_LOCK_MILLIS) }
                }
        }
    }

    private fun releaseLocks() {
        wifiLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wakeLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wifiLock = null
        wakeLock = null
    }

    private fun notification(discreet: Boolean): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager != null) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.call_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                // Privacy: nothing about the call on the lock screen, no badge, no sound.
                lockscreenVisibility = Notification.VISIBILITY_SECRET
                setShowBadge(false)
                setSound(null, null)
            }
            manager.createNotificationChannel(channel)
        }
        val hangUp = PendingIntent.getService(
            this,
            REQUEST_HANG_UP,
            Intent(this, CallService::class.java).setAction(ACTION_HANG_UP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val open = NoticeOpen.intent(this)?.let { launch ->
            PendingIntent.getActivity(this, REQUEST_OPEN, launch, PendingIntent.FLAG_IMMUTABLE)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(nook.core.assets.R.drawable.ic_launcher_monochrome)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .let { builder ->
                // ADR-096: the same neutral words in every mode, a Private call above all (no name, no content, no
                // mode); discreet mode says "New activity" instead (ADR-098), re-posted by this service (ADR-102).
                val ordinary = getString(CallNotification.contentFor(modes.state.value.active).title)
                val text = NoticeText(ordinary, null, NotificationCompat.VISIBILITY_SECRET)
                DiscreetNotice.applyOwned(builder, this, text, discreet)
            }
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
            .addAction(0, getString(R.string.call_notification_end), hangUp)
            .build()
    }

    companion object {
        const val ACTION_HANG_UP = "NOOK_CALL_HANG_UP"
        private const val CHANNEL_ID = "nook_call"
        private const val NOTIFICATION_ID = 4_201
        private const val REQUEST_HANG_UP = 1
        private const val REQUEST_OPEN = 2

        /** Neutral: lock names appear in system battery statistics. */
        private const val LOCK_TAG = "nook:call"

        /** The call limit (12 hours, ADR-062) plus a minute. */
        private const val MAX_LOCK_MILLIS = 12 * 60 * 60 * 1_000L + 60_000L

        /**
         * Microphone always (a call needs it); camera only when permitted, since Android refuses a camera service
         * without the permission. Zero when the microphone is not permitted: then no call media runs anyway.
         */
        internal fun foregroundTypes(context: Context): Int {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return MANIFEST_TYPES
            if (!granted(context, Manifest.permission.RECORD_AUDIO)) return 0
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            if (granted(context, Manifest.permission.CAMERA)) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            }
            return types
        }

        private fun granted(context: Context, permission: String): Boolean =
            ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

        /** Before Android 11 the manifest's types apply (ServiceInfo.FOREGROUND_SERVICE_TYPE_MANIFEST). */
        private const val MANIFEST_TYPES = -1
    }
}

/**
 * Keeps [CallService] running exactly while a call is active (ADR-061). Whether Nook is in the foreground reaches the
 * connection through [CallCoordinator.setForeground], called by the app in a fixed order with the app lock (ADR-084).
 */
object CallLifecycle {
    fun install(context: Context, coordinator: CallCoordinator) {
        val app = context.applicationContext
        // Main thread: starting and stopping a service is cheap and must not race with itself.
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            coordinator.view.map { it.state.isActive() }.distinctUntilChanged().collect { active ->
                val intent = Intent(app, CallService::class.java)
                if (active) start(app, intent) else app.stopService(intent)
            }
        }
    }

    /**
     * A call starts while Nook is in the foreground, so Android allows the service; if it still refuses, the call goes
     * on while Nook stays open. Not started at all without a usable type: a service started for the foreground must
     * promote itself, and one that cannot would crash the app.
     */
    private fun start(context: Context, intent: Intent) {
        if (CallService.foregroundTypes(context) == 0) return
        try {
            ContextCompat.startForegroundService(context, intent)
        } catch (_: IllegalStateException) {
            // Refused (ForegroundServiceStartNotAllowedException): the call goes on while Nook stays open.
        } catch (_: SecurityException) {
            // A permission was revoked between the check and the start: as above.
        }
    }
}
