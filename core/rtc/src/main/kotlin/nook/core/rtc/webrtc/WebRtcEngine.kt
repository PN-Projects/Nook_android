package nook.core.rtc.webrtc

import android.content.Context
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

    fun attachLocal(sink: VideoSink?)

    fun attachRemote(sink: VideoSink?)
}

/** Forwards frames to a renderer that can come and go. Thread-safe: frames arrive on WebRTC threads. */
internal class ProxySink : VideoSink {
    @Volatile var target: VideoSink? = null

    override fun onFrame(frame: VideoFrame) {
        target?.onFrame(frame)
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

    override fun attachLocal(sink: VideoSink?) {
        local.target = sink
    }

    override fun attachRemote(sink: VideoSink?) {
        remote.target = sink
    }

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
