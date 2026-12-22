package nook.core.rtc

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.errorOrNull
import nook.core.crypto.SecretBytes
import nook.core.crypto.session.SessionKeySchedule
import nook.core.crypto.session.SessionRole
import nook.core.protocol.session.ChannelFrames
import nook.core.protocol.session.SessionChannel
import nook.core.rtc.session.ChannelCipher
import nook.core.rtc.session.SdpFingerprint
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** PROTOCOL.md section 4: sealing binds channel, counter and size; replays and tampering are refused. */
class ChannelCipherTest {

    private fun <T> Outcome<T>.value(): T = (this as? Outcome.Success)?.value ?: throw AssertionError("$this")

    private fun Outcome<*>.code(): ErrorCode? = errorOrNull()?.code

    private val random = SeededRandomSource(1)

    private fun pair(): Pair<ChannelCipher, ChannelCipher> {
        val master = SecretBytes.random(32, SeededRandomSource(2))
        val th2 = ByteArray(32) { 3 }
        val a = SessionKeySchedule.sessionKeys(master, th2).value()
        val b = SessionKeySchedule.sessionKeys(master, th2).value()
        return ChannelCipher.create(a, SessionRole.Initiator, random).value() to
            ChannelCipher.create(b, SessionRole.Responder, random).value()
    }

    @Test
    fun roundTripsOnEveryChannelUpToTheLimit() {
        val (a, b) = pair()
        SessionChannel.entries.forEach { channel ->
            val max = channel.maxFrame - ChannelFrames.HEADER_SIZE - 40
            listOf(0, 1, max).forEach { size ->
                val plain = random.nextBytes(size)
                assertArrayEquals(plain, b.open(channel, a.seal(channel, plain).value()).value())
            }
            assertEquals(ErrorCode.PROTOCOL_OVERSIZE, a.seal(channel, ByteArray(max + 1)).code())
        }
    }

    @Test
    fun replayedReorderedAndMovedFramesAreRejected() {
        val (a, b) = pair()
        val first = a.seal(SessionChannel.Chat, byteArrayOf(1)).value()
        val second = a.seal(SessionChannel.Chat, byteArrayOf(2)).value()
        // Ordered reliable channel: the next counter only.
        assertEquals(ErrorCode.SIGNALING_REPLAY_REJECTED, b.open(SessionChannel.Chat, second).code())
        b.open(SessionChannel.Chat, first).value()
        assertEquals(ErrorCode.SIGNALING_REPLAY_REJECTED, b.open(SessionChannel.Chat, first).code())
        b.open(SessionChannel.Chat, second).value()
        // A chat frame presented on the control channel fails authentication (the channel is bound).
        val chat = a.seal(SessionChannel.Chat, byteArrayOf(3)).value()
        assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, b.open(SessionChannel.Control, chat).code())
        // Own frames cannot be reflected back (direction keys differ).
        assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, a.open(SessionChannel.Chat, chat).code())
    }

    @Test
    fun lossyChannelsAcceptReorderWithinTheWindowOnce() {
        val (a, b) = pair()
        val frames = (0 until 70).map { a.seal(SessionChannel.Overlay, byteArrayOf(it.toByte())).value() }
        b.open(SessionChannel.Overlay, frames[69]).value()
        b.open(SessionChannel.Overlay, frames[10]).value()
        assertEquals(ErrorCode.SIGNALING_REPLAY_REJECTED, b.open(SessionChannel.Overlay, frames[10]).code())
        assertEquals(ErrorCode.SIGNALING_REPLAY_REJECTED, b.open(SessionChannel.Overlay, frames[2]).code())
    }

    @Test
    fun tamperedFramesFailAndDoNotAdvanceTheWindow() {
        val (a, b) = pair()
        val frame = a.seal(SessionChannel.Control, byteArrayOf(9, 9)).value()
        val flipped = frame.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, b.open(SessionChannel.Control, flipped).code())
        val recounted = frame.copyOf().also { it[9] = 5 }
        assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, b.open(SessionChannel.Control, recounted).code())
        assertArrayEquals(byteArrayOf(9, 9), b.open(SessionChannel.Control, frame).value())
    }

    @Test
    fun sdpFingerprintIsStrict() {
        val hex = (0 until 32).joinToString(":") { "%02X".format(it) }
        val sdp = "v=0\r\na=fingerprint:sha-256 $hex\r\nm=audio\r\na=fingerprint:sha-256 $hex\r\n"
        assertArrayEquals(ByteArray(32) { it.toByte() }, SdpFingerprint.sha256(sdp).value())
        val other = hex.replaceFirst("00", "01")
        val code = ErrorCode.CRYPTO_FINGERPRINT_MISMATCH
        assertEquals(code, SdpFingerprint.sha256("a=fingerprint:sha-256 $hex\na=fingerprint:sha-256 $other").code())
        assertEquals(code, SdpFingerprint.sha256("v=0\r\n").code())
        assertEquals(code, SdpFingerprint.sha256("a=fingerprint:sha-1 $hex").code())
        assertEquals(code, SdpFingerprint.sha256("a=fingerprint:sha-256 ${hex.dropLast(3)}").code())
        assertEquals(code, SdpFingerprint.sha256("a=fingerprint:sha-256 ${hex.replace("1F", "1G")}").code())
    }
}
