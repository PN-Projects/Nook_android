package nook.feature.watch

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.core.content.ContextCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.ContentDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import nook.core.media.watch.StreamClient
import nook.core.media.watch.WatchEffect
import kotlin.math.abs

/** What the local player tells the coordinator. Main thread. */
internal interface WatchPlayerEvents {
    /** Prepared and buffered at [positionMillis]: the first time, and again after a reported stall. */
    fun onPlayerReady(positionMillis: Long)

    /** Stalled while meant to play for longer than a seek's own buffering. */
    fun onPlayerStalled(positionMillis: Long)

    fun onPlayerEnded()

    /**
     * Listen together only (ADR-118 amendment): the headphones went, so the audio would move to the loudspeaker. The
     * coordinator turns it into a shared pause; the player itself never pauses alone.
     */
    fun onAudioBecomingNoisy()

    /** The file cannot be played or read any more (gone, permission lost, unsupported). */
    fun onPlayerFailed()
}

/** What the player reads: this phone's own copy, or the partner's film over the stream channel (ADR-076). */
internal sealed interface WatchMedia {
    // Not a data class: a content URI can name the file, and must never reach a log line (review L9).
    class Local(val uri: Uri) : WatchMedia {
        override fun toString(): String = "Local(redacted)"
    }

    class Stream(val client: StreamClient) : WatchMedia
}

/**
 * The film's player (ADR-075, ADR-076): an ExoPlayer that only ever reads the picked content:// URI, or in Stream mode
 * only the stream client (no HTTP or other network data source is built, so nothing can leave the phone from here).
 * It executes the session's effects at their instants on this phone's monotonic clock (System.nanoTime, as the
 * session layer uses) and reports readiness and stalls. Audio focus is not requested: a focus loss would pause one
 * phone alone and break the shared timeline, and the call's own audio keeps its communication mode. Main thread
 * only; [release] on every exit path.
 */
@OptIn(UnstableApi::class)
internal class WatchPlayer(
    context: Context,
    media: WatchMedia,
    private val events: WatchPlayerEvents,
    /** The session layer's monotonic clock (NookClock.monotonicNanos). */
    private val nanos: () -> Long,
    /**
     * Listen together (ADR-118): music rather than a film. Still no audio focus, for the same reason: one phone must
     * never pause alone, and during a call the music mixes under the call's voice instead of taking the audio. The
     * headphones going is reported ([WatchPlayerEvents.onAudioBecomingNoisy]) so both phones pause together, rather
     * than the music moving to the loudspeaker with nobody looking.
     */
    music: Boolean = false,
) {
    private val appContext: Context = context.applicationContext
    private val handler = Handler(Looper.getMainLooper())

    /**
     * ACTION_AUDIO_BECOMING_NOISY, registered while a music player lives. Not exported: only the system's own
     * broadcast reaches it (a broadcast from the system is delivered to a not-exported receiver).
     */
    private val noisy: BroadcastReceiver? = if (music) {
        object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!released && intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                    events.onAudioBecomingNoisy()
                }
            }
        }
    } else {
        null
    }
    private val onlySource = when (media) {
        is WatchMedia.Local -> DataSource.Factory { ContentDataSource(context) }
        is WatchMedia.Stream -> DataSource.Factory { StreamDataSource(media.client) }
    }
    val exo: ExoPlayer = ExoPlayer.Builder(context)
        .setMediaSourceFactory(DefaultMediaSourceFactory(onlySource))
        .apply { if (media is WatchMedia.Stream) setLoadControl(streamLoadControl()) }
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(C.USAGE_MEDIA)
                .setContentType(if (music) C.AUDIO_CONTENT_TYPE_MUSIC else C.AUDIO_CONTENT_TYPE_MOVIE)
                .build(),
            false,
        )
        .setHandleAudioBecomingNoisy(false)
        // No playback diagnostics to the platform's MediaMetrics service: nothing about what is watched leaves Nook.
        .setUsePlatformDiagnostics(false)
        .setSeekForwardIncrementMs(SKIP_MILLIS)
        .setSeekBackIncrementMs(SKIP_MILLIS)
        .build()

    private var speed = 1f
    private var rate = 1.0
    private var announced = false
    private var stalled = false
    private var released = false

    /** Until this uptime, buffering is the tail of a seek this player made, not a stall (ADR-079). */
    private var seekGraceUntil = 0L
    private val pendingAction = Runnable { runPending() }
    private var pending: WatchEffect.Schedule? = null
    private val stallCheck = Runnable {
        if (!released && exo.playbackState == Player.STATE_BUFFERING && exo.playWhenReady) {
            stalled = true
            events.onPlayerStalled(exo.currentPosition)
        }
    }

    private val listener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            when (playbackState) {
                Player.STATE_READY -> {
                    handler.removeCallbacks(stallCheck)
                    if (!announced || stalled) {
                        announced = true
                        stalled = false
                        events.onPlayerReady(exo.currentPosition)
                    }
                }
                Player.STATE_BUFFERING -> if (announced && exo.playWhenReady) {
                    handler.removeCallbacks(stallCheck)
                    // An exact seek decodes from the previous key frame, which a long-GOP film or a slow decoder
                    // can take well over the stall threshold for; pausing both phones for it would feed the next
                    // drift seek and loop. A seek's buffering gets its grace; a real stall still pauses both.
                    val grace = seekGraceUntil - SystemClock.uptimeMillis()
                    handler.postDelayed(stallCheck, maxOf(STALL_MILLIS, grace))
                }
                Player.STATE_ENDED -> events.onPlayerEnded()
                else -> Unit
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            events.onPlayerFailed()
        }
    }

    init {
        exo.addListener(listener)
        noisy?.let { receiver ->
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        // Exact seeks: both phones must land on the same frame, not the nearest key frame.
        exo.setSeekParameters(SeekParameters.EXACT)
        exo.setMediaItem(
            MediaItem.fromUri(
                when (media) {
                    is WatchMedia.Local -> media.uri
                    is WatchMedia.Stream -> StreamDataSource.FILM
                },
            ),
        )
        exo.playWhenReady = false
        exo.prepare()
    }

    val positionMillis: Long get() = if (released) 0 else exo.currentPosition.coerceAtLeast(0)

    /** The intent, not the momentary state: a player buffering toward play counts as playing. */
    val playing: Boolean get() = !released && exo.playWhenReady

    /** Loading or decoding toward the position (a seek still landing): drift is not judged meanwhile. */
    val buffering: Boolean get() = !released && exo.playbackState == Player.STATE_BUFFERING

    val durationMillis: Long get() = if (released) 0 else exo.duration.takeIf { it != C.TIME_UNSET } ?: 0

    val bufferedMillis: Long get() = if (released) 0 else exo.bufferedPosition

    /** Be at the effect's position at its instant, then play or stay paused. */
    fun schedule(effect: WatchEffect.Schedule) {
        if (released) return
        handler.removeCallbacks(pendingAction)
        pending = null
        // The speed changes at the instant, like everything else: until then the old speed is what both phones
        // projected the named position with (protocol review M4).
        val waitNanos = effect.atNanos - nanos()
        if (waitNanos <= 0) {
            execute(effect, lateMillis = -waitNanos / NANOS_PER_MILLI)
            return
        }
        if (effect.play) {
            val ahead = if (exo.playWhenReady) (waitNanos / NANOS_PER_MILLI * speed).toLong() else 0
            val expectedThen = exo.currentPosition + ahead
            if (!(exo.playWhenReady && abs(expectedThen - effect.positionMillis) < CONTINUE_MILLIS)) {
                // Park at the target so the decoder is ready when the instant comes.
                exo.playWhenReady = false
                seekTo(effect.positionMillis)
            }
        }
        pending = effect
        handler.postAtTime(pendingAction, SystemClock.uptimeMillis() + waitNanos / NANOS_PER_MILLI)
    }

    private fun runPending() {
        val effect = pending ?: return
        pending = null
        execute(effect, lateMillis = ((nanos() - effect.atNanos) / NANOS_PER_MILLI).coerceAtLeast(0))
    }

    private fun execute(effect: WatchEffect.Schedule, lateMillis: Long) {
        if (released) return
        speed = effect.speedPermille / PERMILLE
        applySpeed()
        val target = effect.positionMillis + if (effect.play) (lateMillis * speed).toLong() else 0
        // Playing on: a small gap is left to the drift correction rather than a visible seek.
        val snap = if (effect.play) CONTINUE_MILLIS else PAUSE_SNAP_MILLIS
        if (abs(exo.currentPosition - target) > snap) seekTo(target)
        exo.playWhenReady = effect.play
    }

    /** A drift correction: [factor] times the session speed. */
    fun rate(factor: Double) {
        if (released) return
        rate = factor
        applySpeed()
    }

    fun seek(positionMillis: Long) {
        if (!released) seekTo(positionMillis)
    }

    private fun seekTo(positionMillis: Long) {
        seekGraceUntil = SystemClock.uptimeMillis() + SEEK_GRACE_MILLIS
        exo.seekTo(positionMillis)
    }

    fun hold() {
        if (released) return
        handler.removeCallbacks(pendingAction)
        pending = null
        exo.playWhenReady = false
    }

    /** The movie's own volume, 0 to 1: the mix against the partner's voice is this slider (FR-WATCH-10). */
    var volume: Float
        get() = if (released) 0f else exo.volume
        set(value) {
            if (!released) exo.volume = value.coerceIn(0f, 1f)
        }

    /**
     * Turns the film's own subtitle tracks on or off. Off while the person's own subtitle file shows (ADR-105), so two
     * sets of subtitles never overlap; on again leaves the track choice to the player's default.
     */
    fun embeddedSubtitles(enabled: Boolean) {
        if (released) return
        exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, !enabled)
            .build()
    }

    fun release() {
        if (released) return
        released = true
        handler.removeCallbacks(pendingAction)
        handler.removeCallbacks(stallCheck)
        exo.removeListener(listener)
        noisy?.let { receiver -> runCatching { appContext.unregisterReceiver(receiver) } }
        exo.release()
    }

    private fun applySpeed() {
        exo.setPlaybackSpeed((speed * rate).toFloat())
    }

    companion object {
        const val SKIP_MILLIS = 10_000L

        /**
         * Stream mode keeps 30 to 60 seconds ahead (ARCHITECTURE.md section 6.2): loading pauses when a minute is
         * held, so the stream rests between bursts instead of competing with the call all the time.
         */
        private fun streamLoadControl(): LoadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                STREAM_MIN_BUFFER_MILLIS,
                STREAM_MAX_BUFFER_MILLIS,
                START_BUFFER_MILLIS,
                RESUME_MILLIS
            )
            // Bounded in bytes too, whatever the film's bitrate (security review M2): about 33 s of an 8 Mbit/s film.
            .setTargetBufferBytes(STREAM_BUFFER_BYTES)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        private const val STREAM_BUFFER_BYTES = 32 shl 20
        private const val STREAM_MIN_BUFFER_MILLIS = 30_000
        private const val STREAM_MAX_BUFFER_MILLIS = 60_000
        private const val START_BUFFER_MILLIS = 2_500
        private const val RESUME_MILLIS = 5_000
        private const val STALL_MILLIS = 900L
        private const val SEEK_GRACE_MILLIS = 3_000L
        private const val CONTINUE_MILLIS = 80L
        private const val PAUSE_SNAP_MILLIS = 30L
        private const val PERMILLE = 1_000f
        private const val NANOS_PER_MILLI = 1_000_000L
    }
}
