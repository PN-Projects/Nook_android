package nook.core.protocol

import nook.core.common.result.Outcome
import nook.core.protocol.pairing.PairAbortReason
import nook.core.protocol.pairing.PairingEnvelope
import nook.core.protocol.pairing.PairingHeader
import nook.core.protocol.pairing.PairingMessage
import nook.core.protocol.signaling.ByeReason
import nook.core.protocol.signaling.DecodedSignal
import nook.core.protocol.signaling.FingerprintAlgorithm
import nook.core.protocol.signaling.HelloIntent
import nook.core.protocol.signaling.IceCandidate
import nook.core.protocol.signaling.SessionDescription
import nook.core.protocol.signaling.SignalingBodies
import nook.core.protocol.signaling.SignalingEnvelope
import nook.core.protocol.signaling.SignalingHeader
import nook.core.protocol.signaling.SignalingMessage
import nook.core.protocol.signaling.SignalingPlaintext
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Golden frame corpus for version 1.0 (PROTOCOL.md section 10; TESTING_STRATEGY.md section 2). The hex strings were
 * computed independently with Python's struct module from the PROTOCOL.md tables, not by this code. Every future
 * build must decode them to the same values and encode the values to the same bytes. Never edit an entry: add new
 * ones for new minor versions.
 */
class GoldenCorpusTest {
    private val candidateLine = "candidate:1 1 udp 2122260223 192.0.2.1 54321 typ host"

    private val sessionNonce = WireBytes.of(ByteArray(16) { 0x33 })

    private val bodies: List<Pair<SignalingMessage, String>> = listOf(
        SignalingMessage.Hello(HelloIntent.Connect) to "01",
        SignalingMessage.Hello(HelloIntent.Reconnect) to "02",
        SignalingMessage.Offer(
            SessionDescription(
                true,
                FingerprintAlgorithm.Sha256,
                WireBytes.of(ByteArray(32) { it.toByte() }),
                "v=0\r\n",
            ),
        ) to "0101000102030405060708090a0b0c0d0e0f101112131415161718191a1b1c1d1e1f0005763d300d0a",
        SignalingMessage.Candidates(listOf(IceCandidate("0", 0, candidateLine))) to
            "01013000003563616e6469646174653a3120312075647020" +
            "32313232323630323233203139322e302e322e312035343332312074797020686f7374",
        SignalingMessage.CandidateEnd to "",
        SignalingMessage.Bye(ByeReason.Declined) to "03",
        SignalingMessage.Nudge to "",
    )

    @Test
    fun `signaling bodies match the frozen corpus in both directions`() {
        bodies.forEach { (message, hex) ->
            assertEquals(message.type.name, hex, SignalingBodies.encode(message).success().toHex())
            assertEquals(
                DecodedSignal.Message(message),
                SignalingBodies.decode(message.type.id, hex.fromHex(), 0).success()
            )
            val content = "33".repeat(16) + "0102030405060708" + "%02x".format(message.type.id) + hex
            assertEquals(
                content,
                SignalingBodies.encodePlaintext(sessionNonce, 0x0102030405060708, message).success().toHex(),
            )
            assertEquals(
                SignalingPlaintext(sessionNonce, 0x0102030405060708, DecodedSignal.Message(message)),
                SignalingBodies.decodePlaintext(content.fromHex(), 0).success(),
            )
        }
    }

    @Test
    fun `envelope headers match the frozen corpus`() {
        val header = SignalingHeader(
            senderTag = WireBytes.of(ByteArray(16) { 0x11 }),
            timestampMillis = 1_767_225_600_000,
            frameSalt = WireBytes.of(ByteArray(16) { 0x22 }),
            sealedLength = 296,
        )
        val expected = "01000111111111111111111111111111111111" +
            "0000019b76daa800222222222222222222222222222222220128"
        assertEquals(expected, SignalingEnvelope.encodeHeader(header).toHex())
        val pairing = PairingEnvelope.encodeHeader(PairingHeader(3, 1_767_225_600_000))
        assertEquals("01001000000000000000030000019b76daa8000128", pairing.toHex())
    }

    @Test
    fun `pairing bodies match the frozen corpus`() {
        val init = PairingMessage.PairInit(blob(0xA1, 32), blob(0xB2, 32), blob(0xC3, 32), blob(0xD4, 32))
        val expected = "a1".repeat(32) + "b2".repeat(32) + "c3".repeat(32) + "d4".repeat(32)
        assertEquals(expected, PairingEnvelope.encodeBody(init).success().toHex())
        assertEquals(
            "01",
            PairingEnvelope.encodeBody(PairingMessage.PairAbort(PairAbortReason.SasMismatch)).success().toHex()
        )
        assertEquals(init, PairingEnvelope.decodeBody(16, expected.fromHex()).success())
        assertEquals("10$expected", PairingEnvelope.encodeTyped(init).success().toHex())
        assertEquals(init, PairingEnvelope.decodeTyped("10$expected".fromHex()).success())
    }

    private fun blob(value: Int, size: Int) = WireBytes.of(ByteArray(size) { value.toByte() })

    private fun <T> Outcome<T>.success(): T =
        (this as? Outcome.Success)?.value ?: throw AssertionError("expected success: $this")
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

internal fun String.fromHex(): ByteArray = ByteArray(length / 2) { substring(it * 2, it * 2 + 2).toInt(16).toByte() }
