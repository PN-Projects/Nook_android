package nook.core.rtc.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.webrtc.JavaI420Buffer
import org.webrtc.VideoFrame
import java.nio.ByteBuffer

/** ADR-123: the ring light's scene meter reads one number, at most once a second, and never guesses the facing. */
class SceneMeterTest {
    /** A camera buffer of one grey level; scaling keeps the level, as a real scaler does for a flat picture. */
    private class Flat(private val w: Int, private val h: Int, private val level: Int) : VideoFrame.Buffer {
        var released = 0
        var scaledTo: Pair<Int, Int>? = null

        override fun getWidth(): Int = w

        override fun getHeight(): Int = h

        override fun toI420(): VideoFrame.I420Buffer {
            // The library takes direct buffers only.
            val y = ByteBuffer.allocateDirect(w * h).apply {
                repeat(w * h) { put(level.toByte()) }
                rewind()
            }
            val chroma = (w + 1) / 2 * ((h + 1) / 2)
            val u = ByteBuffer.allocateDirect(chroma)
            val v = ByteBuffer.allocateDirect(chroma)
            return JavaI420Buffer.wrap(w, h, y, w, u, (w + 1) / 2, v, (w + 1) / 2) { released++ }
        }

        override fun retain() = Unit

        override fun release() {
            released++
        }

        override fun cropAndScale(
            cropX: Int,
            cropY: Int,
            cropWidth: Int,
            cropHeight: Int,
            scaleWidth: Int,
            scaleHeight: Int,
        ): VideoFrame.Buffer = Flat(scaleWidth, scaleHeight, level).also { scaledTo = scaleWidth to scaleHeight }
    }

    private var now = 0L
    private val meter = SceneMeter { now }

    private fun frame(level: Int, width: Int = 1280, height: Int = 720) =
        VideoFrame(Flat(width, height, level), 0, 0L)

    @Test
    fun meansOfKnownPlanes() {
        assertEquals(0, Luma.mean(ByteBuffer.allocate(4), 2, 2, 2))
        assertEquals(255, Luma.mean(ByteBuffer.wrap(ByteArray(4) { -1 }), 2, 2, 2))
        // Rows 3 bytes apart, 2 pixels used: the padding byte (99) is never read.
        val padded = ByteBuffer.wrap(byteArrayOf(10, 20, 99, 30, 40, 99))
        assertEquals(25, Luma.mean(padded, 2, 2, 3))
        // Reading starts at the buffer's position.
        val offset = ByteBuffer.wrap(byteArrayOf(99, 100, 100)).apply { position(1) }
        assertEquals(100, Luma.mean(offset, 2, 1, 2))
    }

    @Test
    fun malformedPlanesAreRefusedNotThrown() {
        assertNull(Luma.mean(ByteBuffer.allocate(3), 2, 2, 2)) // Too short for its rows.
        assertNull(Luma.mean(ByteBuffer.allocate(16), 4, 2, 3)) // Stride under the width.
        assertNull(Luma.mean(ByteBuffer.allocate(16), 0, 2, 2))
        assertNull(Luma.mean(ByteBuffer.allocate(16), 2, -1, 2))
        assertNull(Luma.mean(ByteBuffer.allocate(16), 5_000, 5_000, 5_000)) // Over the pixel bound.
    }

    @Test
    fun meteringIsOffUntilAskedAndForgetsWhenStopped() {
        meter.facing(true)
        meter.onFrame(frame(40))
        assertNull(meter.scene.value)
        meter.setMetering(true)
        meter.onFrame(frame(40))
        assertEquals(LocalScene(40, front = true, atMillis = now), meter.scene.value)
        meter.setMetering(false)
        assertNull(meter.scene.value)
    }

    @Test
    fun atMostOneFrameASecondIsReadAtASmallSize() {
        meter.facing(false)
        meter.setMetering(true)
        val first = Flat(1280, 720, 30)
        meter.onFrame(VideoFrame(first, 0, 0L))
        assertEquals(LocalScene(30, front = false, atMillis = now), meter.scene.value)
        now += SceneMeter.INTERVAL_MS - 1
        meter.onFrame(frame(200))
        assertEquals(30, meter.scene.value?.luma)
        now += 1
        meter.onFrame(frame(200))
        assertEquals(200, meter.scene.value?.luma)
        // A tall frame is scaled to the meter's width with a bounded height.
        now += SceneMeter.INTERVAL_MS
        val tall = Flat(100, 10_000, 90)
        meter.onFrame(VideoFrame(tall, 0, 0L))
        assertEquals(SceneMeter.METER_WIDTH to SceneMeter.MAX_METER_HEIGHT, tall.scaledTo)
    }

    @Test
    fun anUnknownFacingIsNeverReportedAndASwitchClearsTheScene() {
        meter.setMetering(true)
        meter.onFrame(frame(20))
        assertNull("facing unknown", meter.scene.value)
        meter.facing(true)
        now += SceneMeter.INTERVAL_MS
        meter.onFrame(frame(20))
        assertEquals(LocalScene(20, front = true, atMillis = now), meter.scene.value)
        meter.facing(null) // A camera switch in progress.
        assertNull(meter.scene.value)
        meter.facing(true)
        meter.reset() // A new connection.
        now += SceneMeter.INTERVAL_MS
        meter.onFrame(frame(20))
        assertNull(meter.scene.value)
    }

    @Test
    fun anUnreadableBufferIsSkipped() {
        val broken = object : VideoFrame.Buffer {
            override fun getWidth(): Int = 640

            override fun getHeight(): Int = 480

            override fun toI420(): VideoFrame.I420Buffer? = null

            override fun retain() = Unit

            override fun release() = Unit

            override fun cropAndScale(
                cropX: Int,
                cropY: Int,
                cropWidth: Int,
                cropHeight: Int,
                scaleWidth: Int,
                scaleHeight: Int,
            ): VideoFrame.Buffer = error("vendor buffer")
        }
        meter.facing(true)
        meter.setMetering(true)
        meter.onFrame(VideoFrame(broken, 0, 0L))
        assertNull(meter.scene.value)
    }
}
