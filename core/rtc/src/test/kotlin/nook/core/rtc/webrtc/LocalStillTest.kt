package nook.core.rtc.webrtc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.nio.ByteBuffer

/** ADR-119: the consented snapshot reads one frame of this phone's own camera, bounded, and packs it exactly. */
class LocalStillTest {
    private class Buffer : VideoFrame.Buffer {
        override fun getWidth(): Int = 4

        override fun getHeight(): Int = 2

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
        ): VideoFrame.Buffer = this
    }

    private fun frame() = VideoFrame(Buffer(), 0, 0L)

    @Test
    fun aTapReadsExactlyTheNextFrameOnceAndTheRendererStillGetsIt() {
        val sink = ProxySink()
        var rendered = 0
        sink.target = VideoSink { rendered++ }
        var tapped = 0
        val reader: (VideoFrame) -> Unit = { tapped++ }
        assertTrue(sink.tapOnce(reader))
        assertFalse("one reader at a time", sink.tapOnce { tapped += 100 })
        sink.onFrame(frame())
        sink.onFrame(frame())
        assertEquals(1, tapped)
        assertEquals(2, rendered)
        assertTrue("free again once it fired", sink.tapOnce(reader))
        sink.untap(reader)
        sink.onFrame(frame())
        assertEquals("a withdrawn reader never fires", 1, tapped)
    }

    @Test
    fun i420PacksToNv21WithStridesAndCropsToEvenSizes() {
        // A 5 x 3 frame with padded strides: packed as 4 x 2, V before U in each chroma pair.
        val y = ByteBuffer.wrap(ByteArray(8 * 3) { it.toByte() })
        val u = ByteBuffer.wrap(byteArrayOf(50, 51, 52, 53, 54, 55))
        val v = ByteBuffer.wrap(byteArrayOf(70, 71, 72, 73, 74, 75))
        val packed = Nv21.pack(5, 3, y, 8, u, 3, v, 3)
        val expected = byteArrayOf(0, 1, 2, 3, 8, 9, 10, 11, 70, 50, 71, 51)
        assertArrayEquals(expected, packed)
    }

    @Test
    fun shortPlanesTinyFramesAndHugeFramesAreRefusedNotThrown() {
        val small = ByteBuffer.wrap(ByteArray(3))
        assertNull(Nv21.pack(4, 2, small, 4, small, 2, small, 2))
        val plane = ByteBuffer.wrap(ByteArray(64))
        assertNull(Nv21.pack(1, 1, plane, 1, plane, 1, plane, 1))
        assertNull(Nv21.pack(4, 4, plane, 2, plane, 2, plane, 2))
        assertNull(Nv21.pack(Nv21.MAX_PIXELS, 2, plane, Nv21.MAX_PIXELS, plane, 1, plane, 1))
        assertNull(Nv21.pack(Int.MAX_VALUE, Int.MAX_VALUE, plane, Int.MAX_VALUE, plane, Int.MAX_VALUE, plane, 1))
    }

    /**
     * Security review L5: the encoder writes into one buffer sized up front that never grows, so no abandoned copy of
     * the picture is left unzeroed; a write past the end is dropped and the output refused, never a bigger buffer.
     */
    @Test
    fun theJpegBufferNeverGrowsAndIsZeroedAfterUse() {
        val capacity = Nv21.jpegCapacity(4096, 4096)
        assertTrue("the largest frame's bound fits an Int", capacity > 4096 * 4096 + 4096 * 4096 / 2)
        assertEquals(1920 * 1080 * 3 / 2 + Nv21.JPEG_MARGIN, Nv21.jpegCapacity(1920, 1080))
        val out = FixedOutput(16)
        out.write(ByteArray(10) { 7 }, 0, 10)
        out.write(9)
        assertArrayEquals(ByteArray(10) { 7 } + 9, out.bytes())
        out.write(ByteArray(6) { 5 }, 0, 6)
        assertTrue("past the end: refused, not grown", out.overflowed)
        assertNull(out.bytes())
        assertEquals("still the one buffer", 16, out.capacity)
        out.write(1)
        assertNull("stays refused", out.bytes())
        val filled = FixedOutput(4)
        filled.write(byteArrayOf(1, 2, 3, 4), 0, 4)
        filled.wipe()
        assertArrayEquals("nothing is left after wipe", ByteArray(0), filled.bytes())
    }

    @Test
    fun aStillHandedOnIsZeroedByWipe() {
        val still = LocalStill(byteArrayOf(1, 2, 3), rotationDegrees = 270)
        still.wipe()
        assertTrue(still.jpeg.all { it == 0.toByte() })
        assertEquals(270, still.rotationDegrees)
        assertFalse("no bytes in its text", still.toString().contains("1, 2"))
    }
}
