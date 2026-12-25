package nook.core.protocol

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.long
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.error.ErrorFamily
import nook.core.common.result.Outcome
import nook.core.protocol.sealed.RevealAt
import nook.core.protocol.sealed.SealedCodec
import nook.core.protocol.sealed.SealedLetter
import nook.core.protocol.text.StrictUtf8
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The sealed letter value (ADR-089, PROTOCOL.md section 12.5): golden bytes, a round-trip property, bounds, and a
 * total parser over truncated, mutated, oversize and random input.
 */
class SealedCodecTest {
    private val moment = RevealAt.Moment(JAN_1_2026)
    private val local = RevealAt.LocalMinute(JAN_1_2026 / MINUTE)

    @Test
    fun `the layout matches PROTOCOL section 12_5`() {
        val hi = SealedCodec.encode(SealedLetter(moment, "hi"))!!
        assertEquals("010101" + "0000019b76daa800" + "0002" + "6869", hi.hex())
        val theirs = SealedCodec.encode(SealedLetter(local, "é"))!!
        assertEquals("010102" + "0000000001c16dc0" + "0002" + "c3a9", theirs.hex())
        assertEquals(SealedLetter(local, "é"), SealedCodec.decode(theirs).value())
    }

    @Test
    fun `every letter that fits round-trips exactly`() = runTest {
        checkAll(
            PropTestConfig(iterations = 500),
            Arb.string(1..700),
            Arb.boolean(),
            Arb.long(SealedCodec.MIN_EPOCH_MILLIS..SealedCodec.MAX_EPOCH_MILLIS),
        ) { text, isMoment, millis ->
            val at = if (isMoment) RevealAt.Moment(millis) else RevealAt.LocalMinute(millis / MINUTE)
            val letter = SealedLetter(at, text)
            val bytes = SealedCodec.encode(letter)
            val utf8 = StrictUtf8.encode(text)
            if (utf8 == null || utf8.size > SealedCodec.MAX_TEXT_BYTES) {
                assertNull(bytes)
            } else {
                assertNotNull(bytes)
                assertTrue(bytes!!.size <= SealedCodec.MAX_SIZE)
                assertEquals(letter, SealedCodec.decode(bytes).value())
            }
        }
    }

    @Test
    fun `bounds are enforced on both sides`() {
        val largest = SealedLetter(moment, "a".repeat(SealedCodec.MAX_TEXT_BYTES))
        assertEquals(SealedCodec.MAX_SIZE, SealedCodec.encode(largest)!!.size)
        assertTrue("fits one shared value", SealedCodec.MAX_SIZE <= 2048)
        assertNull(SealedCodec.encode(SealedLetter(moment, "a".repeat(SealedCodec.MAX_TEXT_BYTES + 1))))
        assertNull(SealedCodec.encode(SealedLetter(moment, "")))
        assertNull(SealedCodec.encode(SealedLetter(moment, "\uD800")))
        assertNull(SealedCodec.encode(SealedLetter(RevealAt.Moment(SealedCodec.MIN_EPOCH_MILLIS - 1), "a")))
        assertNull(SealedCodec.encode(SealedLetter(RevealAt.Moment(SealedCodec.MAX_EPOCH_MILLIS + 1), "a")))
        assertNull(SealedCodec.encode(SealedLetter(RevealAt.LocalMinute(SealedCodec.MAX_LOCAL_MINUTE + 1), "a")))
        assertNull(SealedCodec.encode(SealedLetter(RevealAt.LocalMinute(Long.MIN_VALUE), "a")))
    }

    @Test
    fun `malformed values are refused with typed errors`() {
        val good = SealedCodec.encode(SealedLetter(moment, "hi"))!!
        fun with(index: Int, value: Int) = good.copyOf().also { it[index] = value.toByte() }
        val early = good.copyOf().also { it.fill(0, 3, 11) }
        val cases = mapOf(
            "empty" to (ByteArray(0) to ErrorCode.PROTOCOL_TRUNCATED),
            "version 2" to (with(0, 2) to ErrorCode.PROTOCOL_UNSUPPORTED_VERSION),
            "photo kind" to (with(1, 2) to ErrorCode.PROTOCOL_UNKNOWN_TYPE),
            "mode 0" to (with(2, 0) to ErrorCode.PROTOCOL_INVALID_FIELD),
            "mode 3" to (with(2, 3) to ErrorCode.PROTOCOL_INVALID_FIELD),
            "time negative" to (with(3, 0x80) to ErrorCode.PROTOCOL_INVALID_FIELD),
            "time before 2020" to (early to ErrorCode.PROTOCOL_INVALID_FIELD),
            "zero length text" to (with(12, 0) to ErrorCode.PROTOCOL_INVALID_FIELD),
            "length past end" to (with(12, 3) to ErrorCode.PROTOCOL_TRUNCATED),
            "bad utf-8" to (with(13, 0xC3) to ErrorCode.PROTOCOL_INVALID_FIELD),
            "trailing byte" to (good + 0 to ErrorCode.PROTOCOL_TRAILING_BYTES),
            "oversize" to (ByteArray(SealedCodec.MAX_SIZE + 1) to ErrorCode.PROTOCOL_OVERSIZE),
        )
        cases.forEach { (name, case) ->
            val (bytes, code) = case
            assertEquals(name, code, (SealedCodec.decode(bytes) as? Outcome.Failure)?.error?.code)
        }
    }

    @Test
    fun `every truncation of a valid value is refused`() {
        val good = SealedCodec.encode(SealedLetter(local, "a sealed letter ✉"))!!
        for (size in 0 until good.size) {
            val outcome = SealedCodec.decode(good.copyOf(size))
            assertTrue("prefix $size", outcome is Outcome.Failure)
        }
    }

    @Test
    fun `mutated and random input never throws and fails only with protocol errors`() {
        val random = Random(SEED)
        val corpus = listOf(
            SealedCodec.encode(SealedLetter(moment, "hi"))!!,
            SealedCodec.encode(SealedLetter(local, "x".repeat(SealedCodec.MAX_TEXT_BYTES)))!!,
            SealedCodec.encode(SealedLetter(local, "日本 🎬"))!!,
        )
        repeat(ITERATIONS) { round ->
            val input = if (round % 4 == 0) {
                random.nextBytes(random.nextInt(0, SealedCodec.MAX_SIZE + 64))
            } else {
                mutate(corpus[round % corpus.size], random)
            }
            val outcome = try {
                SealedCodec.decode(input)
            } catch (thrown: Throwable) {
                throw AssertionError("decode threw on ${input.size} bytes (round $round)", thrown)
            }
            if (outcome is Outcome.Failure) {
                assertEquals(ErrorFamily.Protocol, outcome.error.code.family)
            } else {
                // Whatever decodes encodes back to the same bytes: one encoding per letter.
                val letter = outcome.value()
                assertTrue(SealedCodec.encode(letter)!!.contentEquals(input))
            }
        }
    }

    @Test
    fun `letters never print their text`() {
        assertFalse(SealedLetter(moment, "secret words").toString().contains("secret"))
    }

    private fun mutate(seed: ByteArray, random: Random): ByteArray {
        var data = seed.copyOf()
        repeat(random.nextInt(1, 4)) {
            data = when (random.nextInt(4)) {
                0 -> data.also { if (it.isNotEmpty()) it[random.nextInt(it.size)] = random.nextInt(256).toByte() }
                1 -> data.copyOf(random.nextInt(0, data.size + 1))
                2 -> data + random.nextBytes(random.nextInt(1, 8))
                else -> data.also {
                    if (it.isNotEmpty()) {
                        val i = random.nextInt(it.size)
                        it[i] = (it[i].toInt() xor (1 shl random.nextInt(8))).toByte()
                    }
                }
            }
        }
        return data
    }

    private fun Outcome<SealedLetter>.value(): SealedLetter = (this as Outcome.Success).value

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private companion object {
        const val JAN_1_2026 = 1_767_225_600_000L
        const val MINUTE = 60_000L
        const val SEED = 89L
        const val ITERATIONS = 20_000
    }
}
