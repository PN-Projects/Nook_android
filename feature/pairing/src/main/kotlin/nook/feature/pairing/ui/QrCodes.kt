package nook.feature.pairing.ui

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.EncodeHintType
import com.google.zxing.LuminanceSource
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.WriterException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/** A QR code as a square grid of modules, row-major; true is a dark module. */
class QrModules(val size: Int, private val dark: BooleanArray) {
    operator fun get(x: Int, y: Int): Boolean = dark[y * size + x]
}

/**
 * QR handling for pairing (ADR-046 item 2), with ZXing core. Neither direction writes anything to disk: the picked
 * image is decoded in memory, its pixels are dropped as soon as the text is read, and nothing is cached.
 */
object QrCodes {
    /** The longer side an imported image is subsampled to before its pixels are read. */
    const val MAX_DECODE_SIDE = 1_600

    /** Larger declared dimensions are refused before any pixel is allocated. */
    const val MAX_SOURCE_SIDE = 16_384

    const val DECODE_TIMEOUT_MILLIS = 5_000L

    /**
     * The invitation text is upper-case base32 plus "NOOK1:", which is all QR alphanumeric mode, so the code stays
     * small. Medium error correction survives a photo of a screen. O(n) in the module count; null only when the text
     * does not fit a QR code at all.
     */
    fun encode(text: String): QrModules? {
        val matrix = try {
            QRCodeWriter().encode(
                text,
                BarcodeFormat.QR_CODE,
                0,
                0,
                mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M, EncodeHintType.MARGIN to 0),
            )
        } catch (_: WriterException) {
            return null
        } catch (_: IllegalArgumentException) {
            return null
        }
        val size = matrix.width
        val dark = BooleanArray(size * size) { index -> matrix[index % size, index / size] }
        return QrModules(size, dark)
    }

    /**
     * Reads the text of the QR code in the picked image. Bounded: dimensions are checked first, the image is
     * subsampled to at most [MAX_DECODE_SIDE] on its longer side (at most about 10 MB of pixels), and decoding runs
     * on [dispatcher] under [DECODE_TIMEOUT_MILLIS]. Errors: SIGNALING_INVITATION_INVALID when there is no readable
     * QR code, MEDIA_FILE_UNAVAILABLE when the image cannot be opened, MEDIA_UNSUPPORTED_FORMAT when it is not an
     * image within bounds, PLATFORM_RESOURCE_EXHAUSTED when decoding takes too long.
     */
    suspend fun decode(resolver: ContentResolver, uri: Uri, dispatcher: CoroutineDispatcher): Outcome<String> {
        // BitmapFactory and ZXing ignore interruption, so a timed-out decode keeps running to its bounded end. At most
        // one runs at a time: a new import is refused while an earlier one is still working.
        if (!decoding.compareAndSet(false, true)) return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        val work = CoroutineScope(dispatcher).async {
            try {
                decodeBlocking(resolver, uri)
            } finally {
                decoding.set(false)
            }
        }
        return withTimeoutOrNull(DECODE_TIMEOUT_MILLIS) { work.await() }
            ?: failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
    }

    private val decoding = AtomicBoolean(false)

    private fun decodeBlocking(resolver: ContentResolver, uri: Uri): Outcome<String> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        when (val read = readImage(resolver, uri, bounds)) {
            is Outcome.Failure -> return read
            is Outcome.Success -> Unit
        }
        if (!withinSide(bounds.outWidth, bounds.outHeight, MAX_SOURCE_SIDE)) {
            return failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT)
        }
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSizeFor(bounds.outWidth, bounds.outHeight)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = when (val read = readImage(resolver, uri, options)) {
            is Outcome.Failure -> return read
            is Outcome.Success -> read.value ?: return failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT)
        }
        val width = bitmap.width
        val height = bitmap.height
        val pixels = try {
            pixelsOf(bitmap)
        } finally {
            bitmap.recycle()
        } ?: return failure(ErrorCode.MEDIA_UNSUPPORTED_FORMAT)
        return try {
            readPixels(width, height, pixels)
        } finally {
            pixels.fill(0)
        }
    }

    /** Opens [uri] and decodes it with [options]; the bitmap is null for a bounds-only pass or an unreadable image. */
    private fun readImage(resolver: ContentResolver, uri: Uri, options: BitmapFactory.Options): Outcome<Bitmap?> =
        try {
            resolver.openInputStream(uri)?.use { Outcome.Success(BitmapFactory.decodeStream(it, null, options)) }
                ?: failure(ErrorCode.MEDIA_FILE_UNAVAILABLE)
        } catch (_: IOException) {
            failure(ErrorCode.MEDIA_FILE_UNAVAILABLE)
        } catch (_: SecurityException) {
            failure(ErrorCode.MEDIA_FILE_UNAVAILABLE)
        }

    private fun pixelsOf(bitmap: Bitmap): IntArray? {
        val w = bitmap.width
        val h = bitmap.height
        // The decoder may round the sampled size; anything over the bound is refused rather than allocated.
        if (!withinSide(w, h, MAX_DECODE_SIDE * 2)) return null
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        return pixels
    }

    private fun withinSide(width: Int, height: Int, limit: Int): Boolean = width in 1..limit && height in 1..limit

    /** Reads a QR code from ARGB [pixels], trying the inverted image as well. Pure JVM, so it is unit-tested. */
    internal fun readPixels(width: Int, height: Int, pixels: IntArray): Outcome<String> {
        val source: LuminanceSource = RGBLuminanceSource(width, height, pixels)
        val hints = mapOf(
            DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
            DecodeHintType.TRY_HARDER to true,
        )
        val reader = QRCodeReader()
        for (candidate in listOf(source, source.invert())) {
            try {
                return Outcome.Success(reader.decode(BinaryBitmap(HybridBinarizer(candidate)), hints).text)
            } catch (_: ReaderException) {
                reader.reset()
            }
        }
        return failure(ErrorCode.SIGNALING_INVITATION_INVALID)
    }

    /** Smallest power of two that brings the longer side to at most [MAX_DECODE_SIDE]. O(log n). */
    internal fun sampleSizeFor(width: Int, height: Int): Int {
        var sample = 1
        var longer = maxOf(width, height)
        while (longer > MAX_DECODE_SIDE) {
            sample *= 2
            longer /= 2
        }
        return sample
    }
}
