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
 *   description (RFC 7587 "cbr"), so the partner's encoder sends every audio packet at the same size.
 */
internal object MediaSdp {
    private const val MEDIA = "m="
    private const val VIDEO = "m=video "
    private const val RTPMAP = "a=rtpmap:"
    private const val FMTP = "a=fmtp:"
    private const val H264 = "H264"
    private const val OPUS = "opus"
    private const val CBR_KEY = "cbr"
    private const val WIDEBAND_HZ = "16000"

    /** True when no video section of [sdp] offers H.264. */
    fun encryptsCleanly(sdp: String): Boolean = videoCodecs(sdp).none { it.equals(H264, ignoreCase = true) }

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
            "usedtx" to "0",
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
        val opus = input.filter { it.startsWith(RTPMAP) && encodingName(it).equals(OPUS, ignoreCase = true) }
            .mapNotNull(::payloadType)
            .toSet()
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

    private fun lines(sdp: String): List<String> = sdp.split('\n').map { it.trimEnd('\r') }.filter { it.isNotEmpty() }

    /** "a=rtpmap:96 VP8/90000" gives "VP8"; null when malformed. */
    private fun encodingName(line: String): String? =
        line.substringAfter(' ', "").substringBefore('/').trim().takeIf { it.isNotEmpty() }

    /** The payload type of an rtpmap or fmtp line; null for other lines or a malformed one. */
    private fun payloadType(line: String): String? {
        val prefix = when {
            line.startsWith(RTPMAP) -> RTPMAP
            line.startsWith(FMTP) -> FMTP
            else -> return null
        }
        return line.substring(prefix.length).substringBefore(' ').takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
    }

    /** The fmtp line with each of [parameters] replacing any existing value of its key. */
    private fun withParameters(fmtp: String, parameters: List<Pair<String, String>>): String {
        val head = fmtp.substringBefore(' ')
        val keys = parameters.map { it.first.lowercase() }.toSet()
        val kept = fmtp.substringAfter(' ', "").split(';').map { it.trim() }
            .filter { it.isNotEmpty() && it.substringBefore('=').trim().lowercase() !in keys }
        return "$head " + (kept + parameters.map { (key, value) -> "$key=$value" }).joinToString(";")
    }
}
