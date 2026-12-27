package nook.feature.intimacy.gallery

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.graphics.PointF
import android.media.FaceDetector
import android.net.Uri
import androidx.core.graphics.scale
import androidx.exifinterface.media.ExifInterface
import nook.feature.intimacy.wire.GalleryWire
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/**
 * Turning a photo into what the Just us gallery keeps (ADR-121 item 2), on this phone and in memory only:
 * - decoded through the picker's stream or the in-app camera's bytes (never copied to a file or a cache), sampled so
 *   the longer side is at most [MAX_SIDE], and turned upright;
 * - edited on its pixels ([hide], [findFaces]);
 * - re-encoded as a new JPEG ([encode]): written from pixels, it carries no metadata at all (no location, device,
 *   times or embedded thumbnail), and [PhotoClean] checks that again before it is kept.
 *
 * Android-only (Bitmap); the pixel rules it applies ([Mosaic], [FaceBox]) are pure and tested on the JVM.
 */
internal object PhotoPrep {
    const val MAX_SIDE = 1600
    private const val DETECT_SIDE = 800
    private const val MAX_FACES = 8
    private const val MIN_CONFIDENCE = 0.3f
    private val QUALITIES = intArrayOf(85, 72, 60)
    private const val SHRINK = 0.75f
    private const val SHRINKS = 3
    private const val FULL_TURN = 360

    /** A picked photo, upright; null when it cannot be read as an image. */
    fun fromUri(resolver: ContentResolver, uri: Uri): Bitmap? = try {
        val rotation = resolver.openInputStream(uri)?.use(::rotationOf) ?: 0
        decode({ resolver.openInputStream(uri) ?: throw IOException("no stream") }, rotation)
    } catch (_: IOException) {
        null
    } catch (_: SecurityException) {
        null
    }

    /** A photo from the in-app camera (JPEG in memory with its rotation); null when it cannot be read. */
    fun fromJpeg(jpeg: ByteArray, rotationDegrees: Int): Bitmap? = try {
        decode({ ByteArrayInputStream(jpeg) }, rotationDegrees)
    } catch (_: IOException) {
        null
    }

    /**
     * A new JPEG of [bitmap] within [GalleryWire.MAX_PHOTO_BYTES]: lower quality first, then
     * smaller, a bounded number of tries. Null when it does not fit.
     */
    fun encode(bitmap: Bitmap): ByteArray? {
        var current = bitmap
        try {
            repeat(SHRINKS + 1) { attempt ->
                if (attempt > 0) current = scaled(current, SHRINK, recycleSource = current !== bitmap)
                for (quality in QUALITIES) {
                    val out = ByteArrayOutputStream()
                    if (!current.compress(Bitmap.CompressFormat.JPEG, quality, out)) return null
                    val bytes = out.toByteArray()
                    if (bytes.size <= GalleryWire.MAX_PHOTO_BYTES) return bytes
                    bytes.fill(0)
                }
            }
            return null
        } finally {
            if (current !== bitmap) current.recycle()
        }
    }

    /**
     * Faces Android's own on-device detector finds (android.media.FaceDetector: part of the platform, no model
     * download, no network). It finds faces turned towards the camera; the page asks the person to check the photo
     * and use the brush for anything it missed. Runs on a copy at most [DETECT_SIDE] wide. O(pixels).
     */
    fun findFaces(bitmap: Bitmap): List<Region> {
        val scale = minOf(1f, DETECT_SIDE.toFloat() / bitmap.width)
        // The detector needs RGB_565 and an even width.
        val width = ((bitmap.width * scale).toInt() / 2 * 2).coerceAtLeast(2)
        val height = (bitmap.height * scale).toInt().coerceAtLeast(1)
        val small = bitmap.scale(width, height)
        val rgb = small.copy(Bitmap.Config.RGB_565, false)
        if (small !== bitmap) small.recycle()
        if (rgb == null) return emptyList()
        return try {
            val faces = arrayOfNulls<FaceDetector.Face>(MAX_FACES)
            val found = FaceDetector(width, height, MAX_FACES).findFaces(rgb, faces)
            val point = PointF()
            faces.take(found).filterNotNull().filter { it.confidence() >= MIN_CONFIDENCE }.map { face ->
                face.getMidPoint(point)
                val ratio = width.toFloat() / bitmap.width
                FaceBox.around(point.x, point.y, face.eyesDistance(), ratio, bitmap.width, bitmap.height)
            }
        } finally {
            rgb.recycle()
        }
    }

    /** Hides [region] of a mutable [bitmap] in place. O(region area). */
    fun hide(bitmap: Bitmap, region: Region, style: HideStyle, coverColor: Int) {
        val area = region.clamp(bitmap.width, bitmap.height)
        if (area.empty) return
        val pixels = IntArray(area.width * area.height)
        bitmap.getPixels(pixels, 0, area.width, area.left, area.top, area.width, area.height)
        Mosaic.hide(pixels, area.width, area.height, Region(0, 0, area.width, area.height), style, coverColor)
        bitmap.setPixels(pixels, 0, area.width, area.left, area.top, area.width, area.height)
    }

    private fun rotationOf(input: InputStream): Int = try {
        ExifInterface(input).rotationDegrees
    } catch (_: IOException) {
        0
    }

    /** Two passes: bounds, then a power-of-two sample; then exact scaling and rotation into a mutable copy. */
    private fun decode(open: () -> InputStream, rotation: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, bounds) }
        val longest = maxOf(bounds.outWidth, bounds.outHeight)
        if (longest <= 0) return null
        var sample = 1
        while (longest / (sample * 2) >= MAX_SIDE) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = open().use { BitmapFactory.decodeStream(it, null, options) } ?: return null
        val scale = minOf(1f, MAX_SIDE.toFloat() / maxOf(decoded.width, decoded.height))
        val matrix = Matrix().apply {
            postScale(scale, scale)
            if (rotation % FULL_TURN != 0) postRotate(rotation.toFloat())
        }
        val upright = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        val mutable = if (upright.isMutable) upright else upright.copy(Bitmap.Config.ARGB_8888, true)
        if (upright !== decoded) decoded.recycle()
        if (mutable !== upright) upright.recycle()
        return mutable
    }

    private fun scaled(source: Bitmap, factor: Float, recycleSource: Boolean): Bitmap {
        val next = source.scale(
            (source.width * factor).toInt().coerceAtLeast(1),
            (source.height * factor).toInt().coerceAtLeast(1),
        )
        if (recycleSource && next !== source) source.recycle()
        return next
    }
}
