package nook.core.rtc.webrtc

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.TextureView
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A TextureView that draws the partner's video with the library's own [EglRenderer] (ADR-113): the frames go from the
 * decoder to this view's texture on the renderer's GL thread, cropped to fill (centre crop) whatever the view's shape.
 * Only for the small bubble over a film; the call screen keeps its SurfaceView. Frames are never copied or kept.
 *
 * Lifecycle (main thread): [init] once, attach as a sink, then detach and [release] when it leaves the screen. When
 * the texture goes away the renderer lets go of it first, waiting at most [RELEASE_WAIT_MILLIS] so the UI never hangs.
 */
internal class BubbleVideoView(context: Context) : TextureView(context), TextureView.SurfaceTextureListener, VideoSink {
    private val renderer = EglRenderer(RENDERER_NAME)
    private var started = false

    fun init(egl: EglBase.Context) {
        if (started) return
        started = true
        renderer.init(egl, EglBase.CONFIG_PLAIN, GlRectDrawer())
        surfaceTextureListener = this
        isOpaque = false
    }

    override fun onFrame(frame: VideoFrame) = renderer.onFrame(frame)

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        fit(width, height)
        renderer.createEglSurface(surface)
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = fit(width, height)

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        val released = CountDownLatch(1)
        renderer.releaseEglSurface(released::countDown)
        released.await(RELEASE_WAIT_MILLIS, TimeUnit.MILLISECONDS)
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    fun release() {
        if (!started) return
        started = false
        renderer.release()
    }

    /** Centre crop: the renderer crops each frame to the view's ratio, so the circle is always filled. */
    private fun fit(width: Int, height: Int) {
        if (width > 0 && height > 0) renderer.setLayoutAspectRatio(width.toFloat() / height)
    }

    private companion object {
        /** A fixed label for the library's GL thread; it never carries anything about the call. */
        const val RENDERER_NAME = "bubble"
        const val RELEASE_WAIT_MILLIS = 500L
    }
}
