package nook.core.protocol

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.session.CallMediaState
import nook.core.protocol.session.Capabilities
import nook.core.protocol.session.ChannelFrames
import nook.core.protocol.session.ControlCodec
import nook.core.protocol.session.ControlMessage
import nook.core.protocol.session.DecodedControl
import nook.core.protocol.session.FrameKind
import nook.core.protocol.session.HandshakeCodec
import nook.core.protocol.session.HandshakeMessage
import nook.core.protocol.session.SessionChannel
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** PROTOCOL.md sections 3.1, 4 and 5: round trips, bounds and malformed input for the session codecs. */
class SessionCodecTest {

    private fun <T> Outcome<T>.value(): T = (this as Outcome.Success).value

    private fun Outcome<*>.code(): ErrorCode = (this as Outcome.Failure).error.code

    @Test
    fun framesRoundTripOnEveryChannelAndKind() {
        val random = Random(42)
        SessionChannel.entries.forEach { channel ->
            FrameKind.entries.forEach { kind ->
                listOf(0, 1, channel.maxFrame - ChannelFrames.HEADER_SIZE).forEach { size ->
                    val body = random.nextBytes(size)
                    val counter = random.nextLong(0, Long.MAX_VALUE)
                    val encoded = ChannelFrames.encode(channel, kind, counter, body).value()
                    val frame = ChannelFrames.decode(channel, encoded).value()
                    assertEquals(kind, frame.kind)
                    assertEquals(counter, frame.counter)
                    assertArrayEquals(body, frame.body.toByteArray())
                }
            }
        }
    }

    @Test
    fun framesRejectOversizeTruncationVersionFlagsAndNegativeCounters() {
        val channel = SessionChannel.Control
        val tooBig = ByteArray(channel.maxFrame - ChannelFrames.HEADER_SIZE + 1)
        assertEquals(ErrorCode.PROTOCOL_OVERSIZE, ChannelFrames.encode(channel, FrameKind.Sealed, 1, tooBig).code())
        assertEquals(
            ErrorCode.PROTOCOL_OVERSIZE,
            ChannelFrames.decode(channel, ByteArray(channel.maxFrame + 1)).code(),
        )
        val good = ChannelFrames.encode(channel, FrameKind.Sealed, 7, byteArrayOf(1, 2, 3)).value()
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, ChannelFrames.decode(channel, good.copyOf(good.size - 1)).code())
        assertEquals(ErrorCode.PROTOCOL_TRAILING_BYTES, ChannelFrames.decode(channel, good + 0).code())
        val badVersion = good.copyOf().also { it[0] = 0x21 }
        assertEquals(ErrorCode.PROTOCOL_UNSUPPORTED_VERSION, ChannelFrames.decode(channel, badVersion).code())
        val badKind = good.copyOf().also { it[0] = 0x1F }
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, ChannelFrames.decode(channel, badKind).code())
        val badFlags = good.copyOf().also { it[1] = 1 }
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, ChannelFrames.decode(channel, badFlags).code())
        val negative = good.copyOf().also { it[2] = 0x80.toByte() }
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, ChannelFrames.decode(channel, negative).code())
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            ChannelFrames.encode(channel, FrameKind.Sealed, -1, ByteArray(0)).code(),
        )
    }

    @Test
    fun handshakeMessagesRoundTripAndRejectWrongSizes() {
        val random = Random(7)
        fun blob(size: Int) = WireBytes.of(random.nextBytes(size))
        val messages = listOf(
            HandshakeMessage.Init(2, 0, blob(32), blob(32), blob(HandshakeCodec.KEM_KEY_SIZE)),
            HandshakeMessage.Response(2, 2, blob(32), blob(32), blob(HandshakeCodec.KEM_CIPHERTEXT_SIZE), blob(64)),
            HandshakeMessage.Finish(blob(64)),
        )
        messages.forEach { message ->
            val bytes = HandshakeCodec.encode(message)
            val decoded = HandshakeCodec.decode(bytes).value()
            assertArrayEquals(bytes, HandshakeCodec.encode(decoded))
            assertEquals(ErrorCode.PROTOCOL_TRUNCATED, HandshakeCodec.decode(bytes.copyOf(bytes.size - 1)).code())
            assertEquals(ErrorCode.PROTOCOL_TRAILING_BYTES, HandshakeCodec.decode(bytes + 0).code())
        }
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, HandshakeCodec.decode(byteArrayOf(9)).code())
        // ADR-062: a v1 (pre-post-quantum) handshake is a version mismatch, never accepted or downgraded to.
        val v1Init = byteArrayOf(HandshakeMessage.TYPE_INIT.toByte(), 1, 0) + ByteArray(64)
        assertEquals(ErrorCode.PROTOCOL_UNSUPPORTED_VERSION, HandshakeCodec.decode(v1Init).code())
        val v1Response = byteArrayOf(HandshakeMessage.TYPE_RESPONSE.toByte(), 1, 0) + ByteArray(128)
        assertEquals(ErrorCode.PROTOCOL_UNSUPPORTED_VERSION, HandshakeCodec.decode(v1Response).code())
        // The largest handshake message still fits a control frame with room to spare.
        val largest = messages.maxOf { HandshakeCodec.encode(it).size }
        assertTrue(largest + ChannelFrames.HEADER_SIZE <= SessionChannel.Control.maxFrame)
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, HandshakeCodec.decode(ByteArray(0)).code())
    }

    @Test
    fun handshakeMessagesCannotBeBuiltWithWrongSizes() {
        fun blob(size: Int) = WireBytes.of(ByteArray(size))
        assertThrows(IllegalArgumentException::class.java) {
            HandshakeMessage.Init(2, 0, blob(32), blob(32), blob(HandshakeCodec.KEM_KEY_SIZE - 1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            HandshakeMessage.Response(2, 0, blob(32), blob(32), blob(HandshakeCodec.KEM_CIPHERTEXT_SIZE + 1), blob(64))
        }
        assertThrows(IllegalArgumentException::class.java) {
            HandshakeMessage.Response(2, 0, blob(31), blob(32), blob(HandshakeCodec.KEM_CIPHERTEXT_SIZE), blob(64))
        }
    }

    @Test
    fun controlMessagesRoundTrip() {
        val messages = listOf(
            ControlMessage.Ready,
            ControlMessage.Hangup,
            ControlMessage.Caps(Capabilities(appVersionCode = 10_203, protocolMinor = 0, features = 0xFFFF_FFFFL)),
            ControlMessage.Media(CallMediaState(microphoneOn = true, cameraOn = false)),
            ControlMessage.Media(CallMediaState(microphoneOn = false, cameraOn = true)),
            ControlMessage.Ping(Long.MIN_VALUE),
            ControlMessage.Pong(123),
        )
        messages.forEach { message ->
            val encoded = ControlCodec.encode(message, ProtocolVersion.MINOR)
            val decoded = ControlCodec.decode(encoded, ProtocolVersion.MINOR).value()
            assertEquals(DecodedControl.Message(message), decoded)
        }
    }

    @Test
    fun unknownControlTypesAreIgnoredOnlyFromANewerMinor() {
        val unknown = byteArrayOf(99, 1, 2, 3)
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, ControlCodec.decode(unknown, ProtocolVersion.MINOR).code())
        assertEquals(
            DecodedControl.IgnoredUnknown(99),
            ControlCodec.decode(unknown, ProtocolVersion.MINOR + 1).value(),
        )
        // Undefined media bits and trailing bytes are rejected, never silently accepted.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, ControlCodec.decode(byteArrayOf(3, 4), 0).code())
        assertTrue(ControlCodec.decode(byteArrayOf(1, 0), 0) is Outcome.Failure)
    }

    @Test
    fun aNewerMinorMayExtendKnownMessagesWithoutBreakingOlderPhones() {
        val newer = ProtocolVersion.MINOR + 1
        val pingWithExtra = ControlCodec.encode(ControlMessage.Ping(7), ProtocolVersion.MINOR) + byteArrayOf(9, 9, 9)
        assertEquals(DecodedControl.Message(ControlMessage.Ping(7)), ControlCodec.decode(pingWithExtra, newer).value())
        val sameMinor = ControlCodec.decode(pingWithExtra, ProtocolVersion.MINOR)
        assertEquals(ErrorCode.PROTOCOL_TRAILING_BYTES, sameMinor.code())
        // A future media flag (bit 2) is ignored from a newer minor; the known bits still apply.
        val media = ControlCodec.decode(byteArrayOf(3, 0b101), newer).value()
        assertEquals(DecodedControl.Message(ControlMessage.Media(CallMediaState(true, false))), media)
        // Still total: a truncated known message from a newer minor is an error, not a crash.
        assertTrue(ControlCodec.decode(byteArrayOf(4, 1), newer) is Outcome.Failure)
    }

    @Test
    fun aHandshakeFromAnotherMajorIsAVersionErrorWhateverItsSize() {
        val majors = listOf(
            byteArrayOf(1, 3),
            byteArrayOf(1, 1, 0) + ByteArray(64),
            byteArrayOf(2, 9, 0) + ByteArray(2400),
        )
        majors.forEach {
            assertEquals(ErrorCode.PROTOCOL_UNSUPPORTED_VERSION, HandshakeCodec.decode(it).code())
        }
    }
}
