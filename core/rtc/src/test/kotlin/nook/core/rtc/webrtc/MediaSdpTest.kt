package nook.core.rtc.webrtc

import nook.core.rtc.quality.AudioProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaSdpTest {
    private fun sdp(vararg lines: String) = lines.joinToString("\r\n", postfix = "\r\n")

    private val audio = arrayOf(
        "m=audio 9 UDP/TLS/RTP/SAVPF 111 63",
        "a=rtpmap:111 opus/48000/2",
        "a=fmtp:111 minptime=10;useinbandfec=1",
        "a=rtpmap:63 red/48000/2",
    )

    @Test
    fun h264InAVideoSectionIsRefused() {
        val offer = sdp(
            "v=0",
            *audio,
            "m=video 9 UDP/TLS/RTP/SAVPF 96 102",
            "a=rtpmap:96 VP8/90000",
            "a=rtpmap:102 H264/90000",
        )
        assertFalse(MediaSdp.encryptsCleanly(offer))
        assertEquals(setOf("VP8", "H264"), MediaSdp.videoCodecs(offer))
    }

    @Test
    fun videoWithoutH264AndH264OutsideVideoAreAccepted() {
        val clean = sdp("v=0", "m=video 9 UDP/TLS/RTP/SAVPF 96 98", "a=rtpmap:96 VP8/90000", "a=rtpmap:98 VP9/90000")
        assertTrue(MediaSdp.encryptsCleanly(clean))
        // Only video sections count: a codec named so in another section is not video.
        assertTrue(MediaSdp.encryptsCleanly(sdp("m=application 9 x 1", "a=rtpmap:1 H264/90000")))
        assertTrue(MediaSdp.encryptsCleanly(""))
        assertTrue(MediaSdp.encryptsCleanly("garbage\nm=video\na=rtpmap:\na=rtpmap:7"))
    }

    @Test
    fun av1IsRefusedLikeH264() {
        assertFalse(MediaSdp.encryptsCleanly(sdp("m=video 9 x 45", "a=rtpmap:45 AV1/90000")))
        assertFalse(MediaSdp.encryptsCleanly(sdp("m=video 9 x 45", "a=rtpmap:45 av1x/90000")))
        assertTrue(MediaSdp.encryptsCleanly(sdp("m=video 9 x 98", "a=rtpmap:98 VP9/90000")))
    }

    /**
     * A partner on v0.2.0 lists AV1 after VP8: the leading codec is what is sent, so the description is accepted;
     * this phone's own descriptions list only verified codecs (security review R2).
     */
    @Test
    fun onlyTheLeadingCodecDecidesForThePartnerAndOwnDescriptionsUseTheAllowList() {
        val vp8 = "a=rtpmap:96 VP8/90000"
        val vp9 = "a=rtpmap:98 VP9/90000"
        val rtx = "a=rtpmap:97 rtx/90000"
        val older = sdp("m=video 9 x 96 45 97", vp8, "a=rtpmap:45 AV1/90000", rtx)
        assertTrue(MediaSdp.encryptsCleanly(older))
        assertFalse(MediaSdp.onlyVerifiedVideo(older))
        val fec = arrayOf("a=rtpmap:99 flexfec-03/90000", "a=rtpmap:100 ulpfec/90000")
        assertTrue(MediaSdp.onlyVerifiedVideo(sdp("m=video 9 x 98 96 97", vp9, vp8, rtx, *fec)))
        assertFalse(MediaSdp.onlyVerifiedVideo(sdp("m=video 9 x 96", vp8, "a=rtpmap:47 H265/90000")))
        assertFalse(MediaSdp.encryptsCleanly(sdp("m=video 9 x 96 102", vp8, "a=rtpmap:102 H264/90000")))
        assertTrue(MediaSdp.encryptsCleanly(sdp("m=video 0 x 45", "a=rtpmap:45 AV1/90000"))) // A rejected section.
        assertFalse(MediaSdp.encryptsCleanly(sdp("m=video 9 x", vp8))) // No format at all.
        // Bundle-only: port 0 but active, so it must lead with VP8 or VP9 too (security re-review).
        assertFalse(MediaSdp.encryptsCleanly(sdp("m=video 0 x 45", "a=bundle-only", "a=rtpmap:45 AV1/90000")))
        assertTrue(MediaSdp.encryptsCleanly(sdp("m=video 0 x 96", "a=bundle-only", vp8)))
        // A malformed format never matches a malformed rtpmap (both used to map to the same missing key).
        assertFalse(MediaSdp.encryptsCleanly(sdp("m=video 9 x abc", "a=rtpmap:abc VP8/90000")))
    }

    @Test
    fun lowercaseH264IsStillH264() {
        assertFalse(MediaSdp.encryptsCleanly(sdp("m=video 9 x 102", "a=rtpmap:102 h264/90000")))
    }

    @Test
    fun opusAsksForConstantBitrateAndNothingElseChanges() {
        val input = sdp("v=0", *audio, "m=video 9 x 96", "a=rtpmap:96 VP8/90000")
        val output = MediaSdp.withConstantBitrateOpus(input)
        assertEquals(
            sdp(
                "v=0",
                "m=audio 9 UDP/TLS/RTP/SAVPF 111 63",
                "a=rtpmap:111 opus/48000/2",
                "a=fmtp:111 minptime=10;useinbandfec=1;cbr=1",
                "a=rtpmap:63 red/48000/2",
                "m=video 9 x 96",
                "a=rtpmap:96 VP8/90000",
            ),
            output,
        )
        assertEquals("idempotent", output, MediaSdp.withConstantBitrateOpus(output))
    }

    @Test
    fun anOpusPayloadWithoutFmtpGetsOneAndAnExistingCbrIsReplaced() {
        assertEquals(
            sdp("m=audio 9 x 111", "a=rtpmap:111 opus/48000/2", "a=fmtp:111 cbr=1"),
            MediaSdp.withConstantBitrateOpus(sdp("m=audio 9 x 111", "a=rtpmap:111 opus/48000/2")),
        )
        assertEquals(
            sdp("a=rtpmap:111 opus/48000/2", "a=fmtp:111 useinbandfec=1;cbr=1"),
            MediaSdp.withConstantBitrateOpus(sdp("a=rtpmap:111 opus/48000/2", "a=fmtp:111 cbr=0;useinbandfec=1")),
        )
    }

    @Test
    fun profilesSetEveryOpusParameterAndDtxIsAlwaysOff() {
        val input = sdp("m=audio 9 x 111", "a=rtpmap:111 opus/48000/2", "a=fmtp:111 minptime=10;usedtx=1;stereo=1")
        assertEquals(
            sdp(
                "m=audio 9 x 111",
                "a=rtpmap:111 opus/48000/2",
                "a=fmtp:111 minptime=10;cbr=1;usedtx=0;useinbandfec=1;maxaveragebitrate=24000;stereo=0;" +
                    "sprop-stereo=0;maxplaybackrate=16000",
            ),
            MediaSdp.withOpusProfile(input, AudioProfile.DataSaver),
        )
        val stereo = MediaSdp.withOpusProfile(input, AudioProfile.HighFidelity)
        assertTrue(stereo.contains("maxaveragebitrate=128000;stereo=1;sprop-stereo=1\r\n"))
        assertFalse(stereo.contains("maxplaybackrate"))
        assertEquals("idempotent", stereo, MediaSdp.withOpusProfile(stereo, AudioProfile.HighFidelity))
        AudioProfile.entries.forEach { profile ->
            val output = MediaSdp.withOpusProfile(input, profile)
            assertTrue(output.contains("cbr=1;usedtx=0;"))
            assertFalse(output.contains("usedtx=1"))
        }
    }

    /** Security review L1: a leading zero must not hide an Opus payload from the rules. */
    @Test
    fun aLeadingZeroInThePayloadTypeCannotDodgeTheRules() {
        val input = sdp("m=audio 9 x 111", "a=rtpmap:111 opus/48000/2", "a=fmtp:0111 cbr=0;usedtx=1")
        val output = MediaSdp.withSendingRules(input)
        assertTrue(output, output.contains("a=fmtp:0111 cbr=1;usedtx=0"))
        assertFalse(output.contains("usedtx=1"))
    }

    @Test
    fun audioMustLeadWithOpus() {
        assertTrue(MediaSdp.audioLeadsWithOpus(sdp(*audio)))
        assertTrue(MediaSdp.audioLeadsWithOpus(sdp("m=audio 9 x 0111", "a=rtpmap:111 opus/48000/2")))
        assertTrue(MediaSdp.audioLeadsWithOpus(sdp("m=video 9 x 96", "a=rtpmap:96 VP8/90000"))) // No audio at all.
        assertFalse(MediaSdp.audioLeadsWithOpus(sdp("m=audio 9 x 63 111", "a=rtpmap:111 opus/48000/2")))
        assertFalse(MediaSdp.audioLeadsWithOpus(sdp("m=audio 9 x 0", "a=rtpmap:0 PCMU/8000")))
        assertFalse(MediaSdp.audioLeadsWithOpus(sdp("m=audio 9 x", "a=rtpmap:111 opus/48000/2")))
        assertFalse(MediaSdp.audioLeadsWithOpus(sdp("m=audio 9 x 999", "a=rtpmap:999 opus/48000/2")))
    }

    /** Security review L4: the partner's own receive preferences survive; only the protection rules are forced. */
    @Test
    fun thePartnersDescriptionKeepsItsPreferences() {
        val input = sdp(
            "m=audio 9 x 111",
            "a=rtpmap:111 opus/48000/2",
            "a=fmtp:111 maxaveragebitrate=96000;stereo=1;usedtx=1",
        )
        assertEquals(
            sdp(
                "m=audio 9 x 111",
                "a=rtpmap:111 opus/48000/2",
                "a=fmtp:111 maxaveragebitrate=96000;stereo=1;cbr=1;usedtx=0",
            ),
            MediaSdp.withSendingRules(input),
        )
    }

    @Test
    fun descriptionsWithoutOpusAreReturnedUnchanged() {
        val input = "v=0\nm=video 9 x 96\na=rtpmap:96 VP8/90000\n"
        assertEquals(input, MediaSdp.withConstantBitrateOpus(input))
        assertEquals("", MediaSdp.withConstantBitrateOpus(""))
    }
}
