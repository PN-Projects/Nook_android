package nook.feature.call

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import java.io.IOException

/**
 * Rings this phone for an incoming call (ADR-083), as a phone call does: the person's own default ringtone, looping on
 * the ring stream, and vibration, following the phone's own choices:
 * - ringer mode: silent rings with nothing, vibrate with vibration only, normal with the tone, plus vibration when
 *   the phone's "vibrate for calls" setting is on;
 * - Do Not Disturb: any filter other than "all" means no sound and no vibration (the notification still shows, by the
 *   system's own rules for its channel), since this sound is not tied to a notification the system could filter;
 * - a call or voice chat already running on the phone: vibration only, never a ringtone over someone's ear;
 * - with Nook not on screen, only when Nook may show notifications and its "Incoming calls" channel is still set to
 *   alert (high importance): a person who silenced or blocked that channel, or Nook's notifications, gets no ring
 *   with nothing on screen to explain it (security review M1, protocol review M1, round 2).
 *
 * [silence] quiets this phone for the ring under way, whichever source asked, until no source asks any more.
 *
 * Two sources can ask for the ring: the room connection's ringing call ([Source.Room]) and the Companion Link's
 * invitation while Nook is closed ([Source.Mailbox]). The sound plays while either asks and stops when neither does, so
 * opening Nook from the notification never restarts or doubles it. Each source's ask also expires on its own after
 * [MAX_RING_MILLIS] (protocol review H1): a missed "stop" can never leave the phone ringing. O(1): two sources.
 *
 * Thread-safe (one monitor). Never throws: a failing audio or vibrator service rings less, never crashes the caller.
 * Only system sound and vibration: no file is read, nothing leaves the phone.
 */
class CallRinger(context: Context) {
    enum class Source { Room, Mailbox }

    private val app = context.applicationContext
    private val sources = mutableSetOf<Source>()
    private val expiry = Handler(Looper.getMainLooper())
    private var player: MediaPlayer? = null
    private var vibrator: Vibrator? = null
    private var silenced = false

    /** Each source's latest ask: an expiry that waited on the lock never ends a newer ask (round 3, L1). */
    private val asks = IntArray(Source.entries.size)

    init {
        // Checked again when Nook leaves the screen: a ring that began in front, where the channel's settings do not
        // apply, stops if nothing would show it now (security review round 3, L-E). Observers attach on main.
        expiry.post {
            ProcessLifecycleOwner.get().lifecycle.addObserver(
                LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_STOP) leftFront() },
            )
        }
    }

    @Synchronized
    fun ring(source: Source, on: Boolean) {
        val wasRinging = sources.isNotEmpty()
        expiry.removeCallbacksAndMessages(source)
        val ask = ++asks[source.ordinal]
        if (on) {
            sources += source
            expiry.postAtTime({ expire(source, ask) }, source, SystemClock.uptimeMillis() + MAX_RING_MILLIS)
        } else {
            sources -= source
        }
        val ringing = sources.isNotEmpty()
        if (ringing && !wasRinging && !silenced) guarded { start() }
        if (!ringing && wasRinging) {
            silenced = false
            guarded { stop() }
        }
    }

    @Synchronized
    private fun expire(source: Source, ask: Int) {
        if (asks[source.ordinal] == ask) ring(source, false)
    }

    /** A new invitation replaced the one ringing: a Silence given to the old one does not carry over (round 3, M1). */
    @Synchronized
    fun newRing() {
        if (!silenced) return
        silenced = false
        if (sources.isNotEmpty()) guarded { start() }
    }

    /** The person asked for quiet: no sound or vibration until this ring ends, whichever source asks meanwhile. */
    @Synchronized
    fun silence() {
        if (sources.isEmpty()) return
        silenced = true
        guarded { stop() }
    }

    @Synchronized
    private fun leftFront() {
        if (sources.isEmpty() || silenced || alertsShown()) return
        silenced = true
        guarded { stop() }
    }

    private fun start() {
        if (!interruptionsAllowed() || !(inFront() || alertsShown())) return
        val audio = app.getSystemService(AudioManager::class.java)
        val mode = audio?.ringerMode ?: AudioManager.RINGER_MODE_NORMAL
        if (mode == AudioManager.RINGER_MODE_SILENT) return
        val busy = audio?.mode == AudioManager.MODE_IN_CALL || audio?.mode == AudioManager.MODE_IN_COMMUNICATION
        val tone = mode == AudioManager.RINGER_MODE_NORMAL && !busy
        // Separately guarded: a ringtone that cannot play falls back to vibration.
        if (tone) guarded { playTone() }
        val playing = player != null
        if (!playing || vibrateWhenRinging()) vibrate()
    }

    /** Only with no Do Not Disturb filter in force (security review M1). */
    private fun interruptionsAllowed(): Boolean {
        val manager = app.getSystemService(NotificationManager::class.java) ?: return true
        val filter = manager.currentInterruptionFilter
        return filter == NotificationManager.INTERRUPTION_FILTER_ALL ||
            filter == NotificationManager.INTERRUPTION_FILTER_UNKNOWN
    }

    private fun inFront(): Boolean =
        ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)

    /** Notifications allowed, and the ring channel (when it exists yet) still alerting. */
    private fun alertsShown(): Boolean {
        if (!NotificationManagerCompat.from(app).areNotificationsEnabled()) return false
        val channel = app.getSystemService(NotificationManager::class.java)?.getNotificationChannel(RING_CHANNEL)
        // No channel yet means nothing has ever shown a ring outside Nook: no sound either (round 3, L10).
        return channel != null && channel.importance >= NotificationManager.IMPORTANCE_HIGH
    }

    // Deprecated for writing by apps; still the only public way to read the phone's "vibrate for calls" choice.
    @Suppress("DEPRECATION")
    private fun vibrateWhenRinging(): Boolean =
        Settings.System.getInt(app.contentResolver, Settings.System.VIBRATE_WHEN_RINGING, 0) == 1

    /**
     * A looping player on the ring stream: [android.media.Ringtone] loops only from API 28, and Nook runs from API 26.
     * The default ringtone URI is the system's own; a phone without one still vibrates and shows the call.
     */
    private fun playTone() {
        val created = MediaPlayer()
        player = created
        created.setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build(),
        )
        created.setDataSource(app, Settings.System.DEFAULT_RINGTONE_URI)
        created.isLooping = true
        // Prepared off this monitor: a slow media server never blocks the main thread, which takes the same lock
        // (security review round 3, L-C). A ring that ended meanwhile never starts.
        created.setOnPreparedListener(::prepared)
        created.setOnErrorListener { failed, _, _ ->
            toneFailed(failed)
            true
        }
        created.prepareAsync()
    }

    @Synchronized
    private fun prepared(ready: MediaPlayer) {
        if (player === ready) guarded { ready.start() }
    }

    /** A tone that cannot play falls back to vibration while the ring is still wanted. */
    @Synchronized
    private fun toneFailed(failed: MediaPlayer) {
        if (player !== failed) return
        player = null
        runCatching { failed.release() }
        if (sources.isNotEmpty() && !silenced && vibrator == null) guarded { vibrate() }
    }

    private fun vibrate() {
        val device = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            app.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            app.getSystemService(Vibrator::class.java)
        } ?: return
        if (!device.hasVibrator()) return
        vibrator = device
        val effect = VibrationEffect.createWaveform(PATTERN, REPEAT_FROM)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            device.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_RINGTONE))
        } else {
            @Suppress("DEPRECATION") // The only way to tag a ring vibration before API 33.
            device.vibrate(
                effect,
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build(),
            )
        }
    }

    /** Each part stops on its own: a player that fails to release never leaves the vibration running. */
    private fun stop() {
        player?.let { playing ->
            player = null
            guarded { playing.stop() }
            guarded { playing.release() }
        }
        vibrator?.let { device ->
            vibrator = null
            guarded { device.cancel() }
        }
    }

    /**
     * System services fail in odd ways (a dead audio server, an unreadable ringtone, a revoked vibrate permission):
     * the ring degrades, and whatever was started is released.
     */
    @Suppress("TooGenericExceptionCaught")
    private inline fun guarded(action: () -> Unit) {
        try {
            action()
        } catch (_: RuntimeException) {
            releaseQuietly()
        } catch (_: IOException) {
            releaseQuietly()
        }
    }

    /** After a failure the player may be half-built: release it and leave vibration as it was. */
    private fun releaseQuietly() {
        val failed = player ?: return
        player = null
        runCatching { failed.release() }
    }

    companion object {
        /** No ask rings longer than this: past the longest invitation (90 s for the mailbox, less in a session). */
        const val MAX_RING_MILLIS = 95_000L

        /** The ring notification's channel (silent itself; this class plays the ring). */
        const val RING_CHANNEL = "nook_ring_call"

        /** Off, on, off: a ring's rhythm, repeated from the start. */
        private val PATTERN = longArrayOf(0, 1_000, 1_000)
        private const val REPEAT_FROM = 0
    }
}
