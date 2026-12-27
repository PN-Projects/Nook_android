package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.constant
import io.kotest.property.arbitrary.element
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.errorOrNull
import nook.core.protocol.signaling.ManualCode
import nook.core.protocol.signaling.ManualCodeAssembler
import nook.core.protocol.signaling.SignalingEnvelope
import nook.core.protocol.text.Base32
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** PROTOCOL.md section 2.9, ADR-116: the manual code frames an envelope unchanged, checks typing, and is bounded. */
class ManualCodeTest {
    private val config = PropTestConfig(seed = 20_261_227L, iterations = 120)
    private val sizes = listOf(256, 1024, 4096, 12_288).map { SignalingEnvelope.HEADER_SIZE + 40 + it + 64 }

    /** Envelope-shaped bytes: the header's sealed length field matches the size. Contents are opaque here. */
    private fun envelope(size: Int, seed: Long): ByteArray {
        val bytes = ByteArray(size).also { Random(seed).nextBytes(it) }
        val sealed = size - SignalingEnvelope.HEADER_SIZE - SignalingEnvelope.SIGNATURE_SIZE
        bytes[43] = (sealed ushr 8).toByte()
        bytes[44] = sealed.toByte()
        return bytes
    }

    private fun <T> Outcome<T>.value(): T = (this as? Outcome.Success)?.value ?: throw AssertionError("$this")

    private fun Outcome<*>.code(): ErrorCode? = errorOrNull()?.code

    @Test
    fun `text round trips for every envelope size, with spaces and line breaks a messenger adds`() = runTest {
        checkAll(config, Arb.element(sizes), Arb.long(), Arb.int(1..200)) { size, seed, every ->
            val original = envelope(size, seed)
            val text = ManualCode.toText(original)
            assertTrue(text.startsWith(ManualCode.PREFIX))
            assertTrue(text.length <= ManualCode.PREFIX.length + 19_906)
            assertArrayEquals(original, ManualCode.parseText(text).value())
            val body = text.removePrefix(ManualCode.PREFIX).lowercase().chunked(every).joinToString("\n - ")
            val wrapped = "Here: nooks1:\n" + body + " thanks, love"
            assertArrayEquals(original, ManualCode.parseText(wrapped).value())
        }
    }

    @Test
    fun `parts reassemble in any order and with repeats`() = runTest {
        checkAll(config, Arb.element(sizes), Arb.long()) { size, seed ->
            val original = envelope(size, seed)
            val parts = ManualCode.qrTexts(original)
            assertTrue(parts.size <= ManualCode.MAX_PARTS)
            if (parts.size == 1) {
                assertEquals(ManualCode.toText(original), parts.single())
                assertTrue(parts.single().length <= ManualCode.SINGLE_QR_MAX_CHARS)
            }
            assertTrue(parts.all { it.length <= ManualCode.MAX_PART_INPUT_LENGTH })
            val assembler = ManualCodeAssembler()
            val order = parts.indices.shuffled(Random(seed)) + parts.indices
            var result: ManualCodeAssembler.Result? = null
            for (index in order) {
                result = assembler.offer(parts[index])
                if (result is ManualCodeAssembler.Result.Complete) break
            }
            assertArrayEquals(original, (result as ManualCodeAssembler.Result.Complete).envelope)
        }
    }

    @Test
    fun `the largest envelope needs 25 parts and a small one is a single QR code`() {
        assertEquals(25, ManualCode.qrTexts(envelope(SignalingEnvelope.MAX_FRAME_SIZE, 1)).size)
        assertEquals(1, ManualCode.qrTexts(envelope(SignalingEnvelope.MIN_FRAME_SIZE, 1)).size)
    }

    @Test
    fun `a part of a newer code starts over and stale parts never mix in`() {
        val old = ManualCode.qrTexts(envelope(sizes[2], 1))
        val fresh = ManualCode.qrTexts(envelope(sizes[2], 2))
        val assembler = ManualCodeAssembler()
        old.dropLast(1).forEach { assembler.offer(it) }
        assertEquals(ManualCodeAssembler.Result.Progress(1, fresh.size), assembler.offer(fresh[0]))
        assertEquals(ManualCodeAssembler.Result.Progress(1, fresh.size), assembler.offer(fresh[0]))
        fresh.drop(1).dropLast(1).forEach { assembler.offer(it) }
        val done = assembler.offer(fresh.last()) as ManualCodeAssembler.Result.Complete
        assertArrayEquals(envelope(sizes[2], 2), done.envelope)
        assertTrue(assembler.offer("a QR code of something else") is ManualCodeAssembler.Result.Ignored)
    }

    @Test
    fun `a typing error fails the checksum`() {
        val text = ManualCode.toText(envelope(sizes[1], 3))
        val position = ManualCode.PREFIX.length + 500
        val other = if (text[position] == 'Q') 'R' else 'Q'
        val changed = text.substring(0, position) + other + text.substring(position + 1)
        assertEquals(ErrorCode.PROTOCOL_MALFORMED, ManualCode.parseText(changed).code())
        assertEquals(ErrorCode.PROTOCOL_MALFORMED, ManualCode.parseText(text.dropLast(10)).code())
        assertEquals(ErrorCode.PROTOCOL_MALFORMED, ManualCode.parseText("NOOK1:" + text.drop(7)).code())
    }

    @Test
    fun `input past the bounds is refused before it is read`() {
        assertEquals(
            ErrorCode.PROTOCOL_OVERSIZE,
            ManualCode.parseText(ManualCode.PREFIX + "A".repeat(ManualCode.MAX_INPUT_LENGTH)).code(),
        )
        assertEquals(
            ErrorCode.PROTOCOL_OVERSIZE,
            ManualCode.parsePart(ManualCode.PART_PREFIX + "A".repeat(ManualCode.MAX_PART_INPUT_LENGTH)).code(),
        )
        // A header whose sealed length is not a padding bucket names no envelope size.
        val bad = envelope(sizes[0], 4).also { it[44] = (it[44] + 1).toByte() }
        val text = ManualCode.PREFIX + Base32.encode(bad + ByteArray(4)).uppercase()
        assertEquals(ErrorCode.PROTOCOL_MALFORMED, ManualCode.parseText(text).code())
    }

    @Test
    fun `parsers are total on arbitrary input`() = runTest {
        val fuzz = PropTestConfig(seed = 20_261_228L, iterations = 2_000)
        checkAll(fuzz, Arb.string(0..3_000), Arb.byteArray(Arb.int(0..700), Arb.byte())) { text, bytes ->
            val assembler = ManualCodeAssembler()
            ManualCode.parseText(text)
            ManualCode.parseText(ManualCode.PREFIX + text)
            ManualCode.parsePart(ManualCode.PART_PREFIX + text)
            val encoded = Base32.encode(bytes).uppercase()
            assembler.offer(ManualCode.PART_PREFIX + encoded)
            assembler.offer(ManualCode.PREFIX + encoded)
        }
        checkAll(fuzz, Arb.byteArray(Arb.constant(518), Arb.byte())) { part ->
            part[1] = 25
            part[0] = (part[0].toInt() and 0x1F).toByte()
            ManualCodeAssembler().offer(
                ManualCode.PART_PREFIX + Base32.encode(part).uppercase(),
            )
        }
    }
}
