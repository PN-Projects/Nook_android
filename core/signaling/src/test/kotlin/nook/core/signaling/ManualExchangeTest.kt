@file:OptIn(ExperimentalCoroutinesApi::class)

package nook.core.signaling

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.WireBytes
import nook.core.protocol.signaling.DecodedSignal
import nook.core.protocol.signaling.FingerprintAlgorithm
import nook.core.protocol.signaling.IceCandidate
import nook.core.protocol.signaling.ManualCode
import nook.core.protocol.signaling.ManualCodeAssembler
import nook.core.protocol.signaling.SessionDescription
import nook.core.protocol.signaling.SignalingBodies
import nook.core.protocol.signaling.SignalingEnvelope
import nook.core.protocol.signaling.SignalingMessage
import nook.core.protocol.text.Base32
import nook.core.signaling.manual.ManualExchange
import nook.core.signaling.manual.ManualOutbound
import nook.core.testing.FakeClock
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * ADR-116: manual signaling between two phones through the real sealer and opener. A code is exactly a broker's
 * envelope: tampered, replayed, stale, foreign or misdirected codes are refused with the opener's own errors, and the
 * sizes stay within the documented bounds.
 */
class ManualExchangeTest {
    private val couple = Couple()

    /** One side's exchange, with its own keyring (sealer and opener share it, as a listening period's do). */
    private inner class Side(
        test: TestScope,
        alice: Boolean,
        offerer: Boolean,
        val clock: SchedulerClock = SchedulerClock(test.testScheduler, FakeClock.DEFAULT_START_MILLIS),
    ) {
        private val keyring = if (alice) couple.aliceKeyring() else couple.bobKeyring()
        val opener = SignalingOpener(keyring, clock)
        val sealer = SignalingSealer(keyring, SeededRandomSource(if (alice) 11 else 12))

        /** What the exchange counted in the listening statistics (review L-5). */
        val refusals = ArrayList<ErrorCode>()
        val exchange =
            ManualExchange(sealer, opener, clock, test.backgroundScope, offerer, rejected = { refusals += it })
    }

    private val nonce = SessionNonce.random(SeededRandomSource(5))

    private fun sdp(sections: Int = 2): String = buildString {
        append("v=0\r\no=- 1 2 IN IP4 127.0.0.1\r\ns=-\r\nt=0 0\r\na=group:BUNDLE")
        repeat(sections) { append(" $it") }
        append("\r\na=fingerprint:sha-256 ").append(List(32) { "AB" }.joinToString(":")).append("\r\n")
        repeat(sections) {
            append("m=audio 9 UDP/TLS/RTP/SAVPF 111\r\nc=IN IP4 0.0.0.0\r\na=ice-ufrag:abcd\r\na=mid:$it\r\n")
        }
    }

    private fun description(sdp: String = sdp(), restart: Boolean = false) =
        SessionDescription(restart, FingerprintAlgorithm.Sha256, WireBytes.of(ByteArray(32) { 0xAB.toByte() }), sdp)

    private fun candidate(index: Int, mid: String = "0") =
        IceCandidate(mid, 0, "candidate:$index 1 udp 2122260223 192.0.2.$index 4000 typ host")

    private fun ready(side: Side): ManualOutbound.Ready =
        side.exchange.outbound.value as? ManualOutbound.Ready ?: throw AssertionError("${side.exchange.outbound.value}")

    private fun TestScope.offerCode(offerer: Side, candidates: Int = 2): String {
        offerer.exchange.stage(SignalingMessage.Offer(description()), nonce).value()
        offerer.exchange.stage(SignalingMessage.Candidates(List(candidates) { candidate(it) }), nonce).value()
        offerer.exchange.stage(SignalingMessage.CandidateEnd, nonce).value()
        runCurrent()
        return ready(offerer).text
    }

    @Test
    fun `an offer and an answer round-trip through the real verification`() = runTest {
        val alice = Side(this, alice = true, offerer = true)
        val bob = Side(this, alice = false, offerer = false)
        val offer = bob.exchange.open(offerCode(alice)).value()
        val offered = (offer.signal as DecodedSignal.Message).message as SignalingMessage.Offer
        assertEquals(nonce, offer.sessionNonce)
        // No trickle: the candidates are in the description itself.
        assertEquals(2, offered.description.sdp.lines().count { it.startsWith("a=candidate:") })
        assertEquals(description().fingerprint, offered.description.fingerprint)

        bob.exchange.stage(SignalingMessage.Answer(description()), offer.sessionNonce).value()
        bob.exchange.stage(SignalingMessage.CandidateEnd, offer.sessionNonce).value()
        runCurrent()
        val answer = alice.exchange.open(ready(bob).text).value()
        assertTrue((answer.signal as DecodedSignal.Message).message is SignalingMessage.Answer)
        assertEquals(nonce, answer.sessionNonce)
    }

    @Test
    fun `the QR parts carry the same envelope as the text`() = runTest {
        val alice = Side(this, alice = true, offerer = true)
        val bob = Side(this, alice = false, offerer = false)
        offerCode(alice)
        val assembler = ManualCodeAssembler()
        val parts = ready(alice).qr
        assertTrue("an offer needs parts", parts.size > 1)
        // Read in any order, with repeats, as a camera does.
        val order = parts.indices.reversed() + parts.indices
        var complete: ManualCodeAssembler.Result.Complete? = null
        for (index in order) {
            val result = assembler.offer(parts[index])
            if (result is ManualCodeAssembler.Result.Complete) {
                complete = result
                break
            }
        }
        val opened = bob.exchange.openEnvelope(requireNotNull(complete).envelope).value()
        assertEquals(nonce, opened.sessionNonce)
    }

    @Test
    fun `gathering ends after its timeout without CandidateEnd`() = runTest {
        val alice = Side(this, alice = true, offerer = true)
        alice.exchange.stage(SignalingMessage.Offer(description()), nonce).value()
        alice.exchange.stage(SignalingMessage.Candidates(listOf(candidate(1))), nonce).value()
        assertEquals(ManualOutbound.Gathering, alice.exchange.outbound.value)
        advanceTimeBy(ManualExchange.DEFAULT_GATHER_TIMEOUT + 1.seconds)
        runCurrent()
        ready(alice)
        // Sealed: a late candidate is not sent.
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            alice.exchange.stage(SignalingMessage.Candidates(listOf(candidate(2))), nonce).code(),
        )
    }

    @Test
    fun `a tampered code is refused`() = runTest {
        val alice = Side(this, alice = true, offerer = true)
        val bob = Side(this, alice = false, offerer = false)
        val text = offerCode(alice)
        // A changed character fails the checksum before anything is read.
        val flipped = text.substring(0, 200) + (if (text[200] == 'A') 'B' else 'A') + text.substring(201)
        assertEquals(ErrorCode.PROTOCOL_MALFORMED, bob.exchange.open(flipped).code())
        // A changed envelope with a recomputed checksum (anyone can compute it) fails the signature.
        val envelope = ManualCode.parseText(text).value()
        envelope[SignalingEnvelope.HEADER_SIZE + 30] = (envelope[SignalingEnvelope.HEADER_SIZE + 30] + 1).toByte()
        assertEquals(ErrorCode.SIGNALING_SIGNATURE_INVALID, bob.exchange.open(ManualCode.toText(envelope)).code())
        // The genuine code still works afterwards: a forgery consumes nothing.
        bob.exchange.open(text).value()
    }

    @Test
    fun `a replayed code is refused`() = runTest {
        val alice = Side(this, alice = true, offerer = true)
        val bob = Side(this, alice = false, offerer = false)
        val text = offerCode(alice)
        bob.exchange.open(text).value()
        assertEquals(ErrorCode.SIGNALING_REPLAY_REJECTED, bob.exchange.open(text).code())
    }

    @Test
    fun `a stale code is refused`() = runTest {
        val alice = Side(this, alice = true, offerer = true)
        val bob = Side(this, alice = false, offerer = false)
        val text = offerCode(alice)
        advanceTimeBy(ClockSkew.DEFAULT_WINDOW_MILLIS + ClockSkew.DEFAULT_MAX_SKEW_MILLIS + 1_000)
        assertEquals(ErrorCode.SIGNALING_TIMESTAMP_IMPLAUSIBLE, bob.exchange.open(text).code())
    }

    @Test
    fun `a code from anyone but the partner, or my own code, is refused`() = runTest {
        val alice = Side(this, alice = true, offerer = true)
        val text = offerCode(alice)
        // Alice reads her own code: it is not from her partner.
        val own = Side(this, alice = true, offerer = false)
        assertEquals(ErrorCode.SIGNALING_UNKNOWN_SENDER, own.exchange.open(text).code())
        // A stranger's phone cannot open it either.
        val stranger = Couple(seed = 40)
        val strangerKeyring = SignalingKeyring.create(
            stranger.alice,
            couple.alice.signing.publicKey,
            couple.alice.agreement.publicKey,
        ).value()
        val strangerSide = ManualExchange(
            SignalingSealer(strangerKeyring, SeededRandomSource(1)),
            SignalingOpener(strangerKeyring, SchedulerClock(testScheduler)),
            SchedulerClock(testScheduler),
            backgroundScope,
            offerer = false,
        )
        assertEquals(ErrorCode.SIGNALING_UNKNOWN_SENDER, strangerSide.open(text).code())
    }

    @Test
    fun `each side accepts only the description it waits for`() = runTest {
        val alice = Side(this, alice = true, offerer = true)
        val bob = Side(this, alice = false, offerer = true)
        // Bob is (wrongly) an offerer too: an Offer is not what an offerer waits for. Verified, so its counter is used.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, bob.exchange.open(offerCode(alice)).code())
        // Nothing but the role's description is staged, and never a restart.
        val fresh = Side(this, alice = true, offerer = true)
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            fresh.exchange.stage(SignalingMessage.Answer(description()), nonce).code(),
        )
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            fresh.exchange.stage(SignalingMessage.Offer(description(restart = true)), nonce).code(),
        )
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            fresh.exchange.stage(SignalingMessage.CandidateEnd, nonce).code(),
        )
    }

    @Test
    fun `codes stay within the documented size bounds`() = runTest {
        val alice = Side(this, alice = true, offerer = true)
        // The largest description with as many candidates as are taken.
        val filler = "a=x-filler:" + "f".repeat(80) + "\r\n"
        var big = sdp(1)
        while (big.length + filler.length < SignalingBodies.MAX_SDP_BYTES - 200) big += filler
        alice.exchange.stage(SignalingMessage.Offer(description(big)), nonce).value()
        alice.exchange.stage(SignalingMessage.Candidates(List(16) { candidate(it) }), nonce).value()
        alice.exchange.stage(SignalingMessage.Candidates(List(16) { candidate(it + 16) }), nonce).value()
        alice.exchange.stage(SignalingMessage.CandidateEnd, nonce).value()
        runCurrent()
        val code = ready(alice)
        val envelope = ManualCode.parseText(code.text).value()
        assertEquals(SignalingEnvelope.MAX_FRAME_SIZE, envelope.size)
        assertTrue(code.text.length <= ManualCode.PREFIX.length + 19_906)
        assertTrue(code.qr.size <= ManualCode.MAX_PARTS)
        assertTrue(code.qr.all { it.length <= ManualCode.MAX_PART_INPUT_LENGTH })
        val bob = Side(this, alice = false, offerer = false)
        val opened = bob.exchange.open(code.text).value().signal as DecodedSignal.Message
        val sdp = (opened.message as SignalingMessage.Offer).description.sdp
        assertTrue(sdp.toByteArray().size <= SignalingBodies.MAX_SDP_BYTES)
        assertTrue(sdp.lines().count { it.startsWith("a=candidate:") } <= SignalingBodies.MAX_CANDIDATES)
        // Input past the bound is refused before it is read.
        assertEquals(
            ErrorCode.PROTOCOL_OVERSIZE,
            bob.exchange.open(ManualCode.PREFIX + "A".repeat(ManualCode.MAX_INPUT_LENGTH)).code(),
        )
        assertTrue(Base32.isEncoded(code.text.removePrefix(ManualCode.PREFIX).lowercase()))
    }

    @Test
    fun `a closed exchange stages and opens nothing`() = runTest {
        val alice = Side(this, alice = true, offerer = true)
        val text = offerCode(alice)
        val bob = Side(this, alice = false, offerer = false)
        bob.exchange.close()
        assertEquals(ErrorCode.SIGNALING_ALL_BROKERS_DOWN, bob.exchange.open(text).code())
        assertTrue(bob.exchange.stage(SignalingMessage.Answer(description()), nonce) is Outcome.Failure)
    }

    @Test
    fun `a code read by hand does not bend the learned skew`() = runTest {
        val alice = Side(this, alice = true, offerer = true)
        val bob = Side(this, alice = false, offerer = false)
        val text = offerCode(alice)
        // Read 90 seconds after it was sealed: still fresh, but its age says nothing about Alice's clock (L-3b).
        advanceTimeBy(90_000)
        bob.exchange.open(text).value()
        assertEquals(0L, bob.opener.learnedSkewMillis)
        // The same delay on a broker frame is learned, as before.
        val frame = alice.sealer.seal(SignalingMessage.Nudge, nonce, alice.clock.nowEpochMillis()).value()
        advanceTimeBy(90_000)
        bob.opener.open(frame).value()
        assertTrue("${bob.opener.learnedSkewMillis}", bob.opener.learnedSkewMillis < 0)
    }

    @Test
    fun `only the parser's and the opener's refusals are counted`() = runTest {
        val alice = Side(this, alice = true, offerer = true)
        val bob = Side(this, alice = false, offerer = false)
        val text = offerCode(alice)
        val flipped = text.substring(0, 200) + (if (text[200] == 'A') 'B' else 'A') + text.substring(201)
        assertEquals(ErrorCode.PROTOCOL_MALFORMED, bob.exchange.open(flipped).code())
        bob.exchange.open(text).value()
        assertEquals(ErrorCode.SIGNALING_REPLAY_REJECTED, bob.exchange.open(text).code())
        assertEquals(listOf(ErrorCode.PROTOCOL_MALFORMED, ErrorCode.SIGNALING_REPLAY_REJECTED), bob.refusals)
        // A verified code of another step is no refused frame, and neither is a read after the exchange closed.
        val wrong = Side(this, alice = false, offerer = true)
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, wrong.exchange.open(offerCode(Side(this, true, true))).code())
        assertEquals(emptyList<ErrorCode>(), wrong.refusals)
        bob.exchange.close()
        assertEquals(ErrorCode.SIGNALING_ALL_BROKERS_DOWN, bob.exchange.open(flipped).code())
        assertEquals(2, bob.refusals.size)
    }
}
