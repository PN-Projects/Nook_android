package nook.core.rtc.quality

import nook.core.rtc.PathKind

/**
 * Opus encoder profiles (CALL_QUALITY.md section 3.2). Bitrates in bits per second; adaptation stays inside
 * [minBps]..[maxBps] of the active profile.
 *
 * Privacy deviation (ADR-063): discontinuous transmission is off in every profile, including Data Saver, and the
 * bitrate is constant (ADR-062), because silence suppression and variable packet sizes reveal when and what someone
 * says to anyone watching the encrypted packets.
 */
enum class AudioProfile(
    val minBps: Int,
    val maxBps: Int,
    val stereo: Boolean,
    val packetTimeMs: Int,
    val inBandFec: Boolean,
) {
    SpeechStandard(minBps = 32_000, maxBps = 40_000, stereo = false, packetTimeMs = 20, inBandFec = true),
    SpeechHd(minBps = 64_000, maxBps = 64_000, stereo = false, packetTimeMs = 20, inBandFec = true),
    HighFidelity(minBps = 96_000, maxBps = 128_000, stereo = true, packetTimeMs = 20, inBandFec = true),
    QuietVoice(minBps = 40_000, maxBps = 40_000, stereo = false, packetTimeMs = 20, inBandFec = true),
    DataSaver(minBps = 16_000, maxBps = 24_000, stereo = false, packetTimeMs = 40, inBandFec = true),
}

/** One rung of the video ladder (CALL_QUALITY.md section 4.3). [Paused] sends no video; audio continues. */
enum class VideoStep(val width: Int, val height: Int, val fps: Int, val minBps: Int, val maxBps: Int) {
    Fhd(width = 1920, height = 1080, fps = 30, minBps = 3_500_000, maxBps = 6_000_000),
    Hd(width = 1280, height = 720, fps = 30, minBps = 1_500_000, maxBps = 3_000_000),
    Qhd(width = 960, height = 540, fps = 30, minBps = 900_000, maxBps = 1_600_000),
    Sd(width = 640, height = 360, fps = 30, minBps = 500_000, maxBps = 900_000),
    SdLow(width = 640, height = 360, fps = 15, minBps = 300_000, maxBps = 500_000),
    Tiny(width = 320, height = 180, fps = 15, minBps = 120_000, maxBps = 300_000),
    Paused(width = 0, height = 0, fps = 0, minBps = 0, maxBps = 0),
    ;

    /** One rung lower, or this one at the bottom. */
    fun lower(): VideoStep = entries.getOrElse(ordinal + 1) { this }

    /** One rung higher, or this one at the top. */
    fun higher(): VideoStep = entries.getOrElse(ordinal - 1) { this }

    /** True when this rung is at or below [other] (lower quality or equal). */
    fun atOrBelow(other: VideoStep): Boolean = ordinal >= other.ordinal
}

/** What kind of network the phone is on; nothing more specific is ever read (ADR-051). */
enum class NetworkKind { Wifi, Cellular, Other }

/** The person's choice (CALL_QUALITY.md section 4.3); [Balanced] is the default. */
enum class VideoPreset {
    MaxQuality,
    Balanced,
    DataSaver,
    ;

    /** The highest rung allowed on [network]. */
    fun ceiling(network: NetworkKind): VideoStep = when (this) {
        MaxQuality -> VideoStep.Fhd
        Balanced -> if (network == NetworkKind.Wifi) VideoStep.Fhd else VideoStep.Hd
        DataSaver -> VideoStep.Sd
    }
}

/** The platform's thermal status, reduced to what adaptation uses (CALL_QUALITY.md section 5). */
enum class Thermal { Normal, Moderate, Severe }

/**
 * One second of call statistics, from the native stats report. Every field is optional: a metric the platform did
 * not report is null, never a made-up zero. Counters only; no address or identifier is ever kept.
 */
data class QualitySample(
    val atMillis: Long,
    val roundTripMs: Int? = null,
    /**
     * Consent checks the selected candidate pair has had answered: when it changes, [roundTripMs] is a new
     * measurement (ADR-080); a quiet session has no other round-trip source.
     */
    val pairResponses: Long? = null,
    /** The congestion controller's estimate of what can be sent, in bits per second. */
    val availableOutgoingBps: Int? = null,
    /** Fraction (0..1) of this phone's packets the partner reported lost, audio and video combined. */
    val outgoingLoss: Double? = null,
    /** Fraction (0..1) of the partner's packets lost on the way here. */
    val incomingLoss: Double? = null,
    val jitterMs: Int? = null,
    val sentBps: Int? = null,
    val receivedBps: Int? = null,
    val sentWidth: Int? = null,
    val sentHeight: Int? = null,
    val sentFps: Double? = null,
    val receivedWidth: Int? = null,
    val receivedHeight: Int? = null,
    val receivedFps: Double? = null,
    val freezeCount: Long? = null,
    val totalFreezeMs: Long? = null,
    val concealmentRatio: Double? = null,
    val jitterBufferMs: Int? = null,
    val encodeMsPerFrame: Double? = null,
    val decodeMsPerFrame: Double? = null,
    /** "cpu", "bandwidth", "none" or "other", as the encoder reports why it limits quality. */
    val limitation: String? = null,
    /** Whether the video encoder in use runs in hardware ("powerEfficientEncoder"); null before video is sent. */
    val hardwareEncoder: Boolean? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val path: PathKind = PathKind.Unknown,
)

/** The adaptation's output: what the senders should do now. */
data class QualityTarget(
    val videoStep: VideoStep,
    val audioBps: Int,
    /**
     * The video encoder's bitrate limit. Above the rung's own maximum when a higher rung is allowed: libwebrtc
     * probes the path only up to the configured limit and its estimate stays near what is sent, so without this
     * headroom the estimate could never prove the next rung (protocol review H3, ADR-063).
     */
    val videoMaxBps: Int = videoStep.maxBps,
    /**
     * Where the library's send-side estimate should start, before the transport first connects (CALL_QUALITY.md
     * section 5, ADR-078): enough that this rung fits the video budget at once; null to keep the library's default.
     */
    val startEstimateBps: Int? = null,
)

/** Everything besides the network that bounds quality: the person's choices and the phone's state. */
data class QualityConditions(
    val preset: VideoPreset = VideoPreset.Balanced,
    val audio: AudioProfile = AudioProfile.SpeechStandard,
    val network: NetworkKind = NetworkKind.Other,
    val thermal: Thermal = Thermal.Normal,
    val batteryLow: Boolean = false,
    /** A movie plays in Stream mode as host (CALL_QUALITY.md section 4.4): the call's video is capped. */
    val streaming: Boolean = false,
    /** Both phones encode and decode the chosen codec in hardware; without it 1080p is never used (section 4.2). */
    val hardwareVideo: Boolean = true,
    /** Low-data mode (FR-CALL-2): video stays at the smallest rung, as before adaptation existed. */
    val lowData: Boolean = false,
)
