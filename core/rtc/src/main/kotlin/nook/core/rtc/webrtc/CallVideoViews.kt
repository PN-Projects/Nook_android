package nook.core.rtc.webrtc

import android.content.Context
import android.view.View
import org.webrtc.RendererCommon
import org.webrtc.SurfaceViewRenderer

/**
 * Renderer views for the call screen, so features never touch the native API. A view is created for one source
 * (this phone's camera or the partner's video), attached to the engine at once, and must be released with
 * [release] when it leaves the screen: detaching first means no frame is drawn into a released surface.
 */
object CallVideoViews {
    /**
     * [secure] marks the video surface itself as secure: a SurfaceView has its own surface, which the window's
     * FLAG_SECURE does not reliably cover on every API level (INTIMATE_MEDIA_PROTECTION.md leak path 11).
     */
    fun create(context: Context, video: CallVideo, local: Boolean, secure: Boolean = true): View =
        SurfaceViewRenderer(context).apply {
            setSecure(secure)
            init(video.eglContext, null)
            setEnableHardwareScaler(true)
            // The partner fills the screen; this phone's bubble is drawn above it and mirrored like a mirror.
            setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL)
            setMirror(local)
            if (local) setZOrderMediaOverlay(true)
            if (local) video.attachLocal(this) else video.attachRemote(this)
        }

    fun release(view: View, video: CallVideo, local: Boolean) {
        val renderer = view as? SurfaceViewRenderer ?: return
        if (local) video.detachLocal(renderer) else video.detachRemote(renderer)
        renderer.release()
    }

    /**
     * The partner's video for the round bubble over a film (ADR-113). A TextureView, unlike the call's SurfaceView, is
     * drawn inside the window: it can be clipped to a circle, it sits above the film's own SurfaceView without any
     * z-order flag, and the window's secure flag (ScreenCapture, ADR-059) covers it like every other pixel of the
     * window. Release with [releaseBubble].
     */
    fun createBubble(context: Context, video: CallVideo): View =
        BubbleVideoView(context).apply {
            init(video.eglContext)
            video.attachRemote(this)
        }

    fun releaseBubble(view: View, video: CallVideo) {
        val renderer = view as? BubbleVideoView ?: return
        video.detachRemote(renderer)
        renderer.release()
    }
}
