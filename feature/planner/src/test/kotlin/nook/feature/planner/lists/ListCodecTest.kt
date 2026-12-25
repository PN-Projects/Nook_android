package nook.feature.planner.lists

import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.SharedCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The lists collection's value bytes (ADR-094, PROTOCOL.md section 12.5): golden bytes, round trips, totality. */
class ListCodecTest {
    private val list = checkNotNull(MessageId.fromBytes(ByteArray(MessageId.SIZE) { (it + 1).toByte() }))

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    @Test
    fun `golden bytes`() {
        assertEquals("010454726970", hex(ListCodec.encodeHeader("Trip")))
        assertEquals(
            "01" + "0102030405060708090a0b0c0d0e0f10" + "0004" + "4d696c6b",
            hex(ListCodec.encodeEntry(EntryValue(list, "Milk"))),
        )
        assertEquals("0101", hex(ListCodec.encodeCheck(true)))
        assertEquals("0100", hex(ListCodec.encodeCheck(false)))
        assertEquals("Trip", ListCodec.decodeHeader(ListCodec.encodeHeader("Trip")))
        assertEquals(EntryValue(list, "Milk"), ListCodec.decodeEntry(ListCodec.encodeEntry(EntryValue(list, "Milk"))))
        assertEquals(true, ListCodec.decodeCheck(byteArrayOf(1, 1)))
        assertEquals(false, ListCodec.decodeCheck(byteArrayOf(1, 0)))
    }

    @Test
    fun `the largest values fit one shared value`() {
        val name = "😀".repeat(ListText.MAX_NAME_CHARS)
        val text = "😀".repeat(ListText.MAX_ITEM_CHARS)
        assertEquals(ListCodec.MAX_HEADER_BYTES, ListCodec.encodeHeader(name).size)
        assertEquals(ListCodec.MAX_ENTRY_BYTES, ListCodec.encodeEntry(EntryValue(list, text)).size)
        assertTrue(ListCodec.MAX_ENTRY_BYTES <= SharedCodec.MAX_VALUE)
        assertEquals(name, ListCodec.decodeHeader(ListCodec.encodeHeader(name)))
        assertEquals(text, ListCodec.decodeEntry(ListCodec.encodeEntry(EntryValue(list, text)))?.text)
    }

    @Test
    fun `round trip of random valid texts`() {
        val random = Random(SEED)
        repeat(ROUNDS) {
            val name = randomText(random, ListText.MAX_NAME_CHARS)
            val text = randomText(random, ListText.MAX_ITEM_CHARS)
            val id = checkNotNull(MessageId.fromBytes(random.nextBytes(MessageId.SIZE)))
            if (ListText.nameProblem(name) == null) {
                assertEquals(name, ListCodec.decodeHeader(ListCodec.encodeHeader(name)))
            }
            if (ListText.itemProblem(text) == null) {
                val value = EntryValue(id, text)
                assertEquals(value, ListCodec.decodeEntry(ListCodec.encodeEntry(value)))
            }
        }
    }

    @Test
    fun `decoders refuse other versions, trailing bytes, bad lengths, bad text and bad flags`() {
        val header = ListCodec.encodeHeader("Trip")
        assertNull(ListCodec.decodeHeader(header.copyOf().also { it[0] = 2 }))
        assertNull(ListCodec.decodeHeader(header + byteArrayOf(0)))
        assertNull(ListCodec.decodeHeader(header.copyOf(header.size - 1)))
        assertNull(ListCodec.decodeHeader(byteArrayOf(1, 0)))
        // Malformed UTF-8, a control character, untrimmed text.
        assertNull(ListCodec.decodeHeader(byteArrayOf(1, 2, 0xC3.toByte(), 0x28)))
        assertNull(ListCodec.decodeHeader(byteArrayOf(1, 3, 'a'.code.toByte(), 0x0A, 'b'.code.toByte())))
        assertNull(ListCodec.decodeHeader(byteArrayOf(1, 2, ' '.code.toByte(), 'a'.code.toByte())))
        val entry = ListCodec.encodeEntry(EntryValue(list, "Milk"))
        assertNull(ListCodec.decodeEntry(entry.copyOf().also { it[0] = 0 }))
        assertNull(ListCodec.decodeEntry(entry + byteArrayOf(0)))
        assertNull(ListCodec.decodeEntry(entry.copyOf(entry.size - 1)))
        assertNull(ListCodec.decodeEntry(entry.copyOf().also { it[MessageId.SIZE + 2] = 9 }))
        assertNull(ListCodec.decodeCheck(byteArrayOf(1, 2)))
        assertNull(ListCodec.decodeCheck(byteArrayOf(2, 1)))
        assertNull(ListCodec.decodeCheck(byteArrayOf(1, 1, 0)))
        // An item text one character over the bound, as a partner could send it.
        val long = "a".repeat(ListText.MAX_ITEM_CHARS + 1).toByteArray()
        val oversized = byteArrayOf(1) + list.bytes + byteArrayOf(0, long.size.toByte()) + long
        assertNull(ListCodec.decodeEntry(oversized))
    }

    @Test
    fun `decoders are total on random and mutated input`() {
        val random = Random(SEED)
        val valid = listOf(
            ListCodec.encodeHeader("Groceries"),
            ListCodec.encodeEntry(EntryValue(list, "Coffee or tea")),
            ListCodec.encodeCheck(true),
        )
        repeat(FUZZ) {
            val bytes = if (random.nextBoolean()) {
                random.nextBytes(random.nextInt(0, ListCodec.MAX_ENTRY_BYTES + 8))
            } else {
                valid.random(random).copyOf().also { it[random.nextInt(it.size)] = random.nextInt().toByte() }
            }
            // Never throws; any result is either null or re-encodes to the same bytes.
            ListCodec.decodeHeader(bytes)?.let { assertArrayEquals(bytes, ListCodec.encodeHeader(it)) }
            ListCodec.decodeEntry(bytes)?.let { assertArrayEquals(bytes, ListCodec.encodeEntry(it)) }
            ListCodec.decodeCheck(bytes)?.let { assertArrayEquals(bytes, ListCodec.encodeCheck(it)) }
        }
    }

    @Test
    fun `texts are bounded in characters and bytes and refuse dangerous characters`() {
        assertEquals(null, ListText.itemProblem("a".repeat(ListText.MAX_ITEM_CHARS)))
        assertEquals(ListTextProblem.TooLong, ListText.itemProblem("a".repeat(ListText.MAX_ITEM_CHARS + 1)))
        assertEquals(ListTextProblem.TooLong, ListText.nameProblem("😀".repeat(ListText.MAX_NAME_CHARS + 1)))
        assertEquals(ListTextProblem.Empty, ListText.itemProblem(""))
        assertEquals(ListTextProblem.Characters, ListText.itemProblem("a\nb"))
        assertEquals(ListTextProblem.Characters, ListText.itemProblem("evil\u202Etxt"))
        assertEquals(ListTextProblem.Characters, ListText.itemProblem("a\u2066b"))
        assertEquals(ListTextProblem.Characters, ListText.itemProblem("a\uD83Db"))
        assertEquals(null, ListText.itemProblem("👩‍❤️‍👨 café"))
    }

    @Test
    fun `a checked register's identifier is an involution distinct from its entry`() {
        val random = Random(SEED)
        repeat(ROUNDS) {
            val id = checkNotNull(MessageId.fromBytes(random.nextBytes(MessageId.SIZE)))
            val register = ListCollections.checkIdOf(id)
            assertTrue(register != id)
            assertEquals(id, ListCollections.checkIdOf(register))
        }
    }

    private fun randomText(random: Random, max: Int): String {
        val alphabet = listOf("a", "Z", "7", " ", "é", "ß", "中", "😀", "👩‍❤️‍👨", "-", "'")
        val length = random.nextInt(1, max + 1)
        return buildString { repeat(length) { append(alphabet.random(random)) } }.trim().ifEmpty { "x" }
    }

    private companion object {
        const val SEED = 94
        const val ROUNDS = 500
        const val FUZZ = 5_000
    }
}
