package nook.core.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.os.Build
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.scale
import nook.core.common.result.Outcome
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.theme.Nook

/**
 * The offer's tiny thumbnail, always heavily blurred (FR-MEDIA-3, FR-MEDIA-6): 32 pixels stretched and, from
 * Android 12, blurred again. With no thumbnail (view-once, voice notes, files) a plain tile shows [label].
 * ADR-111: decoded once per thumbnail while the screen's [LocalThumbnailMemory] keeps it, not on every scroll back.
 */
@Composable
fun BlurredPreview(thumbnail: ByteArray?, label: String, modifier: Modifier = Modifier) {
    val memory = LocalThumbnailMemory.current
    val bitmap = remember(thumbnail, memory) {
        thumbnail?.let { bytes -> if (memory != null) memory.bitmap(bytes) else tinyThumbnail(bytes) }
    }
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
fun VaultImage(
    media: VaultMedia,
    ref: VaultRef,
    failedText: String,
    modifier: Modifier = Modifier,
    zoomable: Boolean = false,
) {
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
                modifier = Modifier.fillMaxSize().then(if (zoomable) Modifier.zoomable(ref) else Modifier),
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

/**
 * Pinch to zoom (1x to [MAX_ZOOM]), pan within the picture's bounds while zoomed, and a double tap that toggles
 * [DOUBLE_TAP_ZOOM] at the tapped point. At 1x a one-finger drag is left to the screen around it (a swipe down closes
 * the viewer), so only pinches and zoomed pans are taken. O(1) per pointer event.
 */
@Composable
private fun Modifier.zoomable(key: Any): Modifier {
    var scale by remember(key) { mutableFloatStateOf(1f) }
    var offset by remember(key) { mutableStateOf(Offset.Zero) }
    var size by remember(key) { mutableStateOf(IntSize.Zero) }

    // The furthest the picture may move at [zoom] without showing past its own edge.
    fun bounded(next: Offset, zoom: Float): Offset {
        val maxX = size.width * (zoom - 1f) / 2f
        val maxY = size.height * (zoom - 1f) / 2f
        return Offset(next.x.coerceIn(-maxX, maxX), next.y.coerceIn(-maxY, maxY))
    }
    return this
        .onSizeChanged { size = it }
        .graphicsLayer {
            scaleX = scale
            scaleY = scale
            translationX = offset.x
            translationY = offset.y
        }
        .pointerInput(key) {
            detectTapGestures(
                onDoubleTap = { tap ->
                    if (scale > 1f) {
                        scale = 1f
                        offset = Offset.Zero
                    } else {
                        // Keep the tapped point under the finger.
                        val centre = Offset(size.width / 2f, size.height / 2f)
                        scale = DOUBLE_TAP_ZOOM
                        offset = bounded((centre - tap) * (DOUBLE_TAP_ZOOM - 1f), DOUBLE_TAP_ZOOM)
                    }
                },
            )
        }
        .pointerInput(key) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false)
                do {
                    val event = awaitPointerEvent()
                    val fingers = event.changes.count { it.pressed }
                    if (fingers > 1 || scale > 1f) {
                        val zoom = (scale * event.calculateZoom()).coerceIn(1f, MAX_ZOOM)
                        offset = if (zoom == 1f) Offset.Zero else bounded(offset + event.calculatePan(), zoom)
                        scale = zoom
                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                    }
                } while (event.changes.any { it.pressed })
            }
        }
}

private const val MAX_ZOOM = 5f
private const val DOUBLE_TAP_ZOOM = 2.5f
