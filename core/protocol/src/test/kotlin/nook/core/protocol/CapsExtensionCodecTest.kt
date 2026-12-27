package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.error.ErrorFamily
import nook.core.common.result.Outcome
import nook.core.protocol.session.Capabilities
import nook.core.protocol.session.ControlCodec
import nook.core.protocol.session.ControlMessage
import nook.core.protocol.session.DecodedControl
import nook.core.protocol.shared.ProtocolFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The Caps extension (ADR-107, PROTOCOL.md sections 5 and 10): feature bits 32 to 63 in a trailing u32, written only
 * for a partner on minor 2 or later. Golden bytes for both forms, the minor-1 form as older builds send it, refusals,
 * a 64-bit round-trip property and a totality sweep (the shared mutation fuzzer runs it too, ProtocolFuzzTest).
 */
class CapsExtensionCodecTest {

    private fun Outcome<DecodedControl>.caps(): Capabilities {
        val decoded = (this as? Outcome.Success)?.value ?: throw AssertionError("$this")
        return ((decoded as DecodedControl.Message).message as ControlMessage.Caps).capabilities
    }

    private fun Outcome<*>.code(): ErrorCode = (this as? Outcome.Failure)?.error?.code ?: throw AssertionError("$this")

    @Test
    fun `the long form for a minor-2 partner matches the frozen corpus`() {
        val bytes = ControlCodec.encode(ControlMessage.Caps(SAMPLE), peerMinor = 2)
        assertEquals(LONG_HEX, bytes.toHex())
        assertEquals(ControlCodec.CAPS_EXTENDED_SIZE, bytes.size)
        assertEquals(SAMPLE, ControlCodec.decode(LONG_HEX.fromHex(), senderMinor = 2).caps())
        // Bit 63 is the sign bit of the Long: it survives the trip like every other.
        assertTrue(ProtocolFeatures.has(SAMPLE.features, 1L shl SIGN_BIT))
    }

    @Test
    fun `the short form for an older partner drops bits 32 to 63 and never clamps`() {
        val bytes = ControlCodec.encode(ControlMessage.Caps(SAMPLE), peerMinor = 1)
        assertEquals(SHORT_HEX, bytes.toHex())
        assertEquals(ControlCodec.CAPS_SIZE, bytes.size)
        // Bits 0 to 31 are exactly the sender's: a clamp to 0xFFFFFFFF would have announced every low feature.
        assertEquals(SAMPLE.features and U32, ControlCodec.decode(bytes, senderMinor = 1).caps().features)
        assertEquals(SHORT_HEX, ControlCodec.encode(ControlMessage.Caps(SAMPLE), peerMinor = 0).toHex())
    }

    @Test
    fun `a Caps as minor-1 builds send it still parses on this build`() {
        val old = MINOR_ONE_HEX.fromHex()
        val expected = Capabilities(41, 1, ProtocolFeatures.SHARED_SYNC or ProtocolFeatures.BUDDY)
        assertEquals(expected, ControlCodec.decode(old, senderMinor = 1).caps())
        // A newer minor may send the short form (it reads as bits 32 to 63 off) ...
        assertEquals(expected, ControlCodec.decode(old, senderMinor = 3).caps())
        // ... but a minor-2 sender always writes the extension: the short form from it is not a second encoding.
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, ControlCodec.decode(old, senderMinor = 2).code())
    }

    @Test
    fun `an older build ignores the extension instead of failing`() {
        // What a minor-1 build does with a long Caps from a newer minor: skips it (it never gets one, item 3).
        val seenByOld = ControlCodec.decode(LONG_HEX.fromHex(), senderMinor = 2, ownMinor = 1).caps()
        assertEquals(SAMPLE.features and U32, seenByOld.features)
    }

    @Test
    fun `wrong lengths and trailing garbage are refused`() {
        val long = LONG_HEX.fromHex()
        val short = SHORT_HEX.fromHex()
        // From a minor-1 sender only the short form is valid.
        assertEquals(ErrorCode.PROTOCOL_TRAILING_BYTES, ControlCodec.decode(long, senderMinor = 1).code())
        assertEquals(ErrorCode.PROTOCOL_TRAILING_BYTES, ControlCodec.decode(short + 0, senderMinor = 1).code())
        // From a minor-2 sender: exactly 14 bytes. Every shorter cut, the short form included, is truncated.
        (1 until ControlCodec.CAPS_EXTENDED_SIZE).forEach { size ->
            assertEquals("size $size", ErrorCode.PROTOCOL_TRUNCATED, ControlCodec.decode(long.copyOf(size), 2).code())
        }
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, ControlCodec.decode(short, senderMinor = 2).code())
        listOf(byteArrayOf(0), ByteArray(4), ByteArray(40)).forEach { garbage ->
            assertEquals(ErrorCode.PROTOCOL_TRAILING_BYTES, ControlCodec.decode(long + garbage, 2).code())
        }
        // From a newer minor, fields after the extension are skipped, as for every control type, and a short form
        // (or one with fewer than four bytes after it) reads as bits 32 to 63 off.
        assertEquals(SAMPLE, ControlCodec.decode(long + ByteArray(5) { 9 }, senderMinor = 3).caps())
        assertEquals(SAMPLE.features and U32, ControlCodec.decode(short, 3).caps().features)
        assertEquals(SAMPLE.features and U32, ControlCodec.decode(short + byteArrayOf(1, 2), 3).caps().features)
    }

    @Test
    fun `all 64 feature bits round trip between minor-2 phones`() = runTest {
        checkAll(
            PropTestConfig(iterations = 2_000),
            Arb.long(0L..U32),
            Arb.int(0..BYTE_MAX),
            Arb.long(),
        ) { version, minor, features ->
            val caps = Capabilities(version, minor, features)
            val long = ControlCodec.encode(ControlMessage.Caps(caps), peerMinor = ProtocolVersion.MINOR)
            assertEquals(ControlCodec.CAPS_EXTENDED_SIZE, long.size)
            assertEquals(caps, ControlCodec.decode(long, ProtocolVersion.MINOR).caps())
            val short = ControlCodec.encode(ControlMessage.Caps(caps), peerMinor = 1)
            assertEquals(ControlCodec.CAPS_SIZE, short.size)
            assertEquals(caps.copy(features = features and U32), ControlCodec.decode(short, 1).caps())
        }
    }

    @Test
    fun `every cut and every extension of both forms gives a value or a protocol error`() {
        val random = Random(SEED)
        val inputs = listOf(LONG_HEX.fromHex(), SHORT_HEX.fromHex()).flatMap { form ->
            (0..form.size + 8).map { size ->
                form.copyOf(size).also { if (size > form.size) random.nextBytes(it, form.size, size) }
            }
        }
        val minors = (0..3).flatMap { sender -> (1..2).map { own -> sender to own } }
        inputs.forEach { input ->
            minors.forEach { (sender, own) -> assertTotal(ControlCodec.decode(input, sender, own)) }
        }
    }

    private fun assertTotal(outcome: Outcome<DecodedControl>) {
        if (outcome is Outcome.Failure) assertEquals(ErrorFamily.Protocol, outcome.error.code.family)
    }

    private companion object {
        const val U32 = 0xFFFF_FFFFL
        const val BYTE_MAX = 0xFF
        const val SIGN_BIT = 63
        const val SEED = 107L

        /** VP9 (bit 1), shared sync (16), buddy (30) and two extension bits, 40 and 63 (the sign bit). */
        val SAMPLE = Capabilities(
            appVersionCode = 0x0102_0304,
            protocolMinor = 2,
            features = (1L shl 1) or ProtocolFeatures.SHARED_SYNC or ProtocolFeatures.BUDDY or (1L shl 40) or
                (1L shl SIGN_BIT),
        )

        /** Type 2, app version, minor 2, bits 0 to 31, bits 32 to 63. */
        const val LONG_HEX = "02" + "01020304" + "02" + "40010002" + "80000100"

        /** The same without the extension. */
        const val SHORT_HEX = "02" + "01020304" + "02" + "40010002"

        /** As a minor-1 build (v0.41.0) sends it: app version 41, minor 1, shared sync and buddy backup. */
        const val MINOR_ONE_HEX = "02" + "00000029" + "01" + "40010000"
    }
}
