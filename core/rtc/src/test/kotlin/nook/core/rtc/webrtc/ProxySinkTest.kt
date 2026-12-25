package nook.core.rtc.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.webrtc.VideoFrame
import org.webrtc.VideoSink

/** ADR-097: the partner's frame size, as displayed, for the picture-in-picture ratio. */
class ProxySinkTest {
    private class Buffer(private val w: Int, private val h: Int) : VideoFrame.Buffer {
        override fun getWidth(): Int = w

        override fun getHeight(): Int = h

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
        ): VideoFrame.Buffer = Buffer(scaleWidth, scaleHeight)
    }

    private fun frame(width: Int, height: Int, rotation: Int = 0) = VideoFrame(Buffer(width, height), rotation, 0L)

    @Test
    fun remembersTheDisplayedSizeAndForgetsItForANewConnection() {
        val sink = ProxySink()
        assertNull(sink.frameSize.value)
        sink.onFrame(frame(1280, 720))
        assertEquals(VideoFrameSize(1280, 720), sink.frameSize.value)
        // A phone held upright sends landscape buffers rotated by 90 degrees: displayed portrait.
        sink.onFrame(frame(1280, 720, rotation = 90))
        assertEquals(VideoFrameSize(720, 1280), sink.frameSize.value)
        sink.forgetFrameSize()
        assertNull(sink.frameSize.value)
    }

    @Test
    fun anUnchangedSizePublishesNothingNew() {
        val sink = ProxySink()
        sink.onFrame(frame(640, 480))
        val first = sink.frameSize.value
        sink.onFrame(frame(640, 480))
        assertSame("no new value per frame", first, sink.frameSize.value)
    }

    @Test
    fun framesStillReachTheRenderer() {
        val sink = ProxySink()
        var seen = 0
        sink.target = VideoSink { seen++ }
        sink.onFrame(frame(320, 240))
        sink.target = null
        sink.onFrame(frame(320, 240))
        assertEquals(1, seen)
    }
}
