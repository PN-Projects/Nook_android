package nook.core.rtc.quality

/** Video codecs Nook negotiates. H.264 is never one of them (ADR-062: its frames do not encrypt cleanly here). */
enum class VideoCodec(val mime: String) {
    Av1("video/AV1"),
    Vp9("video/VP9"),
    Vp8("video/VP8"),
    ;

    companion object {
        /** Case-insensitive lookup; null for anything else, H.264 included. */
        fun ofMime(mime: String): VideoCodec? = entries.firstOrNull { it.mime.equals(mime, ignoreCase = true) }

        fun ofName(name: String): VideoCodec? = entries.firstOrNull { it.mime.substringAfter('/').equals(name, true) }
    }
}

/** What one phone can do with a codec in hardware. */
data class CodecSupport(val hardwareEncode: Boolean, val hardwareDecode: Boolean) {
    val fullHardware: Boolean get() = hardwareEncode && hardwareDecode
}

/**
 * Codec preference order (CALL_QUALITY.md section 4.2, FR-QUAL-2): VP9 when both phones encode and decode it in
 * hardware, else VP8, which every build supports and most phones encode in hardware. Only codecs whose frames were
 * shown to encrypt end to end under this library's frame encryption are used ([FRAME_ENCRYPTION_VERIFIED]): AV1
 * frames never rendered in the loopback test (security review M1, ADR-063), so AV1 is refused like H.264 until a
 * library update passes that test. A codec runs both ways in a call, so "both phones" matters: a software VP9
 * encoder on the other phone would heat it and cost battery. When the partner's support is unknown ([partner] null),
 * it counts as software, so the order is VP8 first (ADR-063). The others stay in the list as fallbacks.
 *
 * Pure; O(codecs).
 */
object CodecRanking {
    /** Codecs that passed the frame-encryption loopback test (FrameEncryptionLoopbackTest). */
    val FRAME_ENCRYPTION_VERIFIED: Set<VideoCodec> = setOf(VideoCodec.Vp8, VideoCodec.Vp9)

    private val QUALITY_ORDER = listOf(VideoCodec.Vp9)

    fun rank(
        available: Set<VideoCodec>,
        local: Map<VideoCodec, CodecSupport>,
        partner: Map<VideoCodec, CodecSupport>?,
    ): List<VideoCodec> {
        val bothHardware = QUALITY_ORDER.filter { codec ->
            codec in available && local[codec]?.fullHardware == true && partner?.get(codec)?.fullHardware == true
        }
        val rest = FALLBACK_ORDER.filter { it in available && it !in bothHardware }
        return (bothHardware + rest).filter { it in FRAME_ENCRYPTION_VERIFIED }
    }

    private val FALLBACK_ORDER = listOf(VideoCodec.Vp8, VideoCodec.Vp9)
}

/**
 * Hardware codec support in the Capabilities message's feature bits (PROTOCOL.md section 3.3, ADR-063). A set bit
 * means "this phone encodes and decodes the codec in hardware". Older versions send 0: every codec counts as
 * software, so the ranking falls back to VP8 first. Capabilities travel inside the authenticated control channel,
 * so only the partner can state them; a false claim can only make the partner's own phone work harder.
 */
object CodecFeatures {
    const val AV1_HARDWARE = 1L shl 0
    const val VP9_HARDWARE = 1L shl 1
    private val BITS = mapOf(VideoCodec.Av1 to AV1_HARDWARE, VideoCodec.Vp9 to VP9_HARDWARE)

    fun encode(local: Map<VideoCodec, CodecSupport>): Long =
        BITS.entries.fold(0L) { features, (codec, bit) ->
            if (local[codec]?.fullHardware == true) features or bit else features
        }

    /** Unknown bits are ignored (a later version may define them). */
    fun decode(features: Long): Map<VideoCodec, CodecSupport> = BITS.mapValues { (_, bit) ->
        val hardware = (features and bit) != 0L
        CodecSupport(hardwareEncode = hardware, hardwareDecode = hardware)
    }
}
