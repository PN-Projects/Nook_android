package nook.core.rtc.webrtc

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.rtc.IceConfig
import nook.core.rtc.MediaOptions
import nook.core.rtc.RtcConnection
import nook.core.rtc.RtcEngine
import nook.core.rtc.RtcEvents
import nook.core.rtc.quality.CodecSupport
import nook.core.rtc.quality.VideoCodec
import org.webrtc.EglBase
import org.webrtc.HardwareVideoDecoderFactory
import org.webrtc.HardwareVideoEncoderFactory
import org.webrtc.Logging
import org.webrtc.PeerConnectionFactory
import org.webrtc.VideoFrame
import org.webrtc.VideoSink
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Where the call UI draws video. The engine owns the GL context; the UI attaches a renderer while it is on screen
 * and detaches it when it leaves, so no frame is ever drawn into a released surface.
 */
interface CallVideo {
    val eglContext: EglBase.Context

    /**
     * The partner's picture as received, rotation applied; null before the first frame of a connection. Read for the
     * picture-in-picture window's ratio (ADR-097).
     */
    val remoteFrameSize: StateFlow<VideoFrameSize?>

    fun attachLocal(sink: VideoSink?)

    fun attachRemote(sink: VideoSink?)

    /**
     * Detaches [sink] only while it is still the one attached, so a renderer that leaves the screen never blanks the
     * one that replaced it (the film's partner bubble and the call screen swap renderers, ADR-113). Main thread.
     */
    fun detachLocal(sink: VideoSink)

    fun detachRemote(sink: VideoSink)
}

/** A frame's width and height in pixels, as displayed (rotation applied). */
data class VideoFrameSize(val width: Int, val height: Int)

/**
 * Forwards frames to a renderer that can come and go, and remembers the size of the last frame. Thread-safe: frames
 * arrive on WebRTC threads. O(1) per frame; the size flow changes, and allocates, only when the size does.
 */
internal class ProxySink : VideoSink {
    @Volatile var target: VideoSink? = null

    private val size = MutableStateFlow<VideoFrameSize?>(null)
    val frameSize: StateFlow<VideoFrameSize?> = size.asStateFlow()

    override fun onFrame(frame: VideoFrame) {
        val width = frame.rotatedWidth
        val height = frame.rotatedHeight
        val known = size.value
        if (known == null || known.width != width || known.height != height) size.value = VideoFrameSize(width, height)
        target?.onFrame(frame)
    }

    /** Clears [sink] only while it is the target (see [CallVideo.detachRemote]). O(1). */
    fun detach(sink: VideoSink) {
        if (target === sink) target = null
    }

    /** A new connection: the last call's size no longer says anything. */
    fun forgetFrameSize() {
        size.value = null
    }
}

/**
 * The native WebRTC engine (ADR-002, ADR-011: stream-webrtc-android, the upstream libwebrtc Java API under
 * `org.webrtc`). One [WebRtcConnection] per call, each with its own factory and audio device, so a hang-up releases
 * every native object, the microphone and the camera (disposal order in [WebRtcConnection.close]).
 *
 * The library talks to the network only through the ICE servers the session passes in, which come from the egress
 * policy (ADR-012); it has no telemetry. Thread-safe.
 */
class WebRtcEngine(context: Context) : RtcEngine, CallVideo {
    private val appContext = context.applicationContext
    private val egl: EglBase by lazy { EglBase.create() }
    private val local = ProxySink()
    private val remote = ProxySink()

    override val eglContext: EglBase.Context get() = egl.eglBaseContext

    override val remoteFrameSize: StateFlow<VideoFrameSize?> get() = remote.frameSize

    override fun attachLocal(sink: VideoSink?) {
        local.target = sink
    }

    override fun attachRemote(sink: VideoSink?) {
        remote.target = sink
    }

    override fun detachLocal(sink: VideoSink) = local.detach(sink)

    override fun detachRemote(sink: VideoSink) = remote.detach(sink)

    /**
     * The codecs the library's own hardware factories would use (CALL_QUALITY.md section 4.2): what a call actually
     * runs on, not only what the platform lists. Read once; empty (all software) when the probe fails.
     */
    private val hardwareCodecs: Map<VideoCodec, CodecSupport> by lazy {
        @Suppress("TooGenericExceptionCaught") // Vendor codec lists can throw; quality falls back to VP8 first.
        try {
            initialize(appContext)
            val encoders = HardwareVideoEncoderFactory(egl.eglBaseContext, true, false).supportedCodecs
                .mapNotNull { VideoCodec.ofName(it.name) }.toSet()
            val decoders = HardwareVideoDecoderFactory(egl.eglBaseContext).supportedCodecs
                .mapNotNull { VideoCodec.ofName(it.name) }.toSet()
            VideoCodec.entries.associateWith { CodecSupport(it in encoders, it in decoders) }
        } catch (_: RuntimeException) {
            emptyMap()
        } catch (_: LinkageError) {
            // A vendor codec library that fails to load must not make every later call fail (protocol review L8).
            emptyMap()
        }
    }

    override fun videoCodecSupport(): Map<VideoCodec, CodecSupport> = hardwareCodecs

    override fun open(config: IceConfig, media: MediaOptions, events: RtcEvents): Outcome<RtcConnection> {
        initialize(appContext)
        remote.forgetFrameSize()
        return WebRtcConnection.open(appContext, egl, config, media, events, local, remote)
            ?.let { Outcome.Success(it) }
            ?: failure(ErrorCode.PEER_CONNECTION_FAILED)
    }

    private companion object {
        private val initialized = AtomicBoolean(false)

        /**
         * ADR-078: on a network route change (a handover), the congestion control restarts its estimate from what the
         * partner recently acknowledged on the old path, not from the call's start estimate, so a Wi-Fi start never
         * carries over to a slower cellular uplink. The trial is present in the pinned build (its name is in the native
         * library); it changes rate control only.
         */
        private const val FIELD_TRIALS = "WebRTC-Bwe-SafeResetOnRouteChange/Enabled,ack/"

        /** Once per process, as the library requires. Loads the native library with [FIELD_TRIALS]. */
        fun initialize(context: Context) {
            if (initialized.compareAndSet(false, true)) {
                PeerConnectionFactory.initialize(
                    PeerConnectionFactory.InitializationOptions.builder(context)
                        .setFieldTrials(FIELD_TRIALS)
                        .setEnableInternalTracer(false)
                        // No library log line reaches logcat: native logs may contain addresses (CLAUDE.md rule 2).
                        .setInjectableLogger({ _, _, _ -> }, Logging.Severity.LS_NONE)
                        .createInitializationOptions(),
                )
            }
        }
    }
}
