package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.constant
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.errorOrNull
import nook.core.protocol.pairing.Invitation
import nook.core.protocol.pairing.InvitationCodec
import nook.core.protocol.text.Base32
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** PROTOCOL.md section 2.5 and ADR-044: layout, text form, lenient extraction, strict validation. */
class InvitationCodecTest {
    private val config = PropTestConfig(seed = 20_261_221L, iterations = 300)
    private val knownBrokers = 3

    private fun invitation(
        expiry: Long = 1_767_225_600_000L,
        signing: ByteArray = ByteArray(32) { 0x11 },
        agreement: ByteArray = ByteArray(32) { 0x22 },
        secret: ByteArray = ByteArray(32) { 0x33 },
        hints: Int = 0b111,
    ): Invitation = (Invitation.create(expiry, signing, agreement, secret, hints) as Outcome.Success).value

    private fun <T> Outcome<T>.value(): T =
        (this as? Outcome.Success)?.value ?: throw AssertionError("expected success: $this")

    private fun Outcome<*>.code(): ErrorCode? = errorOrNull()?.code

    @Test
    fun `binary layout is 112 bytes in the documented order`() {
        val bytes = InvitationCodec.encode(invitation())
        assertEquals(InvitationCodec.SIZE, bytes.size)
        assertEquals(1, bytes[0].toInt())
        assertEquals(ProtocolVersion.MINOR, bytes[1].toInt())
        assertEquals("0000019b76daa800", bytes.copyOfRange(2, 10).toHex())
        assertEquals("11".repeat(32), bytes.copyOfRange(10, 42).toHex())
        assertEquals("22".repeat(32), bytes.copyOfRange(42, 74).toHex())
        assertEquals("33".repeat(32), bytes.copyOfRange(74, 106).toHex())
        assertEquals("0007", bytes.copyOfRange(106, 108).toHex())
    }

    @Test
    fun `text round trips with the prefix and upper-case base32`() = runTest {
        checkAll(config, Arb.byteArray(Arb.constant(32), Arb.byte()), Arb.long(1L..(1L shl 53))) { secret, expiry ->
            val original = invitation(expiry = expiry, secret = secret.map { (it.toInt() or 1).toByte() }.toByteArray())
            val text = InvitationCodec.toText(InvitationCodec.encode(original))
            assertTrue(text.startsWith(InvitationCodec.PREFIX))
            assertEquals(InvitationCodec.PREFIX.length + InvitationCodec.TEXT_LENGTH, text.length)
            assertTrue(text.substring(InvitationCodec.PREFIX.length).all { it in 'A'..'Z' || it in '2'..'7' })
            val parsed = InvitationCodec.parseText(text, knownBrokers).value()
            assertEquals(original.expiryMillis, parsed.expiryMillis)
            assertArrayEquals(original.pairingSecret(), parsed.pairingSecret())
            assertEquals(original.inviterSigningKey, parsed.inviterSigningKey)
            assertEquals(original.inviterAgreementKey, parsed.inviterAgreementKey)
        }
    }

    @Test
    fun `restore codes and pairing codes never parse as each other (ADR-072)`() {
        val restore = (
            Invitation.create(
                1_767_225_600_000L,
                ByteArray(32) { 0x11 },
                ByteArray(32) { 0x22 },
                ByteArray(32) { 0x33 },
                0b111,
                restore = true
            ) as Outcome.Success
            ).value
        val plain = invitation()
        val restoreBytes = InvitationCodec.encode(restore)
        val plainBytes = InvitationCodec.encode(plain)
        // Same body, different checksum label.
        assertArrayEquals(plainBytes.copyOfRange(0, 108), restoreBytes.copyOfRange(0, 108))
        assertTrue(!plainBytes.copyOfRange(108, 112).contentEquals(restoreBytes.copyOfRange(108, 112)))
        val restoreText = InvitationCodec.toText(restoreBytes, restore = true)
        assertTrue(restoreText.startsWith(InvitationCodec.RESTORE_PREFIX))
        assertTrue(InvitationCodec.isRestoreText(restoreText))
        assertTrue(InvitationCodec.parseText("Restore: " + restoreText.lowercase(), knownBrokers).value().restore)
        assertTrue(!InvitationCodec.parseText(InvitationCodec.toText(plainBytes), knownBrokers).value().restore)
        // Swapping the prefixes breaks the checksum both ways.
        val asPlain = restoreText.replaceFirst(InvitationCodec.RESTORE_PREFIX, InvitationCodec.PREFIX)
        val asRestore = InvitationCodec.toText(plainBytes, restore = true)
        assertEquals(ErrorCode.SIGNALING_INVITATION_INVALID, InvitationCodec.parseText(asPlain, knownBrokers).code())
        assertEquals(ErrorCode.SIGNALING_INVITATION_INVALID, InvitationCodec.parseText(asRestore, knownBrokers).code())
        // A stored state accepts either kind and keeps it; a caller that fixes the kind gets only that kind.
        assertTrue(InvitationCodec.decode(restoreBytes, knownBrokers).value().restore)
        assertTrue(!InvitationCodec.decode(plainBytes, knownBrokers).value().restore)
        assertEquals(
            ErrorCode.SIGNALING_INVITATION_INVALID,
            InvitationCodec.decode(restoreBytes, knownBrokers, restore = false).code(),
        )
        // The first code in the text decides its kind.
        val both = restoreText + " " + InvitationCodec.toText(plainBytes)
        assertTrue(InvitationCodec.parseText(both, knownBrokers).value().restore)
    }

    @Test
    fun `extraction tolerates surrounding text, case, spaces, line breaks and hyphens`() {
        val text = InvitationCodec.toText(InvitationCodec.encode(invitation()))
        val code = text.substring(InvitationCodec.PREFIX.length)
        val grouped = code.chunked(4).joinToString("-")
        val wrapped = code.chunked(30).joinToString("\n")
        listOf(
            "Here is my Nook code: $text see you soon",
            "nook1:" + code.lowercase(),
            "NOOK1: $grouped",
            "NOOK1:\n$wrapped\n",
        ).forEach { input ->
            assertEquals(input, 1_767_225_600_000L, InvitationCodec.parseText(input, knownBrokers).value().expiryMillis)
        }
    }

    @Test
    fun `every single-character substitution is rejected by the checksum or a field check`() {
        val text = InvitationCodec.toText(InvitationCodec.encode(invitation()))
        val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
        for (index in InvitationCodec.PREFIX.length until text.length) {
            val replacement = alphabet[(alphabet.indexOf(text[index]) + 1) % alphabet.length]
            val changed = text.substring(0, index) + replacement + text.substring(index + 1)
            val result = InvitationCodec.parseText(changed, knownBrokers)
            assertTrue("index $index accepted", result is Outcome.Failure)
        }
    }

    @Test
    fun `malformed inputs are precise errors, never partial state`() {
        val text = InvitationCodec.toText(InvitationCodec.encode(invitation()))
        val invalid = ErrorCode.SIGNALING_INVITATION_INVALID
        assertEquals(invalid, InvitationCodec.parseText("", knownBrokers).code())
        assertEquals(invalid, InvitationCodec.parseText("no code here", knownBrokers).code())
        assertEquals(invalid, InvitationCodec.parseText(text.dropLast(1), knownBrokers).code())
        assertEquals(invalid, InvitationCodec.parseText(text.replace('A', '1'), knownBrokers).code())
        assertEquals(invalid, InvitationCodec.parseText("x".repeat(3_000) + text, knownBrokers).code())
        assertEquals(invalid, InvitationCodec.parseText(text.substring(0, 50) + "!" + text.substring(50), 3).code())
        assertEquals(invalid, InvitationCodec.decode(ByteArray(111), knownBrokers).code())
        assertEquals(invalid, InvitationCodec.decode(ByteArray(113), knownBrokers).code())
    }

    @Test
    fun `fields are validated after the checksum`() {
        // Broker hints naming only unknown brokers.
        val unknownHints = InvitationCodec.encode(invitation(hints = 0b1000))
        assertEquals(ErrorCode.SIGNALING_INVITATION_INVALID, InvitationCodec.decode(unknownHints, 3).code())
        // Unknown bits are ignored when a known one is set (forward compatible).
        assertEquals(
            0b1001,
            InvitationCodec.decode(InvitationCodec.encode(invitation(hints = 0b1001)), 3).value().brokerHints
        )
        // All-zero keys or secret.
        listOf(
            invitation(signing = ByteArray(32)),
            invitation(agreement = ByteArray(32)),
            invitation(secret = ByteArray(32)),
        ).forEach { zeroed ->
            assertEquals(
                ErrorCode.SIGNALING_INVITATION_INVALID,
                InvitationCodec.decode(InvitationCodec.encode(zeroed), 3).code()
            )
        }
    }

    @Test
    fun `another major version is reported as unsupported only when the checksum holds`() {
        val bytes = InvitationCodec.encode(invitation())
        bytes[0] = 2
        // Recompute the checksum the way a future version would.
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        val label = "nook/v1/pair/invitation".toByteArray()
        digest.update(byteArrayOf(0, 0, 0, label.size.toByte()))
        digest.update(label)
        digest.update(bytes, 0, 108)
        digest.digest().copyInto(bytes, 108, 0, 4)
        assertEquals(ErrorCode.PROTOCOL_UNSUPPORTED_VERSION, InvitationCodec.decode(bytes, 3).code())
        bytes[108] = (bytes[108] + 1).toByte()
        assertEquals(ErrorCode.SIGNALING_INVITATION_INVALID, InvitationCodec.decode(bytes, 3).code())
    }

    @Test
    fun `create refuses out-of-range fields`() {
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            Invitation.create(0, ByteArray(32), ByteArray(32), ByteArray(32), 1).code()
        )
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            Invitation.create(1, ByteArray(31), ByteArray(32), ByteArray(32), 1).code()
        )
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            Invitation.create(1, ByteArray(32), ByteArray(32), ByteArray(16), 1).code()
        )
        assertEquals(
            ErrorCode.PROTOCOL_INVALID_FIELD,
            Invitation.create(1, ByteArray(32), ByteArray(32), ByteArray(32), 0).code()
        )
    }

    @Test
    fun `close zeroes the secret and toString is redacted`() {
        val created = invitation()
        assertEquals("Invitation(redacted)", created.toString())
        created.close()
        assertArrayEquals(ByteArray(32), created.pairingSecret())
    }

    @Test
    fun `base32 decode is the strict inverse of encode`() = runTest {
        checkAll(config, Arb.byteArray(Arb.int(0..64), Arb.byte())) { bytes ->
            val encoded = Base32.encode(bytes)
            assertArrayEquals(bytes, Base32.decode(encoded))
            assertArrayEquals(bytes, Base32.decode(encoded.uppercase()))
        }
        // Lengths encode never produces, characters outside the alphabet, and non-zero trailing bits.
        assertNull(Base32.decode("a"))
        assertNull(Base32.decode("abc"))
        assertNull(Base32.decode("aa1a"))
        assertNull(Base32.decode("ab"))
        assertArrayEquals(ByteArray(0), Base32.decode(""))
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
