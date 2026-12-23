package nook.core.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.os.Build
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.scale
import nook.core.common.result.Outcome
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.theme.Nook

/**
 * The offer's tiny thumbnail, always heavily blurred (FR-MEDIA-3, FR-MEDIA-6): 32 pixels stretched and, from
 * Android 12, blurred again. With no thumbnail (view-once, voice notes, files) a plain tile shows [label].
 */
@Composable
fun BlurredPreview(thumbnail: ByteArray?, label: String, modifier: Modifier = Modifier) {
    val bitmap = remember(thumbnail) { thumbnail?.let(::tinyThumbnail) }
    Box(
        modifier.background(Nook.colors.surfaceRaised, Nook.shapes.card),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                filterQuality = FilterQuality.Low,
                modifier = Modifier
                    .fillMaxSize()
                    .then(if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Modifier.blur(BLUR) else Modifier),
            )
        }
        Text(label, style = Nook.type.label, color = Nook.colors.textPrimary, modifier = Modifier.padding(8.dp))
    }
}

/**
 * The partner's thumbnail decoded safely (security review M3): its header is read first and anything larger than
 * [MAX_THUMB_SIDE] a side is refused, so a forged size can never ask for a huge bitmap; whatever is decoded is then
 * scaled to at most [THUMB_SIDE] pixels, so it is never sharper than the blur assumes, on any Android version.
 */
internal fun tinyThumbnail(bytes: ByteArray): Bitmap? {
    if (bytes.isEmpty()) return null
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    val width = bounds.outWidth
    val height = bounds.outHeight
    if (width !in 1..MAX_THUMB_SIDE || height !in 1..MAX_THUMB_SIDE) return null
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
    if (maxOf(width, height) <= THUMB_SIDE) return decoded
    val scale = THUMB_SIDE.toFloat() / maxOf(width, height)
    val small = decoded.scale(maxOf(1, (width * scale).toInt()), maxOf(1, (height * scale).toInt()))
    if (small !== decoded) decoded.recycle()
    return small
}

private const val MAX_THUMB_SIDE = 64
private const val THUMB_SIDE = 32

/**
 * A vault photo, decrypted into memory only while shown; the bitmap is dropped when it leaves the screen (acceptance
 * test 4: no memory cache outlives the view).
 */
@Composable
fun VaultImage(media: VaultMedia, ref: VaultRef, failedText: String, modifier: Modifier = Modifier) {
    var bitmap by remember(ref) { mutableStateOf<Bitmap?>(null) }
    var failed by remember(ref) { mutableStateOf(false) }
    LaunchedEffect(ref) {
        when (val loaded = media.image(ref, VIEW_SIDE)) {
            is Outcome.Success -> bitmap = loaded.value
            is Outcome.Failure -> failed = true
        }
    }
    DisposableEffect(ref) {
        onDispose {
            bitmap?.recycle()
            bitmap = null
        }
    }
    Box(modifier, contentAlignment = Alignment.Center) {
        val shown = bitmap
        when {
            shown != null && !shown.isRecycled -> Image(
                bitmap = shown.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
            failed -> Text(failedText, style = Nook.type.body, color = Nook.colors.textSecondary)
            else -> CircularProgressIndicator(color = Nook.colors.us)
        }
    }
}

/**
 * Video or a voice note from the vault through the platform player (FR-MEDIA-4): it reads the vault's decrypting
 * channel, never a file path. Released when it leaves the screen.
 */
@Composable
fun VaultPlayer(
    media: VaultMedia,
    ref: VaultRef,
    video: Boolean,
    playText: String,
    pauseText: String,
    failedText: String,
    modifier: Modifier = Modifier,
) {
    var player by remember(ref) { mutableStateOf<MediaPlayer?>(null) }
    var playing by remember(ref) { mutableStateOf(false) }
    var failed by remember(ref) { mutableStateOf(false) }
    var aspect by remember(ref) { mutableStateOf(DEFAULT_ASPECT) }
    LaunchedEffect(ref) {
        when (val source = media.playback(ref)) {
            is Outcome.Failure -> failed = true
            is Outcome.Success -> try {
                player = MediaPlayer().apply {
                    setDataSource(source.value)
                    setOnCompletionListener { playing = false }
                    setOnErrorListener { _, _, _ ->
                        failed = true
                        playing = false
                        true
                    }
                    setOnVideoSizeChangedListener { _, width, height ->
                        if (width > 0 && height > 0) aspect = width.toFloat() / height
                    }
                    prepare()
                }
            } catch (_: Exception) {
                source.value.close()
                failed = true
            }
        }
    }
    DisposableEffect(ref) {
        onDispose {
            player?.release()
            player = null
        }
    }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        val current = player
        if (video && current != null) {
            AndroidView(
                factory = { context ->
                    SurfaceView(context).apply {
                        holder.addCallback(
                            object : SurfaceHolder.Callback {
                                override fun surfaceCreated(holder: SurfaceHolder) = current.setDisplay(holder)

                                override fun surfaceChanged(holder: SurfaceHolder, f: Int, w: Int, h: Int) = Unit

                                override fun surfaceDestroyed(holder: SurfaceHolder) = current.setDisplay(null)
                            },
                        )
                    }
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(aspect),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            when {
                failed -> Text(failedText, style = Nook.type.body, color = Nook.colors.textSecondary)
                current == null -> CircularProgressIndicator(color = Nook.colors.us)
                else -> NookQuietButton(
                    text = if (playing) pauseText else playText,
                    onClick = {
                        if (playing) current.pause() else current.start()
                        playing = !playing
                    },
                )
            }
        }
    }
}

private val BLUR = 24.dp
private const val VIEW_SIDE = 2048
private const val DEFAULT_ASPECT = 16f / 9f
