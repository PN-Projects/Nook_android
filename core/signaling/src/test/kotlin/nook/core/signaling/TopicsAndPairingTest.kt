package nook.core.signaling

import nook.core.common.error.ErrorCode
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.Hkdf
import nook.core.crypto.primitive.XChaCha20Poly1305
import nook.core.protocol.WireBytes
import nook.core.protocol.pairing.PairAbortReason
import nook.core.protocol.pairing.PairingEnvelope
import nook.core.protocol.pairing.PairingHeader
import nook.core.protocol.pairing.PairingMessage
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TopicsAndPairingTest {
    private val couple = Couple(seed = 11)
    private val day = UtcDays.dayOf(clockAt().nowEpochMillis())

    private fun aliceTopics() = RoomTopics(couple.relationship, couple.alice.fingerprint, couple.bob.fingerprint)

    private fun bobTopics() = RoomTopics(couple.relationship, couple.bob.fingerprint, couple.alice.fingerprint)

    @Test
    fun `room topics are directional, rotate daily and look like nothing`() {
        val alice = aliceTopics()
        val bob = bobTopics()
        assertEquals(alice.outbound(day).value(), bob.inbound(day).value())
        assertEquals(bob.outbound(day).value(), alice.inbound(day).value())
        assertNotEquals("directions differ", alice.outbound(day).value(), alice.inbound(day).value())
        assertNotEquals("days differ", alice.outbound(day).value(), alice.outbound(day + 1).value())
        val topic = alice.outbound(day).value().value
        assertTrue(topic.matches(Regex("[a-z2-7]{32}")))
        assertEquals("Topic(redacted)", alice.outbound(day).value().toString())
        // Another relationship between the same identities gets unrelated topics.
        val other =
            RoomTopics(SecretBytes.random(32, SeededRandomSource(5)), couple.alice.fingerprint, couple.bob.fingerprint)
        assertNotEquals(alice.outbound(day).value(), other.outbound(day).value())
        alice.close()
        assertEquals("closed secret fails closed", ErrorCode.CRYPTO_KEY_UNAVAILABLE, alice.outbound(day + 5).code())
        assertEquals(ErrorCode.SIGNALING_TIMESTAMP_OUT_OF_WINDOW, bob.inbound(-1).code())
    }

    @Test
    fun `listening covers today, plus the neighbouring day within five minutes of midnight UTC`() {
        val midnight = day * UtcDays.MILLIS_PER_DAY
        val overlap = UtcDays.OVERLAP_MILLIS
        assertEquals(listOf(day - 1, day), UtcDays.listeningDays(midnight))
        assertEquals(listOf(day - 1, day), UtcDays.listeningDays(midnight + overlap - 1))
        assertEquals(listOf(day), UtcDays.listeningDays(midnight + overlap))
        assertEquals(listOf(day), UtcDays.listeningDays(midnight + UtcDays.MILLIS_PER_DAY - overlap - 1))
        assertEquals(listOf(day, day + 1), UtcDays.listeningDays(midnight + UtcDays.MILLIS_PER_DAY - overlap))
        assertEquals(overlap, UtcDays.millisUntilChange(midnight))
        assertEquals(1L, UtcDays.millisUntilChange(midnight + overlap - 1))
        assertEquals(UtcDays.MILLIS_PER_DAY - 2 * overlap, UtcDays.millisUntilChange(midnight + overlap))
        assertEquals(2 * overlap, UtcDays.millisUntilChange(midnight + UtcDays.MILLIS_PER_DAY - overlap))
    }

    @Test
    fun `topic parsing accepts only derived-looking strings`() {
        assertNull(Topic.parse("a/b/#"))
        assertNull(Topic.parse("A".repeat(32)))
        assertNull(Topic.parse("a".repeat(31)))
        assertEquals("a".repeat(32), Topic.parse("a".repeat(32))?.value)
    }

    @Test
    fun `pairing frames round-trip in each direction, have one size, and fail closed`() {
        val secret = SecretBytes.random(32, SeededRandomSource(3))
        val random = SeededRandomSource(4)
        val clock = clockAt()
        val inviter = PairingCipher.create(secret, PairingRole.Inviter, clock, random).value()
        val invitee = PairingCipher.create(secret, PairingRole.Invitee, clock, random).value()
        val messages = listOf(
            PairingMessage.PairInit(blob(32), blob(32), blob(32), blob(32)),
            PairingMessage.PairResponse(blob(32), blob(32), blob(64), blob(32)),
            PairingMessage.PairConfirm(blob(64), blob(32)),
            PairingMessage.PairAbort(PairAbortReason.SasMismatch),
        )
        messages.forEach { message ->
            val frame = inviter.seal(message).value()
            assertEquals(PairingEnvelope.FRAME_SIZE, frame.size)
            assertEquals("the type is sealed", PairingEnvelope.FRAME_KIND, frame[2].toInt())
            val tampered = frame.copyOf().also { it[frame.size - 1] = (it[frame.size - 1] + 1).toByte() }
            assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, invitee.open(tampered).code())
            val headerTampered = frame.copyOf().also { it[10] = (it[10].toInt() xor 1).toByte() }
            assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, invitee.open(headerTampered).code())
            assertEquals(message, invitee.open(frame).value().message)
            assertEquals("a replayed frame", ErrorCode.SIGNALING_REPLAY_REJECTED, invitee.open(frame).code())
            assertEquals(
                "a frame reflected back to its sender",
                ErrorCode.CRYPTO_AUTHENTICATION_FAILED,
                inviter.open(frame).code(),
            )
            assertEquals(message, inviter.open(invitee.seal(message).value()).value().message)
        }
        val stale = PairingCipher.create(secret, PairingRole.Inviter, clockAt(clock.nowEpochMillis() - 600_000), random)
            .value().seal(messages[3]).value()
        assertEquals(ErrorCode.SIGNALING_TIMESTAMP_OUT_OF_WINDOW, invitee.open(stale).code())
        val stranger = PairingCipher.create(
            SecretBytes.random(32, SeededRandomSource(9)),
            PairingRole.Invitee,
            clock,
            random,
        ).value()
        assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, stranger.open(inviter.seal(messages[0]).value()).code())
        assertEquals(
            "secrets under 128 bits are refused",
            ErrorCode.CRYPTO_INVALID_KEY_MATERIAL,
            PairingCipher.create(SecretBytes.random(15, random), PairingRole.Inviter, clock, random).code(),
        )
        assertEquals(PairTopic.derive(secret).value(), PairTopic.derive(secret.copy()).value())
        inviter.close()
        assertEquals(ErrorCode.CRYPTO_KEY_UNAVAILABLE, inviter.seal(messages[3]).code())
    }

    @Test
    fun `an authentic pairing frame with an invalid body is a security event`() {
        val secret = SecretBytes.random(32, SeededRandomSource(21))
        val clock = clockAt()
        val invitee = PairingCipher.create(secret, PairingRole.Invitee, clock, SeededRandomSource(22)).value()
        // Built the way PROTOCOL.md section 2.8 specifies, with an unknown type id inside the sealed part.
        val info = DomainLabel.PairingSeal.associatedData(byteArrayOf(PairingRole.Inviter.id.toByte()))
        val key = Hkdf.sha256(secret, ByteArray(0), info, 32).value()
        val header = PairingEnvelope.encodeHeader(PairingHeader(clock.nowEpochMillis() * 1024, clock.nowEpochMillis()))
        val padded = PairingEnvelope.padding.pad(byteArrayOf(99)).value()
        val sealed = XChaCha20Poly1305.seal(
            key,
            padded,
            DomainLabel.PairingSeal.associatedData(header),
            SeededRandomSource(23),
        ).value()
        val opened = invitee.open(PairingEnvelope.assemble(header, sealed))
        assertEquals(ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID, opened.code())
    }

    @Test
    fun `replay window keeps the newest counters only`() {
        val window = ReplayWindow(capacity = 3)
        assertTrue(window.tryAccept(10))
        assertTrue(window.tryAccept(30))
        assertTrue(window.tryAccept(20))
        assertFalse(window.tryAccept(20))
        assertTrue(window.tryAccept(40))
        assertFalse("evicted minimum and anything below is stale", window.tryAccept(10))
        assertFalse(window.tryAccept(15))
        assertTrue(window.tryAccept(25))
    }

    private fun blob(size: Int) = WireBytes.of(ByteArray(size) { (it * 7).toByte() })
}
