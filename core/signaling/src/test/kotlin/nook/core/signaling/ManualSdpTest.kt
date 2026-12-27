package nook.core.signaling

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.list
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.protocol.signaling.IceCandidate
import nook.core.protocol.signaling.SignalingBodies
import nook.core.signaling.manual.ManualSdp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-116: candidates fold into the description by mid, never inject a line, and respect the size bounds. */
class ManualSdpTest {
    private val sdp = "v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\na=fingerprint:sha-256 AB:CD\r\n" +
        "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=ice-ufrag:u1\r\na=mid:a\r\n" +
        "m=video 9 UDP/TLS/RTP/SAVPF 96\r\na=ice-ufrag:u1\r\na=mid:v\r\n" +
        "m=application 9 UDP/DTLS/SCTP webrtc-datachannel\r\na=mid:d\r\n"

    private fun host(i: Int, mid: String = "a", index: Int = 0) =
        IceCandidate(mid, index, "candidate:$i 1 udp 2122260223 192.0.2.$i 4000 typ host")

    @Test
    fun `candidates land at the end of their own media section`() {
        val merged = ManualSdp.withCandidates(sdp, listOf(host(1, "v"), host(2, "a"), host(3, "nomid", index = 2)))
        val lines = merged.split("\r\n")
        assertEquals("a=candidate:2 1 udp 2122260223 192.0.2.2 4000 typ host", lines[lines.indexOf("a=mid:a") + 1])
        assertEquals("a=candidate:1 1 udp 2122260223 192.0.2.1 4000 typ host", lines[lines.indexOf("a=mid:v") + 1])
        // No mid match: the m-line index decides.
        assertEquals("a=candidate:3 1 udp 2122260223 192.0.2.3 4000 typ host", lines[lines.indexOf("a=mid:d") + 1])
        // The session-level lines and the fingerprint are untouched.
        assertTrue(merged.startsWith(sdp.substringBefore("m=audio")))
        assertTrue(merged.endsWith("\r\n"))
    }

    @Test
    fun `a line break or a foreign line is never injected`() {
        val evil = IceCandidate("a", 0, "candidate:1 1 udp 1 192.0.2.1 1 typ host\r\na=fingerprint:sha-256 00")
        val notCandidate = IceCandidate("a", 0, "fingerprint:sha-256 00")
        val nowhere = IceCandidate("x", 9, "candidate:2 1 udp 1 192.0.2.2 1 typ host")
        assertEquals(sdp, ManualSdp.withCandidates(sdp, listOf(evil, notCandidate, nowhere)))
        assertEquals("no media sections", "v=0\r\n", ManualSdp.withCandidates("v=0\r\n", listOf(host(1))))
    }

    @Test
    fun `at most 16 candidates and never past the description bound`() = runTest {
        val config = PropTestConfig(seed = 20_261_227L, iterations = 200)
        checkAll(config, Arb.list(Arb.int(1..250), 0..40), Arb.string(0..9_800)) { hosts, filler ->
            val base = sdp + "a=x:" + filler.filter { it.code in 0x21..0x7E } + "\r\n"
            val merged = ManualSdp.withCandidates(base, hosts.map { host(it, listOf("a", "v", "d")[it % 3]) })
            val added = merged.split("\r\n").count { it.startsWith("a=candidate:") }
            assertTrue(added <= SignalingBodies.MAX_CANDIDATES)
            assertTrue(added <= hosts.size)
            val within = base.toByteArray().size <= SignalingBodies.MAX_SDP_BYTES
            if (within) assertTrue(merged.toByteArray().size <= SignalingBodies.MAX_SDP_BYTES)
            // Removing the added lines gives back the original description.
            assertEquals(base, merged.split("\r\n").filterNot { it.startsWith("a=candidate:") }.joinToString("\r\n"))
        }
    }
}
