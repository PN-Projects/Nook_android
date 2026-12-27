package nook.core.rtc.webrtc

import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import nook.core.common.result.Outcome
import org.webrtc.VideoFrame
import java.io.OutputStream
import java.nio.ByteBuffer

/**
 * One still of this phone's own camera (ADR-119): JPEG bytes as the platform encoder wrote them (no metadata: a
 * YUV-to-JPEG encode writes none) and the rotation the frame asked for. The holder must [wipe] it once handed on.
 */
class LocalStill(jpeg: ByteArray, val rotationDegrees: Int) {
    private val bytes: ByteArray = jpeg

    /** The live array, not a copy: the consumer takes it over and [wipe] zeroes it. */
    val jpeg: ByteArray get() = bytes

    fun wipe() = bytes.fill(0)

    override fun toString(): String = "LocalStill(size=${bytes.size})"
}

/**
 * Takes one frame of this phone's own camera, from the same sink that feeds the self view: never a frame of the
 * partner's decoded video, which this interface has no way to reach (ADR-119, COUPLE_FEATURES.md H1).
 */
interface LocalStillSource {
    /**
     * The next local camera frame as a JPEG, or a typed failure: MEDIA_FILE_UNAVAILABLE when no frame arrives within
     * [timeoutMillis] (no call, camera off), PEER_CLOSED when another capture is already waiting,
     * MEDIA_DECODER_FAILURE when the frame cannot be read or encoded. Bounded: one frame, at most
     * [Nv21.MAX_PIXELS] pixels.
     */
    suspend fun captureLocalStill(timeoutMillis: Long): Outcome<LocalStill>
}

/** A frame packed as NV21, ready for the platform's JPEG encoder; zeroed once encoded. */
internal class Nv21Frame(val bytes: ByteArray, val width: Int, val height: Int, val rotation: Int) {
    fun wipe() = bytes.fill(0)
}

/**
 * I420 to NV21 (ADR-119). Pure and bounded: a frame of more than [MAX_PIXELS] pixels or a width or height under 2 is
 * refused (null), the size is cropped down to even numbers, and every read is checked against its plane's limit, so
 * a short plane is a refusal, never an exception. O(width x height) time; one allocation of 1.5 x width x height.
 */
internal object Nv21 {
    /** 4096 x 4096: above any phone camera's call resolution (CALL_QUALITY.md tops out at 1080p). */
    const val MAX_PIXELS = 4096 * 4096

    // One loop per plane over plain array indices; splitting it would only add calls per pixel.
    @Suppress("LongParameterList", "ReturnCount")
    fun pack(
        width: Int,
        height: Int,
        y: ByteBuffer,
        strideY: Int,
        u: ByteBuffer,
        strideU: Int,
        v: ByteBuffer,
        strideV: Int,
    ): ByteArray? {
        val w = width and 1.inv()
        val h = height and 1.inv()
        if (w < 2 || h < 2 || w.toLong() * h > MAX_PIXELS) return null
        if (strideY < w || strideU < w / 2 || strideV < w / 2) return null
        if (!fits(y, strideY, w, h) || !fits(u, strideU, w / 2, h / 2) || !fits(v, strideV, w / 2, h / 2)) return null
        val out = ByteArray(w * h + w * h / 2)
        val yBase = y.position()
        for (row in 0 until h) {
            val from = yBase + row * strideY
            for (column in 0 until w) out[row * w + column] = y.get(from + column)
        }
        var index = w * h
        val uBase = u.position()
        val vBase = v.position()
        for (row in 0 until h / 2) {
            for (column in 0 until w / 2) {
                out[index++] = v.get(vBase + row * strideV + column)
                out[index++] = u.get(uBase + row * strideU + column)
            }
        }
        return out
    }

    /** The last byte a plane is read at lies inside its limit. O(1). */
    private fun fits(plane: ByteBuffer, stride: Int, width: Int, rows: Int): Boolean =
        plane.position().toLong() + stride.toLong() * (rows - 1) + width <= plane.limit()

    /** One frame's pixels, released at once; null when the buffer cannot be read. Runs on the frame's own thread. */
    fun of(frame: VideoFrame): Nv21Frame? {
        val i420 = frame.buffer.toI420() ?: return null
        return try {
            pack(
                i420.width,
                i420.height,
                i420.dataY,
                i420.strideY,
                i420.dataU,
                i420.strideU,
                i420.dataV,
                i420.strideV,
            )?.let { Nv21Frame(it, i420.width and 1.inv(), i420.height and 1.inv(), frame.rotation) }
        } finally {
            i420.release()
        }
    }

    /**
     * The platform JPEG encoder; the output carries no metadata. Null when it fails or would not fit
     * [jpegCapacity]. O(pixels).
     */
    fun jpeg(frame: Nv21Frame, quality: Int): ByteArray? {
        val out = FixedOutput(jpegCapacity(frame.width, frame.height))
        return try {
            val image = YuvImage(frame.bytes, ImageFormat.NV21, frame.width, frame.height, null)
            if (image.compressToJpeg(Rect(0, 0, frame.width, frame.height), quality, out)) out.bytes() else null
        } finally {
            out.wipe()
        }
    }

    /**
     * The encoder's buffer for a [width] x [height] frame: the raw NV21 size (1.5 bytes a pixel) plus [JPEG_MARGIN]
     * for headers and tables, a size a camera frame's JPEG never reaches. Allocated once and never grown, so no
     * abandoned copy of the picture is left in the heap unzeroed (security review L5). At [MAX_PIXELS] it is about
     * 24 MiB, within an Int.
     */
    fun jpegCapacity(width: Int, height: Int): Int = width * height + width * height / 2 + JPEG_MARGIN

    /** Headers, quantisation and Huffman tables of a JPEG, with room to spare. */
    const val JPEG_MARGIN = 64 * 1024
}

/**
 * An output stream over one fixed array that never grows (security review L5): a growing stream copies the picture
 * into a larger array and abandons the old one unzeroed. Writing past the end never throws (the native encoder calls
 * it); it marks the output [overflowed], drops the bytes, and [bytes] is then null. [wipe] zeroes the one buffer.
 * O(1) memory beyond the buffer; O(n) per write of n bytes.
 */
internal class FixedOutput(capacity: Int) : OutputStream() {
    private val buffer = ByteArray(capacity)
    private var size = 0

    /** True once a write did not fit: the output is incomplete and is never returned. */
    var overflowed: Boolean = false
        private set

    /** The capacity, for tests: the stream never allocates another buffer. */
    val capacity: Int get() = buffer.size

    override fun write(b: Int) {
        if (overflowed || size >= buffer.size) {
            overflowed = true
            return
        }
        buffer[size++] = b.toByte()
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        if (off < 0 || len < 0 || len > b.size - off) throw IndexOutOfBoundsException("Invariant: write range")
        if (overflowed || len > buffer.size - size) {
            overflowed = true
            return
        }
        b.copyInto(buffer, size, off, off + len)
        size += len
    }

    /** A copy of what was written, or null when it overflowed. The caller owns (and wipes) the copy. */
    fun bytes(): ByteArray? = if (overflowed) null else buffer.copyOf(size)

    fun wipe() {
        buffer.fill(0)
        size = 0
    }
}
