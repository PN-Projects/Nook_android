package nook.feature.call.byhand

import nook.core.common.error.ErrorCode
import nook.core.protocol.signaling.ManualCode
import nook.core.protocol.signaling.SignalingEnvelope
import nook.core.rtc.CallView
import nook.core.rtc.PeerState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** ADR-116: what the call screen shows by hand, the refusal wording, and that every code fits a readable QR code. */
class ByHandPresentationTest {
    @Test
    fun `the exchange shows only for a call by hand that has not connected`() {
        listOf(PeerState.Preparing, PeerState.Signaling, PeerState.Connecting).forEach { state ->
            assertTrue(CallView(state = state, byHand = true).showsByHand())
            assertFalse(CallView(state = state, byHand = false).showsByHand())
        }
        listOf(PeerState.Idle, PeerState.Connected, PeerState.Degraded, PeerState.Failed).forEach { state ->
            assertFalse(CallView(state = state, byHand = true).showsByHand())
        }
    }

    @Test
    fun `every refusal of the opener has words a person can act on`() {
        assertEquals(CodeProblem.TooOld, CodeProblem.of(ErrorCode.SIGNALING_TIMESTAMP_IMPLAUSIBLE))
        assertEquals(CodeProblem.TooOld, CodeProblem.of(ErrorCode.SIGNALING_TIMESTAMP_OUT_OF_WINDOW))
        assertEquals(CodeProblem.AlreadyUsed, CodeProblem.of(ErrorCode.SIGNALING_REPLAY_REJECTED))
        assertEquals(CodeProblem.NotFromPartner, CodeProblem.of(ErrorCode.SIGNALING_UNKNOWN_SENDER))
        assertEquals(CodeProblem.NotFromPartner, CodeProblem.of(ErrorCode.SIGNALING_SIGNATURE_INVALID))
        assertEquals(CodeProblem.Damaged, CodeProblem.of(ErrorCode.PROTOCOL_MALFORMED))
        assertEquals(CodeProblem.Damaged, CodeProblem.of(ErrorCode.PROTOCOL_OVERSIZE))
        assertEquals(CodeProblem.WrongStep, CodeProblem.of(ErrorCode.PROTOCOL_INVALID_FIELD))
        // A partner-signed code that fails to open is a security event, never "another step" (review L-3).
        assertEquals(CodeProblem.Unsafe, CodeProblem.of(ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID))
        assertEquals(CodeProblem.Unavailable, CodeProblem.of(ErrorCode.SIGNALING_ALL_BROKERS_DOWN))
        // A code the call has not answered for yet is still being checked, never "already used" (round 2, L-2).
        assertEquals(CodeProblem.StillChecking, CodeProblem.of(ErrorCode.SIGNALING_WAIT_TIMEOUT))
    }

    @Test
    fun `parts turn slower than three times a second`() {
        assertTrue(1_000.0 / CodeQr.partMillis(reduceMotion = false) < 3.0)
        assertTrue(CodeQr.partMillis(reduceMotion = true) > CodeQr.partMillis(reduceMotion = false))
    }

    @Test
    fun `every part of the largest code is a QR code of at most version 21`() {
        val envelope = ByteArray(SignalingEnvelope.MAX_FRAME_SIZE).also { Random(1).nextBytes(it) }
        val sealed = SignalingEnvelope.MAX_FRAME_SIZE - SignalingEnvelope.HEADER_SIZE - SignalingEnvelope.SIGNATURE_SIZE
        envelope[43] = (sealed ushr 8).toByte()
        envelope[44] = sealed.toByte()
        val parts = ManualCode.qrTexts(envelope)
        assertEquals(25, parts.size)
        parts.forEach { part ->
            val modules = CodeQr.encode(part) ?: throw AssertionError("a part does not fit a QR code")
            // Version v has 17 + 4v modules a side: version 21 is 101.
            assertTrue("${modules.size}", modules.size <= 101)
        }
    }
}
