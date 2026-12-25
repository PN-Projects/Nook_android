package nook.core.media.voice

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.media.PlaybackParams
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.media.VaultMedia
import nook.core.media.VaultRef
import java.io.IOException

/** One prepared voice note: a thin, testable face of the platform player. Called from one thread (main). */
interface VoiceTrack {
    val durationMillis: Long
    val positionMillis: Long

    /** Starts or resumes at [speed]. False when the player refused (it is then unusable). */
    fun play(speed: Float): Boolean

    fun pause()

    fun seekTo(millis: Long)

    /** Applied at once while playing; remembered for the next [play] otherwise. */
    fun setSpeed(speed: Float)

    /** Frees the player and the vault channel; idempotent. */
    fun release()
}

/** What a track tells its owner: it reached its end, or something else took the audio (a call, another app). */
interface VoiceTrackEvents {
    fun onEnded()

    fun onInterrupted()

    fun onFailed()
}

/** Opens tracks; faked in tests. */
fun interface VoiceTrackOpener {
    suspend fun open(ref: VaultRef, events: VoiceTrackEvents): Outcome<VoiceTrack>
}

/**
 * Voice notes through the platform player (the stack VaultPlayer already uses, no new dependency): it reads the
 * vault's decrypting channel, never a file path (FR-MEDIA-4). Each playing track holds transient audio focus, so a
 * phone call or another app taking the audio pauses it.
 */
class VaultVoiceTracks(
    private val context: Context,
    private val media: VaultMedia,
    private val dispatchers: DispatcherProvider,
) : VoiceTrackOpener {
    /**
     * Preparing is not interruptible, so it runs to its end even when the caller gave up; a track nobody waits for
     * any more is released at once instead of leaking a player and a vault channel.
     */
    override suspend fun open(ref: VaultRef, events: VoiceTrackEvents): Outcome<VoiceTrack> {
        val opened = when (val source = media.playback(ref)) {
            is Outcome.Failure -> source
            is Outcome.Success -> withContext(dispatchers.io + NonCancellable) { prepare(source.value, events) }
        }
        if (!currentCoroutineContext().isActive) {
            (opened as? Outcome.Success)?.value?.release()
            throw CancellationException("voice note no longer wanted")
        }
        return opened
    }

    private fun prepare(source: MediaDataSource, events: VoiceTrackEvents): Outcome<VoiceTrack> {
        val player = MediaPlayer()
        val failed = try {
            player.setAudioAttributes(ATTRIBUTES)
            player.setDataSource(source)
            player.prepare()
            return Outcome.Success(PlatformVoiceTrack(context, player, events))
        } catch (error: IOException) {
            error
        } catch (error: IllegalStateException) {
            error
        } catch (error: IllegalArgumentException) {
            error
        }
        player.release()
        source.close()
        return failure(ErrorCode.MEDIA_DECODER_FAILURE, cause = failed)
    }

    private companion object {
        val ATTRIBUTES: AudioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
    }

    private class PlatformVoiceTrack(
        context: Context,
        private val player: MediaPlayer,
        private val events: VoiceTrackEvents,
    ) : VoiceTrack {
        private val audio = context.getSystemService(AudioManager::class.java)
        private var released = false
        private var speed = 1f
        private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
            .setAudioAttributes(ATTRIBUTES)
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    events.onInterrupted()
                }
            }
            .build()

        init {
            player.setOnCompletionListener { events.onEnded() }
            player.setOnErrorListener { _, _, _ ->
                events.onFailed()
                true
            }
        }

        override val durationMillis: Long
            get() = if (released) 0 else player.duration.toLong().coerceAtLeast(0)

        override val positionMillis: Long
            get() = if (released) 0 else player.currentPosition.toLong().coerceAtLeast(0)

        override fun play(speed: Float): Boolean {
            if (released) return false
            this.speed = speed
            if (audio?.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_FAILED) return false
            return try {
                player.start()
                applySpeed()
                true
            } catch (_: IllegalStateException) {
                false
            }
        }

        override fun pause() {
            if (released) return
            try {
                if (player.isPlaying) player.pause()
            } catch (_: IllegalStateException) {
                // An errored player cannot pause; it is released by the owner.
            }
            audio?.abandonAudioFocusRequest(focus)
        }

        override fun seekTo(millis: Long) {
            if (released) return
            try {
                player.seekTo(millis.coerceIn(0, Int.MAX_VALUE.toLong()).toInt())
            } catch (_: IllegalStateException) {
                // Not seekable in this state: the position stays.
            }
        }

        override fun setSpeed(speed: Float) {
            this.speed = speed
            // Setting playback parameters starts a paused player, so a paused track applies it at the next play.
            if (!released && player.isPlaying) applySpeed()
        }

        private fun applySpeed() {
            try {
                player.playbackParams = PlaybackParams().setSpeed(speed)
            } catch (_: IllegalArgumentException) {
                // A speed the device cannot play: it stays at the previous one.
            } catch (_: IllegalStateException) {
                // Not in a state that takes parameters.
            }
        }

        override fun release() {
            if (released) return
            released = true
            audio?.abandonAudioFocusRequest(focus)
            // Releasing the player closes the data source (the vault channel) with it.
            player.release()
        }
    }
}
