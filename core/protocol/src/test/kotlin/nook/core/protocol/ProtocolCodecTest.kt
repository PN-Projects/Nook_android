package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.constant
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.errorOrNull
import nook.core.common.result.getOrNull
import nook.core.protocol.pairing.PairingEnvelope
import nook.core.protocol.pairing.PairingHeader
import nook.core.protocol.signaling.DecodedSignal
import nook.core.protocol.signaling.FingerprintAlgorithm
import nook.core.protocol.signaling.IceCandidate
import nook.core.protocol.signaling.SessionDescription
import nook.core.protocol.signaling.SignalingBodies
import nook.core.protocol.signaling.SignalingEnvelope
import nook.core.protocol.signaling.SignalingHeader
import nook.core.protocol.signaling.SignalingMessage
import nook.core.protocol.text.Base32
import nook.core.protocol.text.StrictUtf8
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolCodecTest {
    private val config = PropTestConfig(seed = 20_261_221L, iterations = 500)

    private fun Outcome<*>.code(): ErrorCode? = errorOrNull()?.code

    private fun <T> Outcome<T>.value(): T =
        (this as? Outcome.Success)?.value ?: throw AssertionError("expected success: $this")

    @Test
    fun `every signaling body round-trips and its padded form unpads exactly`() = runTest {
        checkAll(config, Generators.signaling) { message ->
            val body = SignalingBodies.encode(message).value()
            val decoded = SignalingBodies.decode(message.type.id, body, ProtocolVersion.MINOR).value()
            assertEquals(DecodedSignal.Message(message), decoded)
            val nonce = WireBytes.of(ByteArray(SignalingEnvelope.SESSION_NONCE_SIZE) { it.toByte() })
            val content = SignalingBodies.encodePlaintext(nonce, Long.MAX_VALUE, message).value()
            assertEquals(message.type.id, content[SignalingEnvelope.SESSION_NONCE_SIZE + 8].toInt())
            val plaintext = SignalingBodies.decodePlaintext(content, ProtocolVersion.MINOR).value()
            assertEquals(nonce, plaintext.sessionNonce)
            assertEquals(Long.MAX_VALUE, plaintext.counter)
            assertEquals(decoded, plaintext.signal)
            val padded = SignalingEnvelope.padding.pad(body).value()
            assertTrue(SignalingEnvelope.padding.isBucket(padded.size))
            assertArrayEquals(body, SignalingEnvelope.padding.unpad(padded).value())
        }
    }

    @Test
    fun `every pairing body round-trips and fits the single bucket`() = runTest {
        checkAll(config, Generators.pairing) { message ->
            val body = PairingEnvelope.encodeBody(message).value()
            assertEquals(message, PairingEnvelope.decodeBody(message.type.id, body).value())
            val typed = PairingEnvelope.encodeTyped(message).value()
            assertEquals(message, PairingEnvelope.decodeTyped(typed).value())
            assertEquals(256, PairingEnvelope.padding.pad(typed).value().size)
        }
    }

    @Test
    fun `envelope headers round-trip through assemble and parse`() = runTest {
        val sealedSizes = listOf(256, 1024, 4096, 12_288).map { it + SignalingEnvelope.SEAL_OVERHEAD }
        checkAll(
            config,
            Generators.timestamp,
            Arb.int(0..3),
        ) { ts, bucket ->
            val sealedLength = sealedSizes[bucket]
            val header = SignalingHeader(
                WireBytes.of(ByteArray(16) { 7 }),
                ts,
                WireBytes.of(ByteArray(16) { 9 }),
                sealedLength,
            )
            val sealed = ByteArray(sealedLength) { it.toByte() }
            val signature = ByteArray(64) { 3 }
            val frame = SignalingEnvelope.assemble(SignalingEnvelope.encodeHeader(header), sealed, signature)
            val parsed = SignalingEnvelope.parse(frame).value()
            assertEquals(ts, parsed.header.timestampMillis)
            assertEquals(WireBytes.of(ByteArray(16) { 9 }), parsed.header.frameSalt)
            assertEquals(SignalingEnvelope.FRAME_KIND, frame[2].toInt())
            assertArrayEquals(sealed, parsed.sealed())
            assertArrayEquals(signature, parsed.signature())
            assertArrayEquals(frame.copyOfRange(0, frame.size - 64), parsed.signedBytes())
        }
        checkAll(config, Generators.counter, Generators.timestamp) { counter, ts ->
            val header = PairingEnvelope.encodeHeader(PairingHeader(counter, ts))
            val parsed = PairingEnvelope.parse(
                PairingEnvelope.assemble(header, ByteArray(PairingEnvelope.SEALED_SIZE))
            ).value()
            assertEquals(counter, parsed.header.counter)
            assertEquals(317, PairingEnvelope.FRAME_SIZE)
        }
    }

    @Test
    fun `envelope parse rejects every structural violation with its own code`() {
        val good = validFrame()
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, SignalingEnvelope.parse(ByteArray(0)).code())
        assertEquals(
            ErrorCode.PROTOCOL_OVERSIZE,
            SignalingEnvelope.parse(ByteArray(SignalingEnvelope.MAX_FRAME_SIZE + 1)).code()
        )
        assertEquals(
            ErrorCode.PROTOCOL_UNSUPPORTED_VERSION,
            SignalingEnvelope.parse(good.copyOf().also { it[0] = 2 }).code()
        )
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, SignalingEnvelope.parse(good.copyOf(good.size - 1)).code())
        assertEquals(ErrorCode.PROTOCOL_TRAILING_BYTES, SignalingEnvelope.parse(good + byteArrayOf(0)).code())
        // Byte 2 is the frame kind; a pairing frame or anything else is not a signaling frame.
        assertEquals(
            ErrorCode.PROTOCOL_UNKNOWN_TYPE,
            SignalingEnvelope.parse(good.copyOf().also { it[2] = PairingEnvelope.FRAME_KIND.toByte() }).code(),
        )
        val pairing = PairingEnvelope.assemble(
            PairingEnvelope.encodeHeader(PairingHeader(1, 1)),
            ByteArray(PairingEnvelope.SEALED_SIZE),
        )
        assertEquals(
            ErrorCode.PROTOCOL_UNKNOWN_TYPE,
            PairingEnvelope.parse(pairing.copyOf().also { it[2] = SignalingEnvelope.FRAME_KIND.toByte() }).code(),
        )
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, SignalingBodies.decodePlaintext(ByteArray(0), 0).code())
        assertEquals(
            "a session nonce and counter without a type id",
            ErrorCode.PROTOCOL_TRUNCATED,
            SignalingBodies.decodePlaintext(ByteArray(SignalingEnvelope.SESSION_NONCE_SIZE + 8), 0).code(),
        )
        val prefix = SignalingEnvelope.SESSION_NONCE_SIZE + 9
        assertEquals(
            "counter zero",
            ErrorCode.PROTOCOL_INVALID_FIELD,
            SignalingBodies.decodePlaintext(ByteArray(prefix).also { it[prefix - 1] = 7 }, 0).code(),
        )
        assertEquals(
            "counter with the sign bit set",
            ErrorCode.PROTOCOL_INVALID_FIELD,
            SignalingBodies.plaintextCounter(
                ByteArray(prefix).also { it[SignalingEnvelope.SESSION_NONCE_SIZE] = 0x80.toByte() },
            ).code(),
        )
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, PairingEnvelope.decodeTyped(ByteArray(0)).code())
        // Zero timestamp, and one above 2^53. (The counter is sealed, so the header has none to check.)
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            SignalingEnvelope.parse(good.copyOf().also { it.fill(0, 19, 27) }).code(),
        )
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            SignalingEnvelope.parse(good.copyOf().also { it[19] = 0x01 }).code(),
        )
        // A sealed length that is not a padding bucket, and one claiming more than the frame holds.
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            SignalingEnvelope.parse(
                good.copyOf().also {
                    it[44] = (it[44] + 1).toByte()
                }
            ).code()
        )
        val claimsLarger = good.copyOf().also {
            it[43] = 0x04
            it[44] = 0x28
        } // 1064 = 1024 + 40
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, SignalingEnvelope.parse(claimsLarger).code())
    }

    @Test
    fun `body decoders reject adversarial fields`() {
        fun decode(type: Int, vararg bytes: Int) = SignalingBodies.decode(
            type,
            ByteArray(bytes.size) {
                bytes[it].toByte()
            },
            0
        ).code()
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, decode(1))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, decode(1, 9))
        assertEquals(ErrorCode.PROTOCOL_TRAILING_BYTES, decode(1, 1, 0))
        assertEquals(ErrorCode.PROTOCOL_TRAILING_BYTES, decode(5, 0))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, decode(6, 0))
        // Candidate count zero and above the maximum.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, decode(4, 0))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, decode(4, 17))
        // Nested length overflow: a candidate line length of 0xFFFF inside a tiny body.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, decode(4, 1, 0, 0, 0xFF, 0xFF, 0x61))
        // A line length within bounds but beyond the remaining bytes.
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, decode(4, 1, 0, 0, 0x00, 0x10, 0x61))
        // Unknown flag bits and unknown fingerprint algorithm in a description.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, decode(2, 2, 1))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, decode(2, 0, 2))
        // Invalid UTF-8 (overlong slash, lone continuation byte, encoded surrogate) in an SDP.
        for (bad in listOf(intArrayOf(0xC0, 0xAF), intArrayOf(0x80), intArrayOf(0xED, 0xA0, 0x80))) {
            val body = intArrayOf(0, 1) + IntArray(32) + intArrayOf(0, bad.size) + bad
            assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, decode(2, *body))
        }
        // Unknown types: ignored from a newer minor, rejected otherwise.
        assertEquals(
            DecodedSignal.IgnoredUnknown(99),
            SignalingBodies.decode(99, ByteArray(3), ProtocolVersion.MINOR + 1).getOrNull()
        )
        assertEquals(
            ErrorCode.PROTOCOL_UNKNOWN_TYPE,
            SignalingBodies.decode(99, ByteArray(3), ProtocolVersion.MINOR).code()
        )
    }

    @Test
    fun `encoders refuse fields outside the protocol bounds`() {
        val fingerprint = WireBytes.of(ByteArray(32))
        fun offer(sdp: String, print: WireBytes = fingerprint) =
            SignalingBodies.encode(
                SignalingMessage.Offer(SessionDescription(false, FingerprintAlgorithm.Sha256, print, sdp))
            ).code()
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, offer(""))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, offer("v=0", WireBytes.of(ByteArray(31))))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, offer("bad \uD800 surrogate"))
        assertEquals(ErrorCode.PROTOCOL_OVERSIZE, offer("x".repeat(SignalingBodies.MAX_SDP_BYTES + 1)))
        assertNull(offer("x".repeat(SignalingBodies.MAX_SDP_BYTES)))
        fun candidates(vararg list: IceCandidate) = SignalingBodies.encode(
            SignalingMessage.Candidates(list.toList())
        ).code()
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, candidates())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, candidates(IceCandidate("0", 256, "c")))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, candidates(IceCandidate("x".repeat(33), 0, "c")))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, candidates(IceCandidate("0", 0, "")))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, candidates(*Array(17) { IceCandidate("0", 0, "c") }))
        // Every legal maximum still fits the largest padding bucket.
        val largest = Array(16) { IceCandidate("m".repeat(32), 255, "c".repeat(512)) }
        val body = SignalingBodies.encode(SignalingMessage.Candidates(largest.toList())).value()
        assertTrue(body.size <= SignalingEnvelope.padding.maxBody)
    }

    @Test
    fun `unpadding is strict`() = runTest {
        val padding = SignalingEnvelope.padding
        assertEquals(ErrorCode.PROTOCOL_MALFORMED, padding.unpad(ByteArray(255)).code())
        assertEquals(ErrorCode.PROTOCOL_MALFORMED, padding.unpad(ByteArray(256).also { it[255] = 1 }).code())
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            padding.unpad(
                ByteArray(256).also {
                    it[0] = 1
                    it[1] = 0
                }
            ).code()
        )
        assertEquals(ErrorCode.PROTOCOL_OVERSIZE, padding.pad(ByteArray(padding.maxBody + 1)).code())
        checkAll(config, Arb.byteArray(Arb.int(0..5000), Arb.byte())) { body ->
            val padded = padding.pad(body).value()
            val smaller = listOf(256, 1024, 4096, 12_288).filter { it < padded.size }
            assertTrue("smallest bucket chosen", smaller.all { body.size + 2 > it })
        }
    }

    @Test
    fun `strict utf-8 and base32 behave as specified`() = runTest {
        assertNull(StrictUtf8.decode(byteArrayOf(0xC0.toByte(), 0xAF.toByte())))
        assertNull(StrictUtf8.encode("\uDC00"))
        assertEquals("日本🎬", StrictUtf8.decode(StrictUtf8.encode("日本🎬")!!))
        // Edge cases of the preallocated buffers: empty input, worst-case 3-byte units, a truncated sequence.
        assertEquals("", StrictUtf8.decode(StrictUtf8.encode("")!!))
        assertEquals(3_000, StrictUtf8.encode("日".repeat(1_000))!!.size)
        assertEquals("日".repeat(1_000), StrictUtf8.decode(StrictUtf8.encode("日".repeat(1_000))!!))
        assertNull("truncated multi-byte sequence", StrictUtf8.decode(byteArrayOf(0xE6.toByte(), 0x97.toByte())))
        assertNull("unpaired high surrogate at the end", StrictUtf8.encode("a\uD83C"))
        // RFC 4648 section 10 test vectors, lowercased and unpadded.
        val vectors = mapOf(
            "" to "",
            "f" to "my",
            "fo" to "mzxq",
            "foo" to "mzxw6",
            "foob" to "mzxw6yq",
            "fooba" to "mzxw6ytb",
            "foobar" to "mzxw6ytboi"
        )
        vectors.forEach { (input, expected) -> assertEquals(expected, Base32.encode(input.toByteArray())) }
        checkAll(config, Arb.byteArray(Arb.constant(20), Arb.byte())) { bytes ->
            val encoded = Base32.encode(bytes)
            assertEquals(32, encoded.length)
            assertTrue(Base32.isEncoded(encoded))
        }
    }

    private fun validFrame(): ByteArray {
        val header = SignalingHeader(WireBytes.of(ByteArray(16)), 1_000, WireBytes.of(ByteArray(16)), 296)
        return SignalingEnvelope.assemble(SignalingEnvelope.encodeHeader(header), ByteArray(296), ByteArray(64))
    }
}
