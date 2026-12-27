package nook.core.rtc.webrtc

import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.webrtc.VideoFrame
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

/**
 * How bright this phone's own camera picture is (ADR-123, the ring light): the mean luma, 0 (black) to 255, of a
 * small scaled copy of one frame, and whether that camera faces the person. One number, in memory only: never sent,
 * stored or logged, and no pixel is kept. [atMillis] (boot-elapsed) makes each reading distinct, so a steady scene
 * still counts as one reading a second.
 */
data class LocalScene(val luma: Int, val front: Boolean, val atMillis: Long)

/**
 * Meters the local camera for the ring light (ADR-123, CALL_QUALITY.md section 4.1). Off until the call screen asks
 * ([setMetering]); then at most one frame each [INTERVAL_MS] is scaled to [METER_WIDTH] pixels wide on the frame's
 * own thread and its luma averaged. The camera's facing comes from the connection ([facing]): unknown (null, such as
 * during a camera switch) is never reported as front.
 *
 * Thread-safe: frames arrive on the capture thread, the rest on the main thread. O(1) per skipped frame and
 * O([METER_WIDTH] x [MAX_METER_HEIGHT]) per metered frame.
 */
internal class SceneMeter(private val clock: () -> Long = { SystemClock.elapsedRealtime() }) {
    @Volatile private var metering = false

    @Volatile private var front: Boolean? = null
    private val lastAt = AtomicLong(Long.MIN_VALUE / 2)
    private val state = MutableStateFlow<LocalScene?>(null)
    val scene: StateFlow<LocalScene?> = state.asStateFlow()

    fun setMetering(on: Boolean) {
        metering = on
        if (!on) state.value = null
    }

    /** The camera in use faces the person ([isFront]), or null while it is unknown or switching. */
    fun facing(isFront: Boolean?) {
        front = isFront
        if (isFront == null) state.value = null
    }

    /** A new connection or a closed one: nothing about the last camera holds. */
    fun reset() {
        front = null
        state.value = null
    }

    fun onFrame(frame: VideoFrame) {
        if (!metering) return
        val now = clock()
        val last = lastAt.get()
        if (now - last < INTERVAL_MS || !lastAt.compareAndSet(last, now)) return
        val luma = meanLuma(frame) ?: return
        val isFront = front ?: return
        if (metering) state.value = LocalScene(luma, isFront, now)
    }

    companion object {
        const val INTERVAL_MS = 1_000L
        const val METER_WIDTH = 32
        const val MAX_METER_HEIGHT = 64

        /** A vendor buffer that cannot be read throws from native code: no reading, never a crash on its thread. */
        @Suppress("TooGenericExceptionCaught")
        private fun meanLuma(frame: VideoFrame): Int? = try {
            readLuma(frame.buffer)
        } catch (_: RuntimeException) {
            null
        }

        /** Scales [buffer] to [METER_WIDTH] pixels wide (bounded height) and averages its luma; releases each copy. */
        private fun readLuma(buffer: VideoFrame.Buffer): Int? {
            val width = buffer.width
            val height = buffer.height
            if (width <= 0 || height <= 0) return null
            val scaledHeight = (height.toLong() * METER_WIDTH / width).toInt().coerceIn(2, MAX_METER_HEIGHT)
            val scaled = buffer.cropAndScale(0, 0, width, height, METER_WIDTH, scaledHeight)
            return try {
                scaled.toI420()?.let(::lumaOf)
            } finally {
                scaled.release()
            }
        }

        private fun lumaOf(i420: VideoFrame.I420Buffer): Int? = try {
            Luma.mean(i420.dataY, i420.width, i420.height, i420.strideY)
        } finally {
            i420.release()
        }
    }
}

/** The mean of a luma plane. Pure and total. */
internal object Luma {
    /** 4096 x 4096, as for a still (Nv21.MAX_PIXELS): a metered frame is far smaller. */
    private const val MAX_PIXELS = 4096 * 4096

    /**
     * The mean of the [width] x [height] luma plane in [plane] (rows [stride] bytes apart, from its position),
     * rounded down, 0 to 255; null for an empty or oversized plane, a stride under the width, or a plane too short
     * for its rows. O(width x height) time, O(1) memory.
     */
    fun mean(plane: ByteBuffer, width: Int, height: Int, stride: Int): Int? {
        if (width <= 0 || height <= 0 || stride < width) return null
        if (width.toLong() * height > MAX_PIXELS) return null
        val base = plane.position()
        if (base.toLong() + stride.toLong() * (height - 1) + width > plane.limit()) return null
        var sum = 0L
        for (row in 0 until height) {
            val from = base + row * stride
            for (column in 0 until width) sum += plane.get(from + column).toInt() and BYTE
        }
        return (sum / (width.toLong() * height)).toInt()
    }

    private const val BYTE = 0xFF
}
