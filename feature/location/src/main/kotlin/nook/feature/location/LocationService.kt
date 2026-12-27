package nook.feature.location

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import nook.core.designsystem.secure.DiscreetMode
import nook.core.designsystem.secure.DiscreetNotice
import nook.core.designsystem.secure.OwnedNotice
import nook.core.protocol.location.ShareMode
import javax.inject.Inject

/**
 * The persistent indicator of this phone's own share (LOCATION_SHARING.md section 4, ADR-106 item 8): a foreground
 * service of type location whose notification says who sees the location and when it ends, with a one-tap Stop.
 *
 * - Started only from a visible Nook screen ([LocationPresence.show]); never restarted by the system. After a process
 *   death the share's row brings it back when Nook is next opened, not before (no position without the indicator).
 * - [LocationPresence.shown] is true only after a successful startForeground, while the notification is verified on
 *   screen, and never after the start of [stop]: the engine samples only then (security review H2).
 * - Swiped away (Android 14 and later let a person dismiss it): posted again at once from its delete intent, and by
 *   the presence's check every second. The indicator is never left off while a share runs; ending the share is one
 *   tap on Stop.
 * - No coordinate, no name, no content in the notification ([LocationNotice]).
 * - Discreet mode: posted again in place with the discreet wording, never withdrawn ([OwnedNotice], ADR-102).
 *
 * Security: not exported (manifest); the Stop action is an explicit, immutable pending intent to this service. The
 * daily reminder's "Keep sharing" adds a day of sharing, so it never confirms from the notification: it opens Nook,
 * which asks for its lock (and Android for the phone's) before the banner's Keep sharing can confirm (security review:
 * no extension from a lock screen). Stop stays one tap from anywhere, because it only reduces sharing.
 */
@AndroidEntryPoint
class LocationService : Service() {
    @Inject
    lateinit var engine: LocationEngine

    @Inject
    lateinit var presence: LocationPresence

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var watch: Job? = null
    private var shownEnd: Long? = null

    /** The confirmation deadline shown while the daily reminder is due (ADR-117); null otherwise. */
    private var shownConfirm: Long? = null

    /** Main thread only: whether the notification shows, and in which form (ADR-102). */
    private val notice = OwnedNotice(NOTIFICATION_ID)

    override fun onCreate() {
        super.onCreate()
        scope.launch { DiscreetMode.on.collect { repostIfNeeded() } }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISMISSED) {
            // The person swiped the notification away while the share runs: it comes back at once.
            if (notice.isShowing) post() else stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            // One tap, final: the engine ends the share and tells the partner; the watch then removes the notice.
            // A Find share's Stop ends Find each other for both (ADR-117).
            scope.launch { if (engine.state.value.own?.mode == ShareMode.Find) engine.stopFind() else engine.stop() }
            if (!notice.isShowing) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        // Started for the foreground: promote even if the share ended meanwhile (or Android ends the app), then stop.
        shownEnd = engine.state.value.own?.endsAtMillis
        shownConfirm = engine.state.value.own?.takeIf { it.confirmDue }?.confirmByMillis
        if (!promote()) {
            stop()
            return START_NOT_STICKY
        }
        presence.started(::post)
        if (watch?.isActive != true) {
            watch = scope.launch {
                engine.state.map { state -> state.own?.let { own -> own.endsAtMillis to dueConfirm(own) } }
                    .distinctUntilChanged()
                    .collect { shown ->
                        if (shown == null) {
                            stop()
                        } else if (shown.first != shownEnd || shown.second != shownConfirm) {
                            shownEnd = shown.first
                            shownConfirm = shown.second
                            post()
                        }
                    }
            }
        }
        return START_NOT_STICKY
    }

    /** False when Android refuses the service (too late after leaving the screen, or no location permission). */
    private fun promote(): Boolean = try {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
        } else {
            0
        }
        val discreet = DiscreetMode.on.value
        notice.claim()
        ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(discreet), type)
        notice.posted(discreet)
        repostIfNeeded()
        true
    } catch (_: IllegalStateException) {
        notice.ended()
        false
    } catch (_: SecurityException) {
        notice.ended()
        false
    }

    /** Main thread. The new end time, in place, while the service still shows it. */
    private fun post() {
        if (!notice.isShowing) return
        val discreet = DiscreetMode.on.value
        val posted = runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(discreet))
        }.isSuccess
        if (posted) notice.posted(discreet)
    }

    /** Main thread. Posts it again with the discreet wording when the mode turns on (ADR-102); never after [stop]. */
    private fun repostIfNeeded() {
        if (!notice.needsRepost(DiscreetMode.on.value)) return
        val posted = runCatching {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(discreet = true))
        }.isSuccess
        if (posted) notice.posted(neutral = true)
    }

    private fun stop() {
        // Sampling stops before the indicator goes: never a position without the notification.
        presence.stopped()
        notice.ended()
        watch?.cancel()
        watch = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        presence.stopped()
        notice.ended()
        scope.cancel()
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(NOTIFICATION_ID) }
        super.onDestroy()
    }

    /** Android 15 may end a service of this type after its allowance; the share then stops cleanly. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        scope.launch { engine.stop() }
        stop()
    }

    private fun notification(discreet: Boolean): Notification {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(
                LocationNotices.CHANNEL_ID,
                getString(R.string.location_channel_name),
                NotificationManager.IMPORTANCE_LOW,
            )
                .apply {
                    setShowBadge(false)
                    setSound(null, null)
                },
        )
        val words = LocationNotice.Words(
            title = getString(R.string.location_notice_title),
            discreetTitle = getString(R.string.location_notice_title_discreet),
            until = getString(R.string.location_notice_until),
            confirm = getString(R.string.location_notice_confirm),
        )
        val now = System.currentTimeMillis()
        val endsAt = shownEnd?.let { endText(this, it, now) }
        val confirmBy = shownConfirm?.let { endText(this, it, now) }
        val text = LocationNotice.text(discreet, endsAt, words, confirmBy)
        val builder = NotificationCompat.Builder(this, LocationNotices.CHANNEL_ID)
            .setSmallIcon(nook.core.assets.R.drawable.ic_launcher_monochrome)
            .setContentTitle(text.title)
            .setContentText(text.text)
            .setVisibility(text.visibility)
            .setOngoing(true)
            .setSilent(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            // Owner-managed under discreet mode: re-posted here, never withdrawn (ADR-102).
            .addExtras(Bundle().apply { putBoolean(DiscreetNotice.EXTRA_OWNER_REPOSTS, true) })
            .setContentIntent(openApp())
            .addAction(0, getString(R.string.location_stop), stopIntent())
            // Swiped away (Android 14 and later): the service posts it again while the share runs.
            .setDeleteIntent(dismissedIntent())
            // Shown at once, not after Android's 10-second deferral: a share is always visible.
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        // The daily reminder (ADR-117): beside Stop, an action that opens Nook behind its lock, where the banner
        // confirms. Never a confirmation from the notification itself, which a locked phone's lock screen can show.
        val open = openApp()
        if (confirmBy != null && open != null) {
            builder.addAction(0, getString(R.string.location_confirm_open), open)
        }
        return builder.build()
    }

    /** The confirmation deadline while the daily reminder is due (ADR-117), else null. */
    private fun dueConfirm(own: OwnView): Long? = own.confirmByMillis.takeIf { own.confirmDue }

    /** Explicit and immutable: only this service, and nothing another app can fill in. */
    private fun stopIntent(): PendingIntent = PendingIntent.getService(
        this,
        REQUEST_STOP,
        Intent(this, LocationService::class.java).setAction(ACTION_STOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /** Explicit and immutable, like [stopIntent]: tells this service the notification was swiped away. */
    private fun dismissedIntent(): PendingIntent = PendingIntent.getService(
        this,
        REQUEST_DISMISSED,
        Intent(this, LocationService::class.java).setAction(ACTION_DISMISSED),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun openApp(): PendingIntent? = packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
        PendingIntent.getActivity(this, REQUEST_OPEN, launch, PendingIntent.FLAG_IMMUTABLE)
    }

    private companion object {
        const val NOTIFICATION_ID = LocationNotices.NOTIFICATION_ID
        const val ACTION_STOP = "nook.feature.location.STOP"
        const val ACTION_DISMISSED = "nook.feature.location.DISMISSED"
        const val REQUEST_STOP = 1
        const val REQUEST_OPEN = 2
        const val REQUEST_DISMISSED = 3
    }
}
