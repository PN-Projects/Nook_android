package nook.feature.watch.listen

import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.SimpleBasePlayer
import androidx.media3.common.util.BitmapLoader
import androidx.media3.common.util.UnstableApi
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import nook.core.protocol.watch.ListenStep

/** What the system's media controls are fed from while a playlist runs: never a file name (ADR-118). */
data class ListenSnapshot(
    val playing: Boolean = false,
    val positionMillis: Long = 0,
    val durationMillis: Long = 0,
)

/** Where a control from outside Nook (a headset button, the lock screen, a watch) goes: the shared timeline. */
interface ListenControls {
    fun play()

    fun pause()

    fun seekTo(positionMillis: Long)

    fun skip(step: ListenStep)
}

/** What the media session publishes for one [ListenSnapshot] (ADR-118, security review L). */
data class ListenPublished(
    /** The neutral "Listening together", or the discreet-mode title. Never a file name. */
    val title: String,
    /** Rounded up to [ListenPublication.DURATION_STEP_MILLIS]; null when not known yet. */
    val durationMillis: Long?,
    val positionMillis: Long,
    val playing: Boolean,
)

/**
 * What any reader of the media session learns (ADR-118, security review L): the neutral title (the discreet title
 * under discreet mode, ADR-098), whether it plays, the position, and the duration only rounded up to 10 seconds (an
 * exact duration in milliseconds can identify a song). The playlist is always published as three placeholder items
 * with the current one in the middle, so next and previous work from outside while neither the playlist's length nor
 * the track's place in it is exposed. Pure, O(1).
 */
object ListenPublication {
    const val ITEMS = 3
    const val CURRENT = 1
    const val DURATION_STEP_MILLIS = 10_000L

    fun of(snapshot: ListenSnapshot, discreet: Boolean, title: String, discreetTitle: String): ListenPublished {
        val duration = coarse(snapshot.durationMillis)
        val position = snapshot.positionMillis.coerceAtLeast(0)
        return ListenPublished(
            title = if (discreet) discreetTitle else title,
            durationMillis = duration,
            positionMillis = duration?.let { position.coerceAtMost(it) } ?: position,
            playing = snapshot.playing,
        )
    }

    /** [millis] rounded up to the next [DURATION_STEP_MILLIS], so a position never passes it; null when unknown. */
    fun coarse(millis: Long): Long? {
        if (millis <= 0) return null
        val steps = (millis - 1) / DURATION_STEP_MILLIS + 1
        return steps * DURATION_STEP_MILLIS
    }
}

/**
 * The player the MediaSession publishes (ADR-118). It is not the ExoPlayer: it reflects [ListenSnapshot] and turns
 * every command into a shared one through [controls], so a headset's Play never starts one phone alone. What it
 * publishes is [ListenPublication]'s: one neutral [title] (or [discreetTitle] while [discreet]), no artist, no
 * artwork, no ID3 tag, a coarse duration and a fixed window of three placeholder items. Any controller that obtains
 * the session's token (the system UI, a Bluetooth or car display, a notification-listener app) can read that much and
 * nothing more. Main looper. O(1) per state read.
 */
@OptIn(UnstableApi::class)
internal class ListenSessionPlayer(
    private val controls: ListenControls,
    private val title: String,
    private val discreetTitle: String,
    private var discreet: Boolean,
) : SimpleBasePlayer(Looper.getMainLooper()) {
    private var snapshot = ListenSnapshot()

    fun update(next: ListenSnapshot) {
        if (next == snapshot) return
        snapshot = next
        invalidateState()
    }

    /** Discreet mode changed (ADR-098 item 7): the published title follows it at once. */
    fun discreet(on: Boolean) {
        if (on == discreet) return
        discreet = on
        invalidateState()
    }

    override fun getState(): State {
        val shown = ListenPublication.of(snapshot, discreet, title, discreetTitle)
        val metadata = MediaMetadata.Builder().setTitle(shown.title).setDisplayTitle(shown.title).build()
        val items = List(ListenPublication.ITEMS) { index ->
            MediaItemData.Builder(index)
                .setMediaMetadata(metadata)
                .setDurationUs(
                    if (index == ListenPublication.CURRENT) {
                        shown.durationMillis?.let { it * US } ?: C.TIME_UNSET
                    } else {
                        C.TIME_UNSET
                    },
                )
                .build()
        }
        return State.Builder()
            .setAvailableCommands(COMMANDS)
            .setPlayWhenReady(shown.playing, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
            .setPlaybackState(Player.STATE_READY)
            .setPlaylist(items)
            .setCurrentMediaItemIndex(ListenPublication.CURRENT)
            .setContentPositionMs(shown.positionMillis)
            .build()
    }

    override fun handleSetPlayWhenReady(playWhenReady: Boolean): ListenableFuture<*> {
        if (playWhenReady) controls.play() else controls.pause()
        return Futures.immediateVoidFuture()
    }

    override fun handleSeek(mediaItemIndex: Int, positionMs: Long, seekCommand: Int): ListenableFuture<*> {
        when {
            mediaItemIndex > ListenPublication.CURRENT -> controls.skip(ListenStep.Next)
            mediaItemIndex in 0 until ListenPublication.CURRENT -> controls.skip(ListenStep.Previous)
            positionMs != C.TIME_UNSET -> controls.seekTo(positionMs.coerceAtLeast(0))
        }
        return Futures.immediateVoidFuture()
    }

    private companion object {
        const val US = 1_000L
        val COMMANDS: Player.Commands = Player.Commands.Builder().addAll(
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_TIMELINE,
            Player.COMMAND_GET_METADATA,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_MEDIA_ITEM,
        ).build()
    }
}

/**
 * The media session's bitmap loader (ADR-118): it refuses every image, so no artwork is decoded and no URL is ever
 * fetched (Media3's default loader can open an HTTP connection for an artwork URI). Nook publishes none anyway.
 */
@OptIn(UnstableApi::class)
internal object NoArtwork : BitmapLoader {
    override fun supportsMimeType(mimeType: String): Boolean = false

    override fun decodeBitmap(data: ByteArray): ListenableFuture<Bitmap> =
        Futures.immediateFailedFuture(UnsupportedOperationException("no artwork"))

    override fun loadBitmap(uri: Uri): ListenableFuture<Bitmap> =
        Futures.immediateFailedFuture(UnsupportedOperationException("no artwork"))
}
