package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.error.ErrorFamily
import nook.core.common.result.Outcome
import nook.core.protocol.overlay.OverlayCodec
import nook.core.protocol.overlay.OverlayMessage
import nook.core.protocol.overlay.OverlayText
import nook.core.protocol.shared.ProtocolFeatures
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** On-screen text on the overlay channel (PROTOCOL.md section 9.2, ADR-113): golden, property, refusal and fuzz. */
class OverlayTextCodecTest {

    /**
     * Written by hand from the PROTOCOL.md section 9.2 table, not by this code; [pad] only appends the zero bytes the
     * table describes. Never edit an entry: a later format takes a new feature bit and new entries.
     */
    @Test
    fun `golden texts decode and encode exactly`() {
        val golden = mapOf(
            "02024869" to "Hi",
            "0202c3a9" to "\u00E9",
            "0204f09f9882" to "\uD83D\uDE02",
            "02076f6b20f09f918d" to "ok \uD83D\uDC4D",
        )
        assertEquals(
            "the padded Hi, written out",
            "02024869" + "00".repeat(118),
            pad("02024869"),
        )
        golden.forEach { (prefix, text) ->
            val hex = pad(prefix)
            assertEquals(hex, encode(text).hex())
            assertEquals(OverlayMessage.Text(text), (OverlayCodec.decode(hex.unhex()) as Outcome.Success).value)
        }
        assertEquals("the feature bit is frozen", 1L shl 32, ProtocolFeatures.OVERLAY_TEXT)
        assertEquals("the type is frozen", 2, OverlayCodec.TEXT)
    }

    @Test
    fun `every text payload is exactly 122 bytes, so its size never tells its length`() {
        listOf("a", "Hi", "ok \uD83D\uDC4D", "a".repeat(OverlayText.MAX_BYTES - 1)).forEach { text ->
            assertEquals(text.length.toString(), OverlayCodec.TEXT_MAX_SIZE, encode(text).size)
        }
    }

    @Test
    fun `a nonzero padding byte is refused`() {
        val valid = encode("Hi")
        for (index in 4 until OverlayCodec.TEXT_MAX_SIZE) {
            listOf(0x01, 0x20, 0x61, 0xFF).forEach { value ->
                val mutated = valid.copyOf().also { it[index] = value.toByte() }
                assertEquals("$index=$value", ErrorCode.PROTOCOL_INVALID_FIELD, OverlayCodec.decode(mutated).code())
            }
        }
    }

    @Test
    fun `the longest text is 120 bytes and fills a 122 byte payload`() {
        val longest = encode("a".repeat(OverlayText.MAX_BYTES))
        assertEquals(OverlayCodec.TEXT_MAX_SIZE, longest.size)
        assertEquals(OverlayMessage.Text("a".repeat(120)), (OverlayCodec.decode(longest) as Outcome.Success).value)
        val longestEmoji = "\uD83D\uDE02".repeat(OverlayText.MAX_BYTES / 4)
        assertEquals(OverlayCodec.TEXT_MAX_SIZE, encode(longestEmoji).size)
    }

    @Test
    fun `malformed, refused and badly sized texts are refused with their typed error`() {
        assertTrue("the control: one letter", OverlayCodec.decode(pad("020161").unhex()) is Outcome.Success)
        val bounded = listOf(
            "0200" + "00".repeat(120), // empty
            "02" + "79" + "61".repeat(121), // 121 bytes: above the bound
            "02ff" + "61".repeat(255), // a length the bound refuses before reading
        )
        val refused = listOf(
            "02010a", // a line break
            "020109", // a tab
            "02017f", // DEL, a control character
            "0203e280ae", // U+202E right-to-left override
            "0203e281a6", // U+2066 left-to-right isolate
            "0203e2808f", // U+200F right-to-left mark
            "0202d89c", // U+061C Arabic letter mark
            "0203e280a8", // U+2028 line separator
            "0202c328", // malformed UTF-8
            "0203eda080", // an encoded surrogate
            "0202c0af", // an overlong form
            "020120", // blank
            "0204e2808b61", // U+200B zero-width space, then a
            "0204e2816061", // U+2060 word joiner, then a
            "0204efbbbf61", // U+FEFF, then a
            "0204efbfb961", // U+FFF9 interlinear annotation anchor, then a
            "020561f3a081a1", // a, then the tag letter a (U+E0061)
            "0203e385a4", // U+3164 Hangul filler alone: draws nothing
            "0203e2a080", // U+2800 braille blank alone
            "0206e1859fe185a0", // U+115F and U+1160 alone
            "0203efbea0", // U+FFA0 halfwidth Hangul filler alone
            "020c61" + "cc81".repeat(5) + "62", // a with five stacked acute accents
        ).map(::pad)
        (bounded + refused).forEach { hex ->
            assertEquals(hex, ErrorCode.PROTOCOL_INVALID_FIELD, OverlayCodec.decode(hex.unhex()).code())
        }
        assertTrue(
            "four marks in a row are fine",
            OverlayCodec.decode(pad("020961" + "cc81".repeat(4)).unhex()) is Outcome.Success,
        )
        assertTrue(
            "the joiners stay: a ZWJ emoji sequence",
            OverlayCodec.decode(pad("020bf09f91a8e2808df09f91a9").unhex()) is Outcome.Success,
        )
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, OverlayCodec.decode("02".unhex()).code())
        assertEquals(ErrorCode.PROTOCOL_TRUNCATED, OverlayCodec.decode("020248".unhex()).code())
        assertEquals("unpadded", ErrorCode.PROTOCOL_TRUNCATED, OverlayCodec.decode("02024869".unhex()).code())
        val short = pad("02024869").unhex().copyOf(OverlayCodec.TEXT_MAX_SIZE - 1)
        assertEquals("one padding byte short", ErrorCode.PROTOCOL_TRUNCATED, OverlayCodec.decode(short).code())
        assertEquals(
            ErrorCode.PROTOCOL_TRAILING_BYTES,
            OverlayCodec.decode(pad("02024869").unhex() + 0).code(),
        )
    }

    @Test
    fun `the encoder refuses what the decoder would`() {
        listOf(
            "", "   ", "a\nb", "a".repeat(121), "\u202Eabc", "x\u2069", "\uD800", "a\u200Eb", "\u0000",
            "a\u200Bb", "\u3164", "\u2800 \u3164", "\u200D", "\u00A0", "a" + "\u0301".repeat(5),
            "\uD83C\uDFF4\uDB40\uDC67",
        )
            .forEach { text ->
                assertEquals(text.length.toString(), ErrorCode.PROTOCOL_INVALID_FIELD, encodeCode(text))
            }
    }

    @Test
    fun `fit cleans, trims and cuts at a character boundary`() {
        assertEquals("Landed", OverlayText.fit("  Lan\nded\u202E "))
        assertEquals("", OverlayText.fit(" \u202E\n\t "))
        assertEquals("a".repeat(120), OverlayText.fit("a".repeat(500)))
        // 119 bytes of 'a' and a 4-byte emoji do not fit: the emoji is dropped whole, never split.
        assertEquals("a".repeat(119), OverlayText.fit("a".repeat(119) + "\uD83D\uDE02"))
        assertEquals("ok \uD83D\uDC4D", OverlayText.fit("ok \uD83D\uDC4D"))
        assertEquals("ab", OverlayText.fit("a\u200Fb"))
        assertEquals("ab", OverlayText.fit("a\uD800b"))
        assertEquals("ab", OverlayText.fit("a\u200B\uFEFF\u2060b"))
        assertEquals("nothing visible is left", "", OverlayText.fit(" \u3164\u2800\u200D\uFFA0 "))
        val taggedFlag = "\uD83C\uDFF4\uDB40\uDC67\uDB40\uDC7F"
        assertEquals("tags dropped, the flag stays", "\uD83C\uDFF4", OverlayText.fit(taggedFlag))
        assertEquals("a" + "\u0301".repeat(4) + "b", OverlayText.fit("a" + "\u0301".repeat(60) + "b"))
        // A dropped format character never joins two runs into one that is too long.
        val split = "a" + "\u0301".repeat(3) + "\u200B" + "\u0301".repeat(3)
        assertEquals("a" + "\u0301".repeat(4), OverlayText.fit(split))
        val couple = "\uD83D\uDC68\u200D\uD83D\uDC69"
        assertEquals("the joiner stays", couple, OverlayText.fit(couple))
    }

    @Test
    fun `fit always yields text the codec round trips`() = runTest {
        checkAll(PropTestConfig(seed = 113, iterations = 2_000), Arb.string(0..300)) { typed ->
            val fitted = OverlayText.fit(typed)
            assertTrue(OverlayText.utf8Bytes(fitted) <= OverlayText.MAX_BYTES)
            assertEquals("fit is idempotent", fitted, OverlayText.fit(fitted))
            if (fitted.isNotEmpty()) {
                assertTrue(OverlayText.isText(fitted))
                val bytes = encode(fitted)
                assertEquals(OverlayCodec.TEXT_MAX_SIZE, bytes.size)
                assertEquals(OverlayMessage.Text(fitted), (OverlayCodec.decode(bytes) as Outcome.Success).value)
            } else {
                assertFalse(OverlayText.isText(fitted))
            }
        }
    }

    @Test
    fun `every single byte mutation of a text is refused or decodes to exactly what it encodes`() {
        listOf("Hi", "\u00E9t\u00E9", "ok \uD83D\uDC4D").forEach { text ->
            val valid = encode(text)
            for (index in valid.indices) {
                for (value in 0..BYTE_MAX) assertRefusedOrExact(valid.copyOf().also { it[index] = value.toByte() })
            }
        }
    }

    @Test
    fun `random text payloads never escape the protocol error family`() = runTest {
        checkAll(
            PropTestConfig(seed = 213, iterations = 5_000),
            Arb.byteArray(Arb.int(0..OverlayCodec.TEXT_MAX_SIZE + 2), Arb.byte()),
        ) { tail ->
            assertRefusedOrExact(byteArrayOf(OverlayCodec.TEXT.toByte()) + tail)
        }
    }

    @Test
    fun `a text never shows its content in a log line`() {
        assertFalse(OverlayMessage.Text("our secret plan").toString().contains("secret"))
    }

    private fun encode(text: String): ByteArray =
        (OverlayCodec.encode(OverlayMessage.Text(text)) as Outcome.Success).value

    /** A text payload's leading hex, followed by the zero padding up to [OverlayCodec.TEXT_MAX_SIZE] bytes. */
    private fun pad(hex: String): String = hex + "00".repeat(OverlayCodec.TEXT_MAX_SIZE - hex.length / 2)

    private fun encodeCode(text: String): ErrorCode? = OverlayCodec.encode(OverlayMessage.Text(text)).code()

    private fun assertRefusedOrExact(bytes: ByteArray) {
        when (val outcome = OverlayCodec.decode(bytes)) {
            is Outcome.Success -> {
                val again = (OverlayCodec.encode(outcome.value) as Outcome.Success).value
                assertTrue("a decoded message re-encodes to its input", again.contentEquals(bytes))
            }
            is Outcome.Failure -> assertEquals(ErrorFamily.Protocol, outcome.error.code.family)
        }
    }

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and BYTE_MAX) }

    private fun String.unhex(): ByteArray = chunked(2).map { it.toInt(HEX).toByte() }.toByteArray()

    private companion object {
        const val BYTE_MAX = 0xFF
        const val HEX = 16
    }
}
