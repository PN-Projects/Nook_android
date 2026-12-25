package nook.core.signaling

import io.kotest.property.PropTestConfig
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.error.ErrorFamily
import nook.core.common.result.Outcome
import nook.core.crypto.DomainLabel
import nook.core.crypto.primitive.Ed25519
import nook.core.crypto.primitive.Sha256
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.WireBytes
import nook.core.protocol.signaling.ByeReason
import nook.core.protocol.signaling.DecodedSignal
import nook.core.protocol.signaling.HelloIntent
import nook.core.protocol.signaling.SignalingEnvelope
import nook.core.protocol.signaling.SignalingMessage
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class SignalingEnvelopeTest {
    private val couple = Couple()
    private val clock = clockAt()
    private val random = SeededRandomSource(7)
    private val nonce = SessionNonce.random(random)
    private val aliceKeyring = couple.aliceKeyring()
    private val aliceSealer = SignalingSealer(aliceKeyring, random)
    private val bobOpener = SignalingOpener(couple.bobKeyring(), clock)

    /** Seals at the test clock's time. */
    private fun SignalingSealer.seal(message: SignalingMessage, nonce: SessionNonce) =
        seal(message, nonce, clock.nowEpochMillis())

    private fun hello() = aliceSealer.seal(SignalingMessage.Hello(HelloIntent.Connect), nonce).value()

    /**
     * Plaintext content for [SignalingSealer.sealContent]: this session's nonce, a fresh counter from Alice's
     * keyring, then [typed] (type id and body).
     */
    private fun content(vararg typed: Byte): ByteArray =
        nonce.bytes.toByteArray() + ByteBuffer.allocate(Long.SIZE_BYTES)
            .putLong(aliceKeyring.nextCounter(clock.nowEpochMillis())).array() + typed

    private fun SignalingSealer.sealRaw(vararg typed: Byte, minor: Int) =
        sealContent(content(*typed), minor, clock.nowEpochMillis()).value()

    @Test
    fun `every message type survives seal and open with its session nonce and counter`() = runTest {
        val config = PropTestConfig(seed = 20_261_221L, iterations = 200)
        var lastCounter = 0L
        checkAll(config, SignalingArbs.messages) { message ->
            val frame = aliceSealer.seal(message, nonce).value()
            assertTrue(frame.size <= SignalingEnvelope.MAX_FRAME_SIZE)
            val verified = bobOpener.open(frame).value()
            assertEquals(DecodedSignal.Message(message), verified.signal)
            assertEquals(nonce, verified.sessionNonce)
            assertTrue("counters strictly increase", verified.counter > lastCounter)
            lastCounter = verified.counter
        }
    }

    @Test
    fun `every single-byte change is rejected without an exception`() {
        val frame = hello()
        val accepted = (frame.indices).count { index ->
            val tampered = frame.copyOf().also { it[index] = (it[index].toInt() xor 0x01).toByte() }
            val outcome = SignalingOpener(couple.bobKeyring(), clock).open(tampered)
            if (outcome is Outcome.Failure) {
                val family = outcome.error.code.family
                assertTrue(
                    family == ErrorFamily.Protocol || family == ErrorFamily.Signaling || family == ErrorFamily.Crypto
                )
            }
            outcome.isSuccess
        }
        assertEquals(0, accepted)
        assertTrue(SignalingOpener(couple.bobKeyring(), clock).open(frame).isSuccess)
    }

    @Test
    fun `replays are rejected and multi-broker reordering inside the window is accepted`() {
        val frames = List(5) { aliceSealer.seal(SignalingMessage.Nudge, nonce).value() }
        frames.reversed().forEach { assertTrue(bobOpener.open(it).isSuccess) }
        frames.forEach { assertEquals(ErrorCode.SIGNALING_REPLAY_REJECTED, bobOpener.open(it).code()) }

        val small = SignalingOpener(couple.bobKeyring(), clock, ReplayWindow(capacity = 2))
        val burst = List(3) { aliceSealer.seal(SignalingMessage.Nudge, nonce).value() }
        assertTrue(small.open(burst[1]).isSuccess)
        assertTrue(small.open(burst[2]).isSuccess)
        assertEquals("older than the full window", ErrorCode.SIGNALING_REPLAY_REJECTED, small.open(burst[0]).code())
    }

    @Test
    fun `frames from the wrong direction, a stranger or a re-signer are rejected by sender or signature`() {
        val frame = hello()
        // Alice's own frame reflected back to her.
        assertEquals(
            ErrorCode.SIGNALING_UNKNOWN_SENDER,
            SignalingOpener(couple.aliceKeyring(), clock).open(frame).code()
        )
        // A stranger who knows Bob's public keys but not the static secret cannot produce Alice's tag.
        val stranger = identity(99)
        val strangerKeyring = SignalingKeyring.create(
            stranger,
            couple.bob.signing.publicKey,
            couple.bob.agreement.publicKey
        ).value()
        val forged = SignalingSealer(strangerKeyring, random).seal(SignalingMessage.Nudge, nonce).value()
        assertEquals(ErrorCode.SIGNALING_UNKNOWN_SENDER, bobOpener.open(forged).code())
        // A broker that copies Alice's header and sealed part and re-signs with another key.
        val parsed = SignalingEnvelope.parse(frame).value()
        val resigned = SignalingEnvelope.assemble(
            parsed.headerBytes(),
            parsed.sealed(),
            strangerKeyring.sign(DomainLabel.SignalingSignature.associatedData(parsed.signedBytes())).value(),
        )
        assertEquals(ErrorCode.SIGNALING_SIGNATURE_INVALID, bobOpener.open(resigned).code())
    }

    @Test
    fun `timestamps outside the window are rejected and skew is learned only from accepted frames`() {
        val early = SignalingSealer(couple.aliceKeyring(), random)
            .seal(SignalingMessage.Nudge, nonce, clock.nowEpochMillis() + 150_000).value()
        assertEquals(ErrorCode.SIGNALING_TIMESTAMP_OUT_OF_WINDOW, bobOpener.open(early).code())

        val skew = ClockSkew()
        repeat(20) { skew.observe(timestampMillis = 1_000_000 + 50_000, nowMillis = 1_000_000) }
        assertTrue("learned towards +50 s", skew.skewMillis in 45_000..50_000)
        assertTrue("+150 s is now within 120 s of the learned skew", skew.isFresh(1_150_000, 1_000_000))
        repeat(50) { skew.observe(timestampMillis = 10_000_000, nowMillis = 1_000_000) }
        // The integer moving average approaches the clamp from below and never exceeds it.
        assertTrue("clamped", skew.skewMillis in 59_000..ClockSkew.DEFAULT_MAX_SKEW_MILLIS)
    }

    @Test
    fun `a closed identity fails closed with a typed error`() {
        val couple = Couple(seed = 40)
        val sealer = SignalingSealer(couple.aliceKeyring(), random)
        couple.alice.close()
        assertEquals(
            ErrorCode.CRYPTO_KEY_UNAVAILABLE,
            sealer.seal(SignalingMessage.Bye(ByeReason.Hangup), nonce).code()
        )
        val keyring = couple.bobKeyring()
        keyring.close()
        assertNotNull(SignalingOpener(keyring, clock).open(hello()).code())
    }

    @Test
    fun `unknown types from a newer minor are verified then ignored`() {
        val sealer = SignalingSealer(couple.aliceKeyring(), random)
        val frame = sealer.sealRaw(42, 0, 0, 0, minor = ProtocolVersion.MINOR + 1)
        assertEquals(DecodedSignal.IgnoredUnknown(42), bobOpener.open(frame).value().signal)
        val sameMinor = sealer.sealRaw(42, minor = ProtocolVersion.MINOR)
        assertEquals(ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID, bobOpener.open(sameMinor).code())
    }

    @Test
    fun `a third party holding both public identity keys cannot verify a frame`() {
        val frame = hello()
        val parsed = SignalingEnvelope.parse(frame).value()
        val signed = DomainLabel.SignalingSignature.associatedData(parsed.signedBytes())
        // The wire signature is masked under the partners' static secret (ADR-039).
        assertTrue(Ed25519.verify(couple.alice.signing.publicKey, signed, parsed.signature()) is Outcome.Failure)
        // Unmasking with anyone else's static secret does not help either.
        val outsider = SignalingKeyring.create(
            identity(98),
            couple.alice.signing.publicKey,
            couple.alice.agreement.publicKey,
        ).value()
        val salt = parsed.header.frameSalt.toByteArray()
        val guess = outsider.signatureMask(fromLocal = false, salt, parsed.signedBytes()).value()
        val unmasked = parsed.signature().also { xorInPlace(it, guess) }
        assertTrue(Ed25519.verify(couple.alice.signing.publicKey, signed, unmasked) is Outcome.Failure)
        // The partner can.
        val mask = couple.bobKeyring().signatureMask(fromLocal = false, salt, parsed.signedBytes()).value()
        val real = parsed.signature().also { xorInPlace(it, mask) }
        assertTrue(Ed25519.verify(couple.alice.signing.publicKey, signed, real).isSuccess)
    }

    @Test
    fun `frames rejected before acceptance change neither the replay window nor the learned skew`() {
        val skew = ClockSkew()
        val opener = SignalingOpener(couple.bobKeyring(), clock, ReplayWindow(), skew)
        val genuine = aliceSealer.seal(SignalingMessage.Nudge, nonce).value()
        val badSignature = genuine.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertEquals(ErrorCode.SIGNALING_SIGNATURE_INVALID, opener.open(badSignature).code())
        val stale = SignalingSealer(couple.aliceKeyring(), random)
            .seal(SignalingMessage.Nudge, nonce, clock.nowEpochMillis() + 150_000).value()
        assertEquals(ErrorCode.SIGNALING_TIMESTAMP_OUT_OF_WINDOW, opener.open(stale).code())
        assertEquals(0L, skew.skewMillis)
        assertTrue("the counter was not consumed", opener.open(genuine).isSuccess)
    }

    @Test
    fun `a partner-signed frame that does not decode is a security event`() {
        val sealer = SignalingSealer(couple.aliceKeyring(), random)
        val badIntent = sealer.sealRaw(1, 9, minor = ProtocolVersion.MINOR)
        val opened = bobOpener.open(badIntent)
        assertEquals(ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID, opened.code())
        val trailing = sealer.sealRaw(7, 0, minor = ProtocolVersion.MINOR)
        assertEquals(ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID, bobOpener.open(trailing).code())
        val noType = sealer.sealRaw(minor = 0)
        assertEquals(ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID, bobOpener.open(noType).code())
        val noCounter = sealer.sealContent(nonce.bytes.toByteArray(), 0, clock.nowEpochMillis()).value()
        assertEquals(ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID, bobOpener.open(noCounter).code())
        // Invalid padding inside an authentic frame: a length beyond the bucket, and non-zero padding.
        val badLength = ByteArray(256).also { it[0] = 0x7F }
        assertEquals(
            ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID,
            bobOpener.open(sealer.sealPadded(badLength, 0, clock.nowEpochMillis()).value()).code(),
        )
        val dirty = SignalingEnvelope.padding.pad(content(SignalingMessage.Nudge.type.id.toByte())).value()
        dirty[dirty.size - 1] = 1
        assertEquals(
            ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID,
            bobOpener.open(sealer.sealPadded(dirty, 0, clock.nowEpochMillis()).value()).code(),
        )
    }

    @Test
    fun `authentic frames with an unreadable or invalid counter are security events, and replays are not`() {
        val now = clock.nowEpochMillis()
        val nonceBytes = nonce.bytes.toByteArray()
        fun withCounter(counter: Long) = nonceBytes + ByteBuffer.allocate(Long.SIZE_BYTES).putLong(counter).array() +
            byteArrayOf(SignalingMessage.Nudge.type.id.toByte())
        val zero = aliceSealer.sealContent(withCounter(0), 0, now).value()
        val negative = aliceSealer.sealContent(withCounter(Long.MIN_VALUE), 0, now).value()
        val badPadding = aliceSealer.sealPadded(ByteArray(256).also { it[0] = 0x7F }, 0, now).value()
        listOf(zero, negative, badPadding).forEach { frame ->
            assertEquals(ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID, bobOpener.open(frame).code())
            // The signed frame salt is remembered, so a broker cannot replay one fault into many security events.
            assertEquals(ErrorCode.SIGNALING_REPLAY_REJECTED, bobOpener.open(frame).code())
        }
    }

    @Test
    fun `failures after the signature leave the learned skew untouched`() {
        val skew = ClockSkew()
        val opener = SignalingOpener(couple.bobKeyring(), clock, ReplayWindow(), skew)
        val ahead = clock.nowEpochMillis() + 50_000
        val badPadding = aliceSealer.sealPadded(ByteArray(256).also { it[0] = 0x7F }, 0, ahead).value()
        val badBody = aliceSealer.sealContent(content(1, 9), 0, ahead).value()
        assertEquals(ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID, opener.open(badPadding).code())
        assertEquals(ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID, opener.open(badBody).code())
        assertEquals(0L, skew.skewMillis)
        val genuine = aliceSealer.seal(SignalingMessage.Nudge, nonce, ahead).value()
        val verified = opener.open(genuine).value()
        assertTrue("the skew is learned only on acceptance", skew.skewMillis > 0)
        assertTrue("the sealed counter is redacted", verified.counter.toString() !in verified.toString())
    }

    @Test
    fun `an authentic frame whose body is invalid still consumes its counter`() {
        val frame = aliceSealer.sealRaw(1, 9, minor = ProtocolVersion.MINOR)
        assertEquals(ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID, bobOpener.open(frame).code())
        assertEquals(ErrorCode.SIGNALING_REPLAY_REJECTED, bobOpener.open(frame).code())
    }

    @Test
    fun `after the clock steps backwards counters keep increasing and stay out of the header`() {
        val now = clock.nowEpochMillis()
        val before = aliceSealer.seal(SignalingMessage.Nudge, nonce, now)
        val earlierClock = clockAt(now - 3_600_000)
        val after = List(3) { aliceSealer.seal(SignalingMessage.Nudge, nonce, now - 3_600_000).value() }
        assertTrue(SignalingOpener(couple.bobKeyring(), clock).open(before.value()).isSuccess)
        val opener = SignalingOpener(couple.bobKeyring(), earlierClock)
        val counters = after.map { opener.open(it).value().counter }
        assertTrue("counters keep increasing", counters.zipWithNext().all { (a, b) -> b > a })
        assertTrue("past the earlier clock", counters.first() > now * 1024)
        // The header holds only the timestamp, which follows the (stepped-back) clock: nothing chains the frames.
        after.zip(counters).forEach { (frame, counter) ->
            val counterBytes = ByteBuffer.allocate(Long.SIZE_BYTES).putLong(counter).array()
            assertTrue("counter in the clear", counterBytes.hexString() !in frame.hexString())
        }
    }

    @Test
    fun `a session's frames share no header bytes across midnight and never show the session nonce`() {
        val midnight = (UtcDays.dayOf(clock.nowEpochMillis()) + 1) * UtcDays.MILLIS_PER_DAY
        val times = listOf(midnight - 2_000, midnight - 1_000, midnight + 1_000, midnight + 2_000)
        val frames = times.map { aliceSealer.seal(SignalingMessage.Nudge, nonce, it).value() }
        val headers = frames.map { SignalingEnvelope.parse(it).value().header }
        assertEquals("every frame has its own salt", 4, headers.map { it.frameSalt }.toSet().size)
        assertEquals("one sender tag per day", 2, headers.map { it.senderTag }.toSet().size)
        val nonceHex = nonce.bytes.toByteArray().hexString()
        frames.forEach { assertTrue("session nonce in the clear", nonceHex !in it.hexString()) }
        // The partner still recovers the same session from both days' frames.
        val opener = SignalingOpener(couple.bobKeyring(), clockAt(midnight))
        frames.forEach { assertEquals(nonce, opener.open(it).value().sessionNonce) }
    }

    @Test
    fun `a frame that could never be fresh is dropped before any keyed work`() {
        val future = aliceSealer.seal(SignalingMessage.Nudge, nonce, clock.nowEpochMillis() + 600_000).value()
        val closed = couple.bobKeyring().also { it.close() }
        // A closed keyring fails any derivation, so this error proves none was attempted.
        assertEquals(
            ErrorCode.SIGNALING_TIMESTAMP_IMPLAUSIBLE,
            SignalingOpener(closed, clock).open(future).code(),
        )
        assertTrue(ClockSkew().isPlausible(1_180_000, 1_000_000))
        assertTrue(!ClockSkew().isPlausible(1_180_001, 1_000_000))
    }

    private fun ByteArray.hexString() = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    /**
     * Regression vector: fixed identities, clock and random source produce exactly this frame, which
     * tools/vectors/signaling_m2.py decrypts and verifies independently. Changing any label, layout, padding or
     * derivation changes the hash; update it only with a new protocol version (last: minor 2, ADR-107).
     */
    @Test
    fun `frozen signaling frame`() {
        val couple = Couple(seed = 2026)
        val seeded = SeededRandomSource(2026)
        val frame = SignalingSealer(couple.aliceKeyring(), seeded)
            .seal(SignalingMessage.Hello(HelloIntent.Connect), SessionNonce.random(seeded), clockAt().nowEpochMillis())
            .value()
        val digest = Sha256.digest(frame).joinToString("") { "%02x".format(it) }
        assertEquals(SignalingEnvelope.MIN_FRAME_SIZE, frame.size)
        assertEquals(FROZEN_FRAME_SHA256, digest)
        assertNotEquals(WireBytes.of(ByteArray(16)), SignalingEnvelope.parse(frame).value().header.senderTag)
    }

    private companion object {
        const val FROZEN_FRAME_SHA256 = "037fd611c22cdd46792de750e2f04044453503d7e5090ba5d76d31823b5f044a"
    }
}
