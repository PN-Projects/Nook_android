package nook.core.stickers.convert

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Build
import androidx.core.graphics.createBitmap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.stickers.StickerLimits
import nook.core.stickers.edit.StickerEdit
import nook.core.stickers.gif.GifAnimation
import nook.core.stickers.render.StickerFonts
import nook.core.stickers.render.StickerRenderer
import nook.core.stickers.webp.AnimationWriter
import nook.core.stickers.webp.WebPContainer
import nook.core.stickers.webp.WebPImage
import nook.core.stickers.webp.WebPInfo
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import javax.inject.Singleton

/** What a sticker is made from: a decoded picture, a GIF's bytes, or a blank canvas for text and drawings. */
sealed interface StickerInput {
    class Still(val bitmap: Bitmap) : StickerInput {
        override fun toString(): String = "Still(${bitmap.width}x${bitmap.height})"
    }

    class Gif(val animation: GifAnimation) : StickerInput {
        override fun toString(): String = "Gif($animation)"
    }

    data object Blank : StickerInput
}

/** A finished sticker: canonical bytes (in memory only), what they hold, and the tray thumbnail. */
class ConvertedSticker(val bytes: ByteArray, val info: WebPInfo, val thumbnail: ByteArray?) {
    override fun toString(): String = "ConvertedSticker(${bytes.size} bytes)"
}

/**
 * The conversion pipeline of STICKERS.md section 3, entirely in memory: no temporary file exists at any point
 * (acceptance test 2), and the platform's WebP encoder is the only codec (ADR-070). At most one conversion runs at a
 * time ([lock]) on the default dispatcher, and every frame checks for cancellation.
 *
 * - **Still:** render the edit at 512, try lossless, then a bounded quality search (at most six encodes); a canvas
 *   step down only if nothing fits the hard cap.
 * - **Animated (GIF):** the frame plan picks source frames (trim, speed, fps, mode); frames are decoded one at a time
 *   into one reused canvas, rendered, encoded and kept only as encoded WebP data, so decoded memory is O(1) in the
 *   frame count and encoded memory is bounded by the hard cap. At most five quality passes per canvas step
 *   (512, 384, 256); MEDIA_SIZE_LIMIT_EXCEEDED when even the smallest cannot fit, so the editor can suggest a
 *   shorter trim.
 */
@Singleton
class StickerConverter @Inject constructor(
    private val dispatchers: DispatcherProvider,
    private val fonts: StickerFonts,
) {
    private val lock = Mutex()

    /** A still sticker from a picture or a blank canvas. */
    suspend fun still(source: StickerInput, edit: StickerEdit): Outcome<ConvertedSticker> = convert { renderer ->
        val picture = (source as? StickerInput.Still)?.bitmap
        for (side in CANVAS_STEPS) {
            val frame = renderer.render(picture, edit, side)
            val fitted = fitStill(frame)
            if (fitted != null) return@convert finish(fitted, renderer.render(picture, edit, THUMB_SIDE))
        }
        failure(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED)
    }

    /** An animated sticker from a GIF, with [timeline] choosing frames, speed and play mode. */
    suspend fun animated(
        gif: GifAnimation,
        edit: StickerEdit,
        timeline: Timeline,
        progress: (Float) -> Unit = {},
    ): Outcome<ConvertedSticker> = convert { renderer ->
        val plan = FramePlan.of(IntArray(gif.frameCount, gif::delayMs), timeline)
            ?: return@convert failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT)
        val frame = createBitmap(gif.width, gif.height)
        try {
            for ((step, side) in CANVAS_STEPS.withIndex()) {
                val fitter = SizeFitter(
                    StickerLimits.ANIMATED_TARGET_BYTES,
                    StickerLimits.ANIMATED_CAP_BYTES,
                    ANIMATED_PASSES
                )
                val bytes = fitter.fit({ quality ->
                    progress(step.toFloat() / CANVAS_STEPS.size)
                    encodeAnimation(gif, plan, frame, renderer, edit, side, quality)
                }, { it.size })
                if (bytes != null) {
                    val first = gif.reader().next()
                    frame.setPixels(first, 0, gif.width, 0, 0, gif.width, gif.height)
                    return@convert finish(bytes, renderer.render(frame, edit, THUMB_SIDE))
                }
            }
            failure(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED)
        } finally {
            frame.recycle()
        }
    }

    /**
     * A sticker drawn by code (the built-in packs, ADR-070): [frames] frames of [frameMillis] each, [draw] called with
     * the canvas, its side in pixels and the phase in 0 until 1. One frame makes a still. Same limits and encoder as
     * every other sticker.
     */
    suspend fun drawn(frames: Int, frameMillis: Int, draw: (Canvas, Float, Float) -> Unit): Outcome<ConvertedSticker> =
        convert {
            if (frames !in 1..StickerLimits.MAX_FRAMES || frames * frameMillis > StickerLimits.MAX_DURATION_MS) {
                return@convert failure(ErrorCode.PROTOCOL_INVALID_FIELD)
            }
            for (side in CANVAS_STEPS) {
                val bitmap = createBitmap(side, side)
                try {
                    val bytes = if (frames == 1) {
                        paint(bitmap, draw, 0f)
                        fitStill(bitmap)
                    } else {
                        fitDrawn(bitmap, frames, frameMillis, draw)
                    }
                    if (bytes != null) {
                        val thumb = createBitmap(THUMB_SIDE, THUMB_SIDE)
                        try {
                            paint(thumb, draw, 0f)
                            return@convert finish(bytes, thumb)
                        } finally {
                            thumb.recycle()
                        }
                    }
                } finally {
                    bitmap.recycle()
                }
            }
            failure(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED)
        }

    private suspend fun fitDrawn(
        bitmap: Bitmap,
        frames: Int,
        frameMillis: Int,
        draw: (Canvas, Float, Float) -> Unit,
    ): ByteArray? {
        val fitter = SizeFitter(StickerLimits.ANIMATED_TARGET_BYTES, StickerLimits.ANIMATED_CAP_BYTES, ANIMATED_PASSES)
        return fitter.fit({ quality ->
            val writer = AnimationWriter(bitmap.width, bitmap.height, StickerLimits.ANIMATED_CAP_BYTES)
            var fits = true
            for (frame in 0 until frames) {
                currentCoroutineContext().ensureActive()
                paint(bitmap, draw, frame.toFloat() / frames)
                val image = encode(bitmap, quality)
                if (image == null || !writer.add(image, frameMillis)) {
                    fits = false
                    break
                }
            }
            if (fits) writer.finish() else null
        }, { it.size })
    }

    private fun paint(bitmap: Bitmap, draw: (Canvas, Float, Float) -> Unit, phase: Float) {
        bitmap.eraseColor(Color.TRANSPARENT)
        draw(Canvas(bitmap), bitmap.width.toFloat(), phase)
    }

    /**
     * A size estimate for the editor's chip: up to three frames encoded at the first quality, scaled to the plan's
     * length. O(1) frames whatever the GIF; never a promise (the real conversion decides).
     */
    suspend fun estimate(gif: GifAnimation, edit: StickerEdit, timeline: Timeline): Outcome<Int> = convert { renderer ->
        val plan = FramePlan.of(IntArray(gif.frameCount, gif::delayMs), timeline)
            ?: return@convert failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT)
        val samples = sampleIndexes(plan.keep)
        val frame = createBitmap(gif.width, gif.height)
        try {
            val reader = gif.reader()
            var total = 0L
            for (index in 0..samples.last()) {
                currentCoroutineContext().ensureActive()
                val pixels = reader.next()
                if (index !in samples) continue
                frame.setPixels(pixels, 0, gif.width, 0, 0, gif.width, gif.height)
                val encoded = encode(renderer.render(frame, edit, CANVAS_STEPS.first()), SizeFitter.FIRST_QUALITY)
                total += encoded?.chunkBytes ?: 0
            }
            val estimate = total / samples.size * plan.frameCount + ANIMATION_OVERHEAD
            Outcome.Success(estimate.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        } finally {
            frame.recycle()
        }
    }

    private suspend fun <T> convert(block: suspend (StickerRenderer) -> Outcome<T>): Outcome<T> =
        lock.withLock {
            withContext(dispatchers.default) {
                val renderer = StickerRenderer(fonts::typeface)
                try {
                    block(renderer)
                } catch (error: OutOfMemoryError) {
                    // A source too large for this phone's memory: refused, never a crash.
                    failure(ErrorCode.MEDIA_SIZE_LIMIT_EXCEEDED, cause = error)
                } finally {
                    renderer.release()
                }
            }
        }

    /** Lossless first (crisp art and text, often small); then lossy, fitted under the target, or the smallest. */
    private suspend fun fitStill(frame: Bitmap): ByteArray? {
        val lossless = encode(frame, LOSSLESS)?.let(WebPContainer::still)
        if (lossless != null && lossless.size <= StickerLimits.STATIC_TARGET_BYTES) return lossless
        val fitter = SizeFitter(StickerLimits.STATIC_TARGET_BYTES, StickerLimits.STATIC_CAP_BYTES, STILL_PASSES)
        val lossy = fitter.fit({ quality -> encode(frame, quality)?.let(WebPContainer::still) }, { it.size })
        return listOfNotNull(
            lossy,
            lossless?.takeIf { it.size <= StickerLimits.STATIC_CAP_BYTES }
        ).minByOrNull { it.size }
    }

    /** One pass at one quality and canvas size; null as soon as the writer passes the cap. */
    @Suppress("LongParameterList")
    private suspend fun encodeAnimation(
        gif: GifAnimation,
        plan: FramePlan,
        frame: Bitmap,
        renderer: StickerRenderer,
        edit: StickerEdit,
        side: Int,
        quality: Int,
    ): ByteArray? {
        val encoded = arrayOfNulls<WebPImage>(plan.keep.size)
        var budget = 0L
        val reader = gif.reader()
        var source = 0
        for ((slot, wanted) in plan.keep.withIndex()) {
            var pixels: IntArray? = null
            while (source <= wanted) {
                currentCoroutineContext().ensureActive()
                pixels = reader.next()
                source++
            }
            frame.setPixels(checkNotNull(pixels), 0, gif.width, 0, 0, gif.width, gif.height)
            val image = encode(renderer.render(frame, edit, side), quality) ?: return null
            budget += image.chunkBytes
            if (budget > StickerLimits.ANIMATED_CAP_BYTES) return null
            encoded[slot] = image
        }
        val writer = AnimationWriter(side, side, StickerLimits.ANIMATED_CAP_BYTES)
        for (shown in plan.sequence) {
            if (!writer.add(checkNotNull(encoded[shown.keepIndex]), shown.durationMs)) return null
        }
        return writer.finish()
    }

    private fun finish(bytes: ByteArray, thumbFrame: Bitmap): Outcome<ConvertedSticker> =
        when (val checked = WebPContainer.inspect(bytes)) {
            is Outcome.Failure -> checked
            is Outcome.Success -> Outcome.Success(ConvertedSticker(bytes, checked.value, thumbnail(thumbFrame)))
        }

    /** The tray's small preview, kept in the encrypted database (never a file): the first quality under 16 KiB. */
    private fun thumbnail(frame: Bitmap): ByteArray? = THUMB_QUALITIES.asSequence().mapNotNull { quality ->
        encode(frame, quality)?.let(WebPContainer::still)?.takeIf { it.size <= StickerLimits.MAX_THUMBNAIL_BYTES }
    }.firstOrNull()

    /** The platform encoder's output, reduced to its image chunks (no metadata can survive, ADR-070). */
    private fun encode(frame: Bitmap, quality: Int): WebPImage? {
        val out = ByteArrayOutputStream(ENCODE_BUFFER)
        val ok = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val lossless = quality == LOSSLESS
            val format = if (lossless) Bitmap.CompressFormat.WEBP_LOSSLESS else Bitmap.CompressFormat.WEBP_LOSSY
            frame.compress(format, if (lossless) LOSSLESS_EFFORT else quality, out)
        } else {
            // Before Android 11 the one WebP format is lossy (quality 100 is lossless from Android 10 on).
            @Suppress("DEPRECATION")
            frame.compress(Bitmap.CompressFormat.WEBP, if (quality == LOSSLESS) LEGACY_LOSSLESS else quality, out)
        }
        if (!ok) return null
        return (WebPContainer.image(out.toByteArray()) as? Outcome.Success)?.value
    }

    private fun sampleIndexes(keep: IntArray): List<Int> =
        listOf(keep.first(), keep[keep.size / 2], keep.last()).distinct().sorted()

    private companion object {
        val CANVAS_STEPS = intArrayOf(StickerLimits.CANVAS, 384, 256)
        val THUMB_QUALITIES = intArrayOf(75, 55, 35)
        const val THUMB_SIDE = StickerLimits.THUMBNAIL_SIZE
        const val LOSSLESS = -1
        const val LOSSLESS_EFFORT = 80
        const val LEGACY_LOSSLESS = 100
        const val STILL_PASSES = 6
        const val ANIMATED_PASSES = 5
        const val ANIMATION_OVERHEAD = 64L
        const val ENCODE_BUFFER = 64 * 1024
    }
}
