package nook.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.platform.DeliveryHold
import nook.core.designsystem.secure.DiscreetMode
import nook.core.designsystem.secure.DiscreetNotice
import nook.core.designsystem.secure.NoticeText
import nook.core.designsystem.secure.OwnedNotice
import nook.core.storage.StorageSession
import javax.inject.Inject

/**
 * Keeps Nook's process running, and its processor awake, while a delivery hold lasts (ADR-084): at most
 * [DeliveryHold.GRACE_MILLIS] after Nook leaves the screen with something still on its way. Without it Android may
 * freeze or end a process with no screen, and the hold would be a promise nobody keeps.
 *
 * - Holds no key and no session: storage and the room connection stay where they are; this only keeps them alive.
 * - The notification is neutral and secret on the lock screen: no name, no count, no kind of item.
 * - The wake lock carries a timeout just past the grace, so even a missed release cannot outlive the hold's bound;
 *   the hold's own deadline is boot-elapsed time, which the wake lock makes real time.
 * - Never restarted by the system: a hold cannot outlive the process whose keys it is about.
 * - Discreet mode (ADR-102): this service alone posts its notification again in the neutral form when the mode turns
 *   on, and only while it is in the foreground; post, re-post and stop all run on the main thread, in order.
 *
 * Security: not exported (manifest), so only Nook's own intents reach it.
 */
@AndroidEntryPoint
class DeliveryService : Service() {
    @Inject
    lateinit var hold: DeliveryHold

    @Inject
    lateinit var session: StorageSession

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watch: Job? = null

    /** The newest start: only it may stop the service (stopSelfResult), whichever hold's watch ends last. */
    @Volatile
    private var latestStart = 0
    private var wakeLock: PowerManager.WakeLock? = null

    /** Main thread only: whether the notification shows, and in which form (ADR-102). */
    private val notice = OwnedNotice(NOTIFICATION_ID)

    override fun onCreate() {
        super.onCreate()
        scope.launch { DiscreetMode.on.collect { repostIfNeeded() } }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        latestStart = startId
        // A service started for the foreground must promote itself even when the hold has ended meanwhile, or Android
        // ends the app; it then stops at once. Nothing else ever stops it before this point (no stopService).
        if (!promote()) {
            // Refused: the hold fails closed, since nothing would keep its timers running (security review H2).
            hold.end()
            stop(startId)
            return START_NOT_STICKY
        }
        if (!hold.delivering.value) {
            // An earlier hold's close tail still running keeps its wake lock and stops the service itself, under the
            // newest start (protocol review round 3, L3).
            if (watch?.isActive != true) stop(startId)
            return START_NOT_STICKY
        }
        // Without a held wake lock the hold's bound would not be real time: fail closed (security review L4).
        if (!acquireWakeLock()) {
            hold.end()
            stop(startId)
            return START_NOT_STICKY
        }
        hold.promoted()
        watch?.cancel()
        watch = scope.launch {
            hold.delivering.first { !it }
            // Awake until storage has closed and dropped its keys, so keys never wait out a sleeping phone after the
            // hold (security review M1, round 3 L1); bounded, since a timed lock delay may rightly keep storage open.
            withTimeoutOrNull(CLOSE_TAIL_MILLIS) { session.keysHeld.first { !it } }
            stop(latestStart)
        }
        return START_NOT_STICKY
    }

    /** False when Android refuses the foreground service (for example, too late after Nook left the screen). */
    private fun promote(): Boolean = try {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
            0
        }
        val discreet = DiscreetMode.on.value
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(discreet), type)
        notice.posted(discreet)
        // The mode may have turned on after it was read: the notification then goes neutral at once.
        repostIfNeeded()
        true
    } catch (_: IllegalStateException) {
        false
    } catch (_: SecurityException) {
        false
    }

    /** Acquires, or renews for a new hold, the wake lock (security review L5); false when it cannot be held. */
    private fun acquireWakeLock(): Boolean {
        val lock = wakeLock ?: getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, LOCK_TAG)
            ?.apply { setReferenceCounted(false) }
            ?: return false
        wakeLock = lock
        // Non-counted: acquiring again replaces the timeout, so each hold gets its full bound and no more.
        return runCatching { lock.acquire(DeliveryHold.GRACE_MILLIS + LOCK_MARGIN_MILLIS + CLOSE_TAIL_MILLIS) }
            .isSuccess && lock.isHeld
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

    /** Stops only if no newer start arrived meanwhile (a new hold's start keeps the service). */
    private fun stop(startId: Int) {
        // Before the notification goes: from here no re-post can bring it back; a newer start posts it again.
        notice.ended()
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelfResult(startId)
    }

    private fun releaseWakeLock() {
        wakeLock?.let { lock -> runCatching { if (lock.isHeld) lock.release() } }
        wakeLock = null
    }

    override fun onDestroy() {
        notice.ended()
        scope.cancel()
        // After the last possible re-post on this thread: nothing this service posted outlives it (ADR-102).
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
        releaseWakeLock()
        super.onDestroy()
    }

    /** Android 15 ends a data-sync service after its daily allowance; the hold is far shorter, but end cleanly. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        hold.end()
        stop(startId)
    }

    private fun notification(discreet: Boolean): Notification {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.delivery_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
                .apply {
                    // Privacy: nothing on the lock screen, no badge, no sound.
                    lockscreenVisibility = Notification.VISIBILITY_SECRET
                    setShowBadge(false)
                    setSound(null, null)
                },
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(nook.core.assets.R.drawable.ic_launcher_monochrome)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .let { builder ->
                // Discreet mode (ADR-098): "New activity" instead of the delivery wording; secret either way. Re-posted
                // by this service when the mode turns on (ADR-102).
                val ordinary = getString(R.string.delivery_notification_title)
                val text = NoticeText(ordinary, null, NotificationCompat.VISIBILITY_SECRET)
                DiscreetNotice.applyOwned(builder, this, text, discreet)
            }
            .setPriority(NotificationCompat.PRIORITY_MIN)
            // Shown at once, not after Android's 10-second deferral: a hold is always visible (security review M3).
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private companion object {
        const val CHANNEL_ID = "nook_delivery"
        const val NOTIFICATION_ID = 4_203

        /** Neutral: lock names appear in system battery statistics. */
        const val LOCK_TAG = "nook:delivery"

        /** The wake lock outlives the grace by this much at most, as a backstop for a missed release. */
        const val LOCK_MARGIN_MILLIS = 5_000L

        /** After a hold ends, how long the service stays awake for storage to close (its lock grace is 2 s). */
        const val CLOSE_TAIL_MILLIS = 5_000L
    }
}

/**
 * Starts [DeliveryService] when a hold finds something on its way (ADR-084): within a probe of Nook leaving the screen,
 * while Android still lets the app start a foreground service. Never stops it from outside: a service started for the
 * foreground and stopped before it promotes itself would end the app (protocol review C1); it stops itself.
 * Call once from Application.onCreate.
 */
object DeliveryLifecycle {
    fun install(context: Context, hold: DeliveryHold) {
        val app = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
            hold.delivering.collect { delivering ->
                if (delivering) start(app, hold)
            }
        }
    }

    /** Refused (too late after leaving, on some versions): the hold ends at once, failing closed. */
    private fun start(context: Context, hold: DeliveryHold) {
        try {
            ContextCompat.startForegroundService(context, Intent(context, DeliveryService::class.java))
        } catch (_: IllegalStateException) {
            hold.end() // ForegroundServiceStartNotAllowedException.
        } catch (_: SecurityException) {
            hold.end()
        }
    }
}
