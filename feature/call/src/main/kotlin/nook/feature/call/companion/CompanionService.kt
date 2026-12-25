package nook.feature.call.companion

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import nook.core.designsystem.secure.DiscreetMode
import nook.core.designsystem.secure.DiscreetNotice
import nook.core.designsystem.secure.NoticeText
import nook.core.designsystem.secure.OwnedNotice
import nook.core.protocol.mailbox.MailboxMessage
import nook.core.rtc.PeerState
import nook.core.signaling.BrokerFanout
import nook.core.signaling.BrokerState
import nook.core.signaling.mailbox.EarlyInbox
import nook.core.signaling.mailbox.EarlyResult
import nook.core.signaling.mailbox.Mailbox
import nook.core.signaling.mailbox.WaitingNotice
import nook.feature.call.CallCoordinator
import nook.feature.call.CallRinger
import nook.feature.call.R
import javax.inject.Inject

/**
 * The Companion Link (ADR-067; ARCHITECTURE.md section 2): a foreground service that keeps the mailbox subscription
 * while Nook is closed, so a call can ring this phone. It owns no PeerConnection and no session key: an invitation
 * only shows a neutral "Incoming call" notification, and opening it hands the invitation to the room connection,
 * which still needs the full signed handshake after unlock.
 *
 * Its own notification is neutral, silent and hidden on the lock screen. Started from the foreground, after a reboot or
 * an update (CompanionBootReceiver), and again by Android after it ended the process (START_STICKY, ADR-083).
 *
 * Discreet mode (ADR-102): this service alone posts its two notifications (the link and the ring) again in the neutral
 * form when the mode turns on, under [ringLock], which also orders their posts and their removal, so a re-post can
 * never follow the link's stop or the ring's end. The ring is never withdrawn while its ringtone plays.
 */
@AndroidEntryPoint
class CompanionService : Service() {
    @Inject
    lateinit var mailbox: Mailbox

    @Inject
    lateinit var fanout: BrokerFanout

    @Inject
    lateinit var coordinator: CallCoordinator

    @Inject
    lateinit var waitingNotice: WaitingNotice

    @Inject
    lateinit var early: EarlyInbox

    @Inject
    lateinit var ringer: CallRinger

    @Inject
    lateinit var settings: CompanionSettings

    /**
     * The ring's state: [ringing], [ringTimeout] and [ringGeneration] change together under [ringLock] only, from the
     * inbox loop, the call view and the main thread alike (protocol review H1).
     */
    private val ringLock = Any()

    /** Ends the closed-Nook ring when its invitation ends, as the notification does. */
    private var ringTimeout: Job? = null

    /** Counts rings: a timeout ends only the ring it was set for, never a newer one. */
    private var ringGeneration = 0L

    /**
     * Tags handed to ring notifications, and the one the ring under way showed (its Silence must match). Seeded from
     * the boot clock, so a Silence left from an earlier process never matches a new one's ring (round 3, L2).
     */
    private var silenceTags = SystemClock.elapsedRealtime()
    private var ringingTag = -1L

    /** The nonce of the invitation the ring notification shows; null when none is shown. */
    private var ringing: ByteArray? = null

    /** Boot-clock time the ring under way ends; its re-post lasts only what is left (ADR-102). */
    private var ringEndsAt = 0L

    /** Under [ringLock]: the link's and the ring's notifications, and in which form each was built (ADR-102). */
    private val linkNotice = OwnedNotice(LINK_NOTIFICATION_ID)
    private val ringNotice = OwnedNotice(RING_NOTIFICATION_ID)

    private var destroyed = false

    @Volatile
    private var scope: CoroutineScope? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // A Silence reaching a running link needs no new promotion: a refusal there must not stop the link (L11).
        val silencing = intent?.action == ACTION_SILENCE && scope != null
        if (!silencing && !promote()) {
            stopSelf()
            return START_NOT_STICKY
        }
        // Turned off, or wiped (which clears the setting): a restart by Android must not bring the link back.
        if (!settings.enabled.value) {
            stopSelf()
            return START_NOT_STICKY
        }
        // The notification's Silence action, or the person swiping the ring away: quiet, not declined (review M2).
        if (intent?.action == ACTION_SILENCE) silence(intent.getLongExtra(EXTRA_RING, -1))
        if (scope == null) {
            // A failure in one of the link's loops never takes the process down (protocol review L-C); the inbox
            // loop restarts itself, the others are status only.
            val handler = CoroutineExceptionHandler { _, _ -> }
            // Assigned before anything runs on it, so a ring's timeout always finds it (round 3, L3).
            val created = CoroutineScope(SupervisorJob() + Dispatchers.Default + handler)
            scope = created
            run(created)
        }
        // ADR-083: Android starts the link again if it ends the process, so calls keep ringing and messages keep
        // alerting; a restart Android refuses (promote() false) stops it until Nook is next opened.
        return START_STICKY
    }

    override fun onDestroy() {
        synchronized(ringLock) {
            destroyed = true
            linkNotice.ended()
        }
        cancelRing()
        scope?.cancel()
        scope = null
        // Android removed the link notice when the service was stopped, before this ran; a re-post in that instant
        // would have posted it again with nobody to remove it. Nothing re-posts after `destroyed` (ADR-102).
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(LINK_NOTIFICATION_ID) }
        CompanionState.update { it.copy(running = false) }
        super.onDestroy()
    }

    private fun run(owner: CoroutineScope) {
        CompanionState.update { it.copy(running = true) }
        owner.launch { listen() }
        // Discreet mode turned on: this service brings its own notifications into the neutral form (ADR-102).
        owner.launch { DiscreetMode.on.collect { repostIfNeeded() } }
        // The ring notification goes as soon as the ring ends here (answered, declined, cancelled, timed out) or a
        // call is running, so it never invites to a call that is already over (protocol review M-B).
        owner.launch {
            var wasRinging = false
            coordinator.view.collect { view ->
                val active = view.state != PeerState.Idle && view.state != PeerState.Failed
                // Only while a ring is shown: no lock or binder call on every view change of a call (round 3, L7).
                val over = active || (wasRinging && !view.incomingCall)
                if (over && hasRing()) cancelRing()
                wasRinging = view.incomingCall
            }
        }
        owner.launch {
            combine(mailbox.health, fanout.health) { health, brokers ->
                health to brokers.count { it.state == BrokerState.Connected }
            }.collect { (health, connected) ->
                CompanionState.update {
                    it.copy(mailbox = health, brokersConnected = connected, brokersTotal = fanout.health.value.size)
                }
            }
        }
        owner.launch {
            val meter = BatteryMeter(getSystemService(BatteryManager::class.java))
            while (true) {
                val drain = meter.sample(System.currentTimeMillis())
                if (drain != null) CompanionState.update { it.copy(batteryPercentPerHour = drain) }
                delay(BATTERY_SAMPLE_MILLIS)
            }
        }
    }

    /** The mailbox inbox, started again after an unexpected failure (never on cancellation). */
    @Suppress("TooGenericExceptionCaught") // Any failure of one pass is survived; cancellation is rethrown.
    private suspend fun listen() {
        while (true) {
            try {
                mailbox.inbox().collect { message ->
                    when (message) {
                        is MailboxMessage.Hello -> ring(message)
                        is MailboxMessage.Cancel -> {
                            coordinator.cancelFromMailbox(message.nonce)
                            if (isRinging(message.nonce)) cancelRing()
                        }
                        // Something waits (ADR-083): with Nook open, the session brings it; closed, the chat's own
                        // neutral notification (its rules: hidden by choice, never a name or content).
                        is MailboxMessage.Waiting ->
                            if (!foreground() && coordinator.mayAlertFromMailbox()) waitingNotice.show()
                        // A short message itself (ADR-086): sealed for the chat under the same trust rule, then the
                        // same neutral notification, also when it could not be kept (protocol review M1); once per
                        // message, never per part or replay. With Nook open the chat moves it in at once.
                        is MailboxMessage.SmallChat -> if (coordinator.mayAlertFromMailbox()) {
                            val result = early.accept(message)
                            val whole = result == EarlyResult.Kept || result == EarlyResult.NotKept
                            if (whole && !foreground()) waitingNotice.show()
                        }
                        else -> Unit
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                delay(LISTEN_RETRY_MILLIS)
            }
        }
    }

    private fun cancelRing() = synchronized(ringLock) {
        // Before the notification goes: from here no re-post can bring it back (ADR-102).
        ringNotice.ended()
        ringing = null
        ringGeneration++
        ringTimeout?.cancel()
        ringTimeout = null
        ringer.ring(CallRinger.Source.Mailbox, false)
        getSystemService(NotificationManager::class.java)?.cancel(RING_NOTIFICATION_ID)
    }

    /**
     * Silence from the ring notification (its action, or a swipe): quiets this phone, whichever source rings, for the
     * ring it was shown for only; one from an earlier ring is ignored (protocol review L2, round 2).
     */
    private fun silence(tag: Long) = synchronized(ringLock) {
        if (ringing != null && tag == ringingTag) ringer.silence()
    }

    private fun hasRing(): Boolean = synchronized(ringLock) { ringing != null }

    private fun isRinging(nonce: ByteArray): Boolean = synchronized(ringLock) { ringing?.contentEquals(nonce) == true }

    /**
     * An authentic, fresh invitation goes straight to the room connection, which holds it until storage is unlocked
     * and the partner verified (and ignores it if the same call already rings). With Nook closed, a neutral
     * full-screen notification asks the person to open it, only for an invitation the room connection took (not over,
     * calls allowed, no call running). The notification carries nothing: Nook's launcher activity is exported, so an
     * intent that could ring would be forgeable by any app.
     */
    private fun ring(hello: MailboxMessage.Hello) {
        val until = coordinator.ringFromMailbox(hello.nonce, hello.sentAt) ?: return
        if (foreground() || !notificationsAllowed()) return
        val manager = getSystemService(NotificationManager::class.java) ?: return
        ensureRingChannel(manager)
        // The person blocked call notifications: no sound either, since nothing would show what rings (review M1).
        val channel = manager.getNotificationChannel(RING_CHANNEL)
        if (channel == null || channel.importance == NotificationManager.IMPORTANCE_NONE) return
        if (packageManager.getLaunchIntentForPackage(packageName) == null) return
        // A tag of this notification's own, so its Silence names this ring only; unused if the ring does not go ahead.
        val tag = synchronized(ringLock) { ++silenceTags }
        val duration = (until - System.currentTimeMillis()).coerceIn(MIN_RING_MILLIS, MAX_RING_MILLIS)
        synchronized(ringLock) {
            // Destroyed, or a newer ring was built meanwhile.
            if (destroyed || silenceTags != tag) return
            // The mode is read under the lock that orders the re-post, so a switch now is seen below or by it.
            val discreet = DiscreetMode.on.value
            val notification = ringNotification(tag, duration, discreet) ?: return
            // A newer invitation replacing the one ringing: a Silence given to the old one does not carry over
            // (protocol review round 3, M1).
            val replaced = ringing?.let { previous -> !previous.contentEquals(hello.nonce) } == true
            ringing = hello.nonce
            ringingTag = tag
            ringEndsAt = SystemClock.elapsedRealtime() + duration
            if (replaced) ringer.newRing()
            val generation = ++ringGeneration
            manager.notify(RING_NOTIFICATION_ID, notification)
            ringNotice.posted(discreet)
            ringer.ring(CallRinger.Source.Mailbox, true)
            ringTimeout?.cancel()
            ringTimeout = scope?.launch {
                delay(duration)
                // Checked and ended under one lock: a ring taken in between is never cancelled (review L1, round 2).
                synchronized(ringLock) { if (ringGeneration == generation) cancelRing() }
            }
            // The mode may have turned on since it was read: the ring goes neutral at once (ADR-102).
            repostRingLocked()
        }
    }

    /**
     * The ring notification for the ring tagged [tag], lasting [durationMillis], in the form [discreet] asks; null when
     * Nook has no launcher entry to open. Pure builder work and pending intents, no post. Built the same way for the
     * first post and a discreet re-post (ADR-102), so the Silence action, the delete intent and the full-screen intent
     * stay as they were.
     */
    private fun ringNotification(tag: Long, durationMillis: Long, discreet: Boolean): Notification? {
        val open = packageManager.getLaunchIntentForPackage(packageName) ?: return null
        // Immutable and explicit: nothing else can change where it goes.
        val pending = PendingIntent.getActivity(this, REQUEST_RING, open, PendingIntent.FLAG_IMMUTABLE)
        // Silence quiets this phone only; the caller keeps waiting until the invitation ends (review M2).
        val silence = PendingIntent.getService(
            this,
            REQUEST_SILENCE_BASE + (tag % SILENCE_REQUESTS).toInt(),
            Intent(this, CompanionService::class.java).setAction(ACTION_SILENCE).putExtra(EXTRA_RING, tag),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val neutral = NotificationCompat.Builder(this, RING_CHANNEL)
            .setSmallIcon(nook.core.assets.R.drawable.ic_launcher_monochrome)
            .setContentTitle(getString(R.string.companion_ring_title))
            .build()
        val ringText = NoticeText(
            getString(R.string.companion_ring_title),
            getString(R.string.companion_ring_text),
            NotificationCompat.VISIBILITY_PRIVATE,
        )
        return NotificationCompat.Builder(this, RING_CHANNEL)
            .setSmallIcon(nook.core.assets.R.drawable.ic_launcher_monochrome)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            // Discreet mode (ADR-098): "New activity" only, secret on the lock screen, so no public version; this
            // service re-posts it in that form when the mode turns on (ADR-102).
            .let { builder -> DiscreetNotice.applyOwned(builder, this, ringText, discreet) }
            .apply { if (!discreet) setPublicVersion(neutral) }
            .setAutoCancel(true)
            // Gone when the caller stops waiting: never an invitation to a call that is already over.
            .setTimeoutAfter(durationMillis)
            // The channel itself is silent; never setSilent, which groups the notification so that it shows no
            // heads-up and, from Android 13, no full-screen screen (protocol review round 3, H1). Only alert once: a
            // re-post in place never alerts again.
            .setOnlyAlertOnce(true)
            .setContentIntent(pending)
            .setFullScreenIntent(pending, true)
            .setDeleteIntent(silence)
            .addAction(0, getString(R.string.companion_ring_silence), silence)
            .build()
    }

    /** Discreet mode turned on, or may have: both notifications this service shows go neutral (ADR-102). */
    private fun repostIfNeeded() = synchronized(ringLock) {
        repostLinkLocked()
        repostRingLocked()
    }

    /** Caller holds [ringLock]. Only while the link runs: never after [onDestroy]. */
    private fun repostLinkLocked() {
        if (destroyed || !linkNotice.needsRepost(DiscreetMode.on.value)) return
        try {
            getSystemService(NotificationManager::class.java)
                ?.notify(LINK_NOTIFICATION_ID, linkNotification(discreet = true))
            linkNotice.posted(neutral = true)
        } catch (_: RuntimeException) {
            // Refused by the system: the ordinary words stay, which never name anyone.
        }
    }

    /**
     * Caller holds [ringLock]. The ring, re-posted in place and neutral while it still shows ([RingDiscreet]); ended
     * (ringtone and notification together) when that cannot be done, so it never sounds with nothing on screen and
     * never stays in the ordinary form. O(n) in Nook's few active notifications, only when the mode just turned on.
     */
    private fun repostRingLocked() {
        val discreet = DiscreetMode.on.value
        if (destroyed || !ringNotice.needsRepost(discreet)) return
        val manager = getSystemService(NotificationManager::class.java)
        val shown = try {
            manager?.activeNotifications?.any { it.id == RING_NOTIFICATION_ID && it.tag == null }
        } catch (_: RuntimeException) {
            null
        }
        val remaining = ringEndsAt - SystemClock.elapsedRealtime()
        val decision = RingDiscreet.decide(
            discreet = discreet,
            ringing = ringing != null && ringNotice.isShowing,
            shownNeutral = ringNotice.isNeutral,
            stillShown = shown,
            remainingMillis = remaining,
        )
        when (decision) {
            RingDiscreet.Decision.None -> Unit
            RingDiscreet.Decision.End -> cancelRing()
            RingDiscreet.Decision.Repost -> {
                val rebuilt = ringNotification(ringingTag, remaining, discreet = true)
                val posted = rebuilt != null && manager != null && try {
                    manager.notify(RING_NOTIFICATION_ID, rebuilt)
                    true
                } catch (_: RuntimeException) {
                    false
                }
                if (posted) ringNotice.posted(neutral = true) else cancelRing()
            }
        }
    }

    /**
     * The ring channel, silent itself (CallRinger plays the looping ringtone and vibration for as long as the ring
     * lasts). The first channel played a single notification sound, and a channel's sound cannot change once created,
     * so it is replaced; a person who had blocked it keeps it blocked (security review M1).
     */
    private fun ensureRingChannel(manager: NotificationManager) {
        val old = manager.getNotificationChannel(OLD_RING_CHANNEL)
        // Any importance the person lowered on the old channel (blocked, silent, low, default) carries over, so an
        // update never makes a discreet phone ring loudly (security review round 3, M-A). O(1).
        val importance = old?.importance?.coerceAtMost(NotificationManager.IMPORTANCE_HIGH)
            ?: NotificationManager.IMPORTANCE_HIGH
        if (old != null) manager.deleteNotificationChannel(OLD_RING_CHANNEL)
        manager.createNotificationChannel(
            NotificationChannel(
                RING_CHANNEL,
                getString(R.string.companion_ring_channel),
                importance,
            ).apply {
                // Privacy: the lock screen shows only the neutral public version; no badge.
                lockscreenVisibility = Notification.VISIBILITY_PRIVATE
                setShowBadge(false)
                // Silent itself: CallRinger plays the ringtone and vibration, looping, for as long as the ring lasts.
                setSound(null, null)
                enableVibration(false)
            },
        )
    }

    private fun foreground(): Boolean =
        ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    private fun notificationsAllowed(): Boolean {
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
    }

    /**
     * False when Android refuses the foreground service (for example started from the background). Under [ringLock],
     * so the link's post and its discreet re-post are ordered (ADR-102).
     */
    private fun promote(): Boolean = try {
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        } else {
            0
        }
        synchronized(ringLock) {
            val discreet = DiscreetMode.on.value
            ServiceCompat.startForeground(this, LINK_NOTIFICATION_ID, linkNotification(discreet), type)
            linkNotice.posted(discreet)
            // The mode may have turned on after it was read: the notice then goes neutral at once.
            repostLinkLocked()
        }
        true
    } catch (_: IllegalStateException) {
        false
    } catch (_: SecurityException) {
        false
    }

    private fun linkNotification(discreet: Boolean): Notification {
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(
            NotificationChannel(
                LINK_CHANNEL,
                getString(R.string.companion_link_channel),
                NotificationManager.IMPORTANCE_MIN,
            ).apply {
                // Privacy: nothing on the lock screen, no badge, no sound.
                lockscreenVisibility = Notification.VISIBILITY_SECRET
                setShowBadge(false)
                setSound(null, null)
            },
        )
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let { launch ->
            PendingIntent.getActivity(this, REQUEST_OPEN, launch, PendingIntent.FLAG_IMMUTABLE)
        }
        val linkText = NoticeText(getString(R.string.companion_link_title), null, NotificationCompat.VISIBILITY_SECRET)
        return NotificationCompat.Builder(this, LINK_CHANNEL)
            .setSmallIcon(nook.core.assets.R.drawable.ic_launcher_monochrome)
            .setOngoing(true)
            .setSilent(true)
            .let { builder -> DiscreetNotice.applyOwned(builder, this, linkText, discreet) }
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(open)
            .build()
    }

    private companion object {
        const val LINK_CHANNEL = "nook_companion"
        const val OLD_RING_CHANNEL = "nook_ring"
        const val RING_CHANNEL = CallRinger.RING_CHANNEL
        const val LINK_NOTIFICATION_ID = 4_301
        const val RING_NOTIFICATION_ID = 4_302
        const val REQUEST_OPEN = 1
        const val REQUEST_RING = 2
        const val REQUEST_SILENCE_BASE = 100
        const val SILENCE_REQUESTS = 1_000L
        const val ACTION_SILENCE = "nook.companion.SILENCE"
        const val EXTRA_RING = "ring"

        /** The notification lasts as long as the invitation (90 s from its send, CallCoordinator), within bounds. */
        const val MIN_RING_MILLIS = 1_000L
        const val MAX_RING_MILLIS = 90_000L
        const val LISTEN_RETRY_MILLIS = 30_000L
        const val BATTERY_SAMPLE_MILLIS = 15L * 60 * 1000
    }
}
