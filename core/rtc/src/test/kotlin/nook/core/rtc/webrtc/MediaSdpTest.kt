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

    @Test
    fun descriptionsWithoutOpusAreReturnedUnchanged() {
        val input = "v=0\nm=video 9 x 96\na=rtpmap:96 VP8/90000\n"
        assertEquals(input, MediaSdp.withConstantBitrateOpus(input))
        assertEquals("", MediaSdp.withConstantBitrateOpus(""))
    }
}
