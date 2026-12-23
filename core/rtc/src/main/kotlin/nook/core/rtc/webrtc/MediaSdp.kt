package nook.core.rtc.webrtc

import nook.core.rtc.quality.AudioProfile

/**
 * The two SDP rules frame encryption depends on (ADR-062). Pure and total: any text yields a value. O(n) in the
 * SDP's length; SDP is bounded by the signaling frame limit before it reaches here.
 *
 * - **No H.264 video.** This library's frame encryption mishandles H.264 (it reads frames before un-escaping them,
 *   leaves parameter sets in the clear, and some frames fail to decrypt). Codec preferences leave it out; this check
 *   makes that a guarantee: a local or remote description whose video section offers H.264 is refused, and the call
 *   fails closed instead of running with broken or partly clear video.
 * - **Constant-bitrate Opus.** The sizes of variable-bitrate encrypted speech packets can reveal spoken phrases
 *   (Wright et al., IEEE S&P 2008; White et al., IEEE S&P 2011). Each phone asks for constant bitrate in its own
 *   description (RFC 7587 "cbr"), so the partner's encoder sends every audio packet at the same size. Silence
 *   suppression (DTX) is off for the same reason (ADR-063). The partner's description is held to the same two rules
 *   before this phone's encoder follows it ([withSendingRules]); audio must lead with Opus ([audioLeadsWithOpus]),
 *   so no other audio codec can be chosen to which the rules do not apply. Payload types are compared as numbers,
 *   so "0111" cannot dodge them (security review L1).
 */
internal object MediaSdp {
    private const val MEDIA = "m="
    private const val VIDEO = "m=video "
    private const val AUDIO = "m=audio "
    private const val MAX_PAYLOAD_TYPE = 127
    private const val MAX_PAYLOAD_DIGITS = 4
    private const val FORMATS_FROM = 3
    private const val RTPMAP = "a=rtpmap:"
    private const val FMTP = "a=fmtp:"
    private const val H264 = "H264"
    private const val FLEXFEC = "flexfec"
    private const val BUNDLE_ONLY = "a=bundle-only"
    private val LEADING = listOf("VP8", "VP9")
    private val ALLOWED = listOf("VP8", "VP9", "rtx", "red", "ulpfec")
    private const val OPUS = "opus"
    private const val CBR_KEY = "cbr"
    private const val DTX_KEY = "usedtx"
    private const val WIDEBAND_HZ = "16000"

    /**
     * The check for any description, the partner's included: no video section offers H.264 (ADR-062), and every
     * active video section leads with VP8 or VP9, the codecs shown to survive frame encryption (ADR-063, security
     * review M1). The leading codec is the one sent; a partner on an older build may still list AV1 further down,
     * which this phone never chooses because its own preferences leave it out.
     */
    fun encryptsCleanly(sdp: String): Boolean {
        if (videoCodecs(sdp).any { it.equals(H264, ignoreCase = true) }) return false
        return videoSections(sdp).all { section ->
            val first = section.header.split(' ').getOrNull(FORMATS_FROM)?.let(::payloadNumber)
            val name = first?.let { section.names[it] }
            !section.active || name?.let { leading -> LEADING.any { it.equals(leading, true) } } == true
        }
    }

    /**
     * The stricter check for this phone's own descriptions (security review R2): every video codec listed is one
     * of the allow-list (VP8, VP9 and the retransmission, redundancy and FEC entries), never just "not refused".
     */
    fun onlyVerifiedVideo(sdp: String): Boolean = videoCodecs(sdp).all { name ->
        ALLOWED.any { name.equals(it, ignoreCase = true) } || name.startsWith(FLEXFEC, ignoreCase = true)
    }

    /** [active]: a port other than 0, or bundle-only (port 0 but carried on the bundle, security re-review). */
    private class VideoSection(val header: String, val active: Boolean, val names: Map<Int, String>)

    private fun videoSections(sdp: String): List<VideoSection> {
        val sections = ArrayList<VideoSection>()
        var header: String? = null
        var bundleOnly = false
        var names = HashMap<Int, String>()
        fun close() {
            header?.let { sections += VideoSection(it, it.split(' ').getOrNull(1) != "0" || bundleOnly, names) }
        }
        for (line in lines(sdp)) {
            if (line.startsWith(MEDIA)) {
                close()
                header = line.takeIf { it.startsWith(VIDEO) }
                bundleOnly = false
                names = HashMap()
            }
            if (header != null && line == BUNDLE_ONLY) bundleOnly = true
            // A malformed payload type has no key, so it can never match a malformed format (parsers are total).
            val payload = if (header != null && line.startsWith(RTPMAP)) payloadType(line) else null
            if (payload != null) encodingName(line)?.let { names[payload] = it }
        }
        close()
        return sections
    }

    /** The codec names in [sdp]'s video sections, as written (rtpmap encoding names). */
    fun videoCodecs(sdp: String): Set<String> {
        val names = LinkedHashSet<String>()
        var inVideo = false
        for (line in lines(sdp)) {
            if (line.startsWith(MEDIA)) inVideo = line.startsWith(VIDEO)
            if (inVideo && line.startsWith(RTPMAP)) encodingName(line)?.let(names::add)
        }
        return names
    }

    /**
     * True when every audio section lists an Opus payload first (or there is no audio section). The first format
     * is the one sent, and only Opus carries the constant-bitrate and no-DTX rules.
     */
    fun audioLeadsWithOpus(sdp: String): Boolean {
        val input = lines(sdp)
        val opus = opusPayloads(input)
        return input.filter { it.startsWith(AUDIO) }.all { line ->
            val first = line.split(' ').getOrNull(FORMATS_FROM)?.let(::payloadNumber)
            first != null && first in opus
        }
    }

    /**
     * The partner's description before this phone's encoder follows it (security review L4): only the two
     * protection rules are forced (constant bitrate, no DTX); the partner's own bitrate, stereo and playback
     * preferences for what it receives are kept.
     */
    fun withSendingRules(sdp: String): String = withOpus(sdp, listOf(CBR_KEY to "1", DTX_KEY to "0"))

    /** [sdp] with "cbr=1" on every Opus payload (see [withOpus]). */
    fun withConstantBitrateOpus(sdp: String): String = withOpus(sdp, listOf(CBR_KEY to "1"))

    /**
     * [sdp] with the Opus parameters of [profile] (CALL_QUALITY.md section 3.2, RFC 7587): constant bitrate
     * (ADR-062), no discontinuous transmission (ADR-063: silence gaps would show when someone speaks), in-band FEC,
     * the profile's maximum average bitrate, stereo or mono, and a wideband playback limit for Data Saver.
     */
    fun withOpusProfile(sdp: String, profile: AudioProfile): String {
        val channels = if (profile.stereo) "1" else "0"
        val parameters = mutableListOf(
            CBR_KEY to "1",
            DTX_KEY to "0",
            "useinbandfec" to if (profile.inBandFec) "1" else "0",
            "maxaveragebitrate" to profile.maxBps.toString(),
            "stereo" to channels,
            "sprop-stereo" to channels,
        )
        if (profile == AudioProfile.DataSaver) parameters += "maxplaybackrate" to WIDEBAND_HZ
        return withOpus(sdp, parameters)
    }

    /**
     * [sdp] with [parameters] on every Opus payload: each replaces the same key on its fmtp line or is appended; a
     * new fmtp line follows the rtpmap when there is none. Line endings are kept (CRLF as WebRTC writes).
     */
    private fun withOpus(sdp: String, parameters: List<Pair<String, String>>): String {
        val separator = if (sdp.contains("\r\n")) "\r\n" else "\n"
        val input = lines(sdp)
        val opus = opusPayloads(input)
        if (opus.isEmpty()) return sdp
        val withFmtp = input.filter { it.startsWith(FMTP) }.mapNotNull(::payloadType).toSet()
        val output = ArrayList<String>(input.size + opus.size)
        for (line in input) {
            val payload = payloadType(line)
            when {
                line.startsWith(FMTP) && payload in opus -> output += withParameters(line, parameters)
                else -> output += line
            }
            if (line.startsWith(RTPMAP) && payload in opus && payload !in withFmtp) {
                output += "$FMTP$payload " + parameters.joinToString(";") { (key, value) -> "$key=$value" }
            }
        }
        val trailing = if (sdp.endsWith(separator)) separator else ""
        return output.joinToString(separator) + trailing
    }

    private fun opusPayloads(input: List<String>): Set<Int> =
        input.filter { it.startsWith(RTPMAP) && encodingName(it).equals(OPUS, ignoreCase = true) }
            .mapNotNull(::payloadType)
            .toSet()

    private fun lines(sdp: String): List<String> = sdp.split('\n').map { it.trimEnd('\r') }.filter { it.isNotEmpty() }

    /** "a=rtpmap:96 VP8/90000" gives "VP8"; null when malformed. */
    private fun encodingName(line: String): String? =
        line.substringAfter(' ', "").substringBefore('/').trim().takeIf { it.isNotEmpty() }

    /** The payload type of an rtpmap or fmtp line, as a number; null for other lines or a malformed one. */
    private fun payloadType(line: String): Int? {
        val prefix = when {
            line.startsWith(RTPMAP) -> RTPMAP
            line.startsWith(FMTP) -> FMTP
            else -> return null
        }
        return payloadNumber(line.substring(prefix.length).substringBefore(' '))
    }

    /** "111" and "0111" are both 111 (RTP payload types are 0 to 127); anything else is null. */
    private fun payloadNumber(text: String): Int? =
        text.takeIf { it.isNotEmpty() && it.length <= MAX_PAYLOAD_DIGITS && it.all(Char::isDigit) }
            ?.toInt()
            ?.takeIf { it <= MAX_PAYLOAD_TYPE }

    /** The fmtp line with each of [parameters] replacing any existing value of its key. */
    private fun withParameters(fmtp: String, parameters: List<Pair<String, String>>): String {
        val head = fmtp.substringBefore(' ')
        val keys = parameters.map { it.first.lowercase() }.toSet()
        val kept = fmtp.substringAfter(' ', "").split(';').map { it.trim() }
            .filter { it.isNotEmpty() && it.substringBefore('=').trim().lowercase() !in keys }
        return "$head " + (kept + parameters.map { (key, value) -> "$key=$value" }).joinToString(";")
    }
}
