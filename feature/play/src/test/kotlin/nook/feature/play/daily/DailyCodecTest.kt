package nook.feature.play.daily

import nook.core.protocol.chat.MessageId
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The daily answer value (ADR-095, PROTOCOL.md section 12.5): golden bytes, round trip, totality, strictness. */
class DailyCodecTest {
    private val commitment = ByteArray(32) { it.toByte() }
    private val nonce = ByteArray(32) { (0xA0 + it).toByte() }

    @Test
    fun `golden commit bytes`() {
        val bytes = DailyCodec.encode(DailyValue.Commit(DAY, 17, commitment))
        assertEquals("01010000514c0011" + commitment.hex(), bytes.hex())
        assertEquals(DailyCodec.COMMIT_BYTES, bytes.size)
    }

    @Test
    fun `golden reveal bytes`() {
        val bytes = DailyCodec.encode(DailyValue.Reveal(DAY, 17, commitment, nonce, "hi"))
        assertEquals("01020000514c0011" + commitment.hex() + nonce.hex() + "0002" + "6869", bytes.hex())
    }

    @Test
    fun `a commitment carries no answer and has one fixed size`() {
        // Whatever the answer, a commit is the same 40 bytes: not even the answer's length leaks before the reveal.
        val item = MessageId.of(0, ByteArray(10))
        listOf("a", "a much longer answer about our first holiday").forEach { text ->
            val record = DailyRecord(DAY, 1, item, nonce, text)
            val bytes = DailyCodec.encode(DailyValue.Commit(DAY, 1, DailyLedger.commitmentOf(record)))
            assertEquals(DailyCodec.COMMIT_BYTES, bytes.size)
            assertTrue(!bytes.contains(text.toByteArray()) && !bytes.contains(nonce))
        }
    }

    @Test
    fun `property - values round trip`() {
        val random = Random(SEED)
        repeat(RUNS) {
            val day = random.nextInt(DailyCalendar.FIRST_DAY, DailyCalendar.LAST_DAY + 1)
            val question = random.nextInt(1, 0x10000)
            val c = random.nextBytes(32)
            val value: DailyValue = if (random.nextBoolean()) {
                DailyValue.Commit(day, question, c)
            } else {
                DailyValue.Reveal(day, question, c, random.nextBytes(32), answer(random))
            }
            val decoded = requireNotNull(DailyCodec.decode(DailyCodec.encode(value)))
            assertEquals(value.day, decoded.day)
            assertEquals(value.question, decoded.question)
            assertArrayEquals(value.commitment, decoded.commitment)
            if (value is DailyValue.Reveal) {
                decoded as DailyValue.Reveal
                assertEquals(value.answer, decoded.answer)
                assertArrayEquals(value.nonce, decoded.nonce)
            } else {
                assertTrue(decoded is DailyValue.Commit)
            }
        }
    }

    @Test
    fun `truncation and trailing bytes are refused`() {
        val bytes = DailyCodec.encode(DailyValue.Reveal(DAY, 3, commitment, nonce, "a kind answer"))
        for (cut in 0 until bytes.size) assertNull(DailyCodec.decode(bytes.copyOf(cut)))
        assertNull(DailyCodec.decode(bytes + 0))
        assertNull(DailyCodec.decode(DailyCodec.encode(DailyValue.Commit(DAY, 3, commitment)) + 0))
    }

    @Test
    fun `fields out of range are refused`() {
        val good = DailyCodec.encode(DailyValue.Reveal(DAY, 3, commitment, nonce, "ok"))
        assertNull(DailyCodec.decode(good.copyOf().also { it[0] = 2 })) // version
        assertNull(DailyCodec.decode(good.copyOf().also { it[1] = 3 })) // phase
        assertNull(DailyCodec.decode(good.copyOf().also { it[2] = 0x7F })) // day far ahead
        val noQuestion = good.copyOf().also {
            it[6] = 0
            it[7] = 0
        }
        assertNull(DailyCodec.decode(noQuestion))
        val lengthAt = DailyCodec.COMMIT_BYTES + 32
        assertNull(DailyCodec.decode(good.copyOf().also { it[lengthAt + 1] = 0 })) // empty answer
    }

    @Test
    fun `answers must be canonical text`() {
        val base = DailyCodec.encode(DailyValue.Reveal(DAY, 3, commitment, nonce, "ab"))
        val textAt = base.size - 2
        // Malformed UTF-8, a control character, a direction override and surrounding space are all refused.
        assertNull(DailyCodec.decode(base.copyOf().also { it[textAt] = 0xC0.toByte() }))
        assertNull(DailyCodec.decode(base.copyOf().also { it[textAt] = 0x07 }))
        assertNull(DailyCodec.decode(base.copyOf().also { it[textAt] = 0x20 }))
        val header = DailyCodec.encode(DailyValue.Commit(DAY, 3, commitment)).also { it[1] = 2 }
        val override = header + nonce + byteArrayOf(0, 3) + "\u202E".toByteArray(Charsets.UTF_8)
        assertNull(DailyCodec.decode(override))
    }

    @Test
    fun `fuzz - random and mutated input never crashes`() {
        val random = Random(SEED)
        val good = DailyCodec.encode(DailyValue.Reveal(DAY, 3, commitment, nonce, "a kind answer"))
        repeat(RUNS * 4) {
            DailyCodec.decode(random.nextBytes(random.nextInt(0, DailyCodec.MAX_BYTES + 8)))
            val mutated = good.copyOf().also { it[random.nextInt(it.size)] = random.nextInt().toByte() }
            DailyCodec.decode(mutated)
        }
    }

    private fun answer(random: Random): String {
        val alphabet = "abc xyz é☕\n"
        val length = random.nextInt(1, 60)
        val text = buildString { repeat(length) { append(alphabet[random.nextInt(alphabet.length)]) } }
        return (DailyAnswer.check(text) as? AnswerCheck.Valid)?.text ?: "ok"
    }

    private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

    private companion object {
        const val DAY = 20_812 // 2026-12-25
        const val SEED = 95
        const val RUNS = 500
    }
}
