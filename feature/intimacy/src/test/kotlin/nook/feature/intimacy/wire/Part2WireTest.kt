package nook.feature.intimacy.wire

import nook.core.protocol.shared.SharedCodec
import nook.feature.intimacy.crypto.PairSeal
import nook.feature.intimacy.gallery.GalleryEntry
import nook.feature.intimacy.gallery.GalleryIndex
import nook.feature.intimacy.gallery.GalleryIndexCodec
import nook.feature.intimacy.gallery.GalleryState
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Part 2's codecs (ADR-121): custom cards (0x0606), photo pieces (0x0607) and the gallery's index. Round trips, one
 * padded size whatever the content, every sealed value inside the engine's value bound, golden refusals, every
 * truncation and random bytes (total: a value or null, never an exception).
 */
class Part2WireTest {
    @Test
    fun `cards round-trip at one padded size, sealed inside the value bound`() {
        for (level in HeatLevel.entries) {
            for (text in listOf("Hi", "é".repeat(300), "😀".repeat(300))) {
                val bytes = CardWire.encode(CustomCard(level, text))
                assertEquals(CardWire.PLAIN_SIZE, bytes.size)
                val back = requireNotNull(CardWire.decode(bytes))
                assertEquals(level, back.level)
                assertEquals(text, back.text)
            }
        }
        assertTrue(CardWire.PLAIN_SIZE + PairSeal.OVERHEAD <= SharedCodec.MAX_VALUE)
    }

    @Test
    fun `cards refuse what breaks the rules`() {
        val good = CardWire.encode(CustomCard(HeatLevel.Flirty, "Hello"))
        assertNull(CardWire.decode(good.copyOf(good.size - 1)))
        assertNull(CardWire.decode(good.copyOf().also { it[0] = 2 }))
        assertNull(CardWire.decode(good.copyOf().also { it[1] = 9 }))
        assertNull("non-zero padding", CardWire.decode(good.copyOf().also { it[it.size - 1] = 1 }))
        assertNull("length past the text bound", CardWire.decode(good.copyOf().also { it[2] = 0x7F }))
        assertTrue(!CardWire.validText(""))
        assertTrue(!CardWire.validText(" padded"))
        assertTrue(!CardWire.validText("two\nlines"))
        assertTrue(!CardWire.validText("a".repeat(301)))
    }

    @Test
    fun `pieces round-trip, agree with their photo's size, and stay inside the value bound`() {
        val total = GalleryWire.DATA_SIZE * 2 + 7
        val count = GalleryWire.chunksFor(total)
        assertEquals(3, count)
        val photo = ByteArray(16) { 5 }
        val digest = ByteArray(32) { 6 }
        for (index in 0 until count) {
            val length = if (index < count - 1) GalleryWire.DATA_SIZE else 7
            val chunk = Chunk(photo, index, count, total, digest, ByteArray(length) { (index + it).toByte() })
            val bytes = GalleryWire.encode(chunk)
            assertEquals(GalleryWire.PLAIN_SIZE, bytes.size)
            val back = requireNotNull(GalleryWire.decode(bytes))
            assertEquals(index, back.index)
            assertEquals(total, back.total)
            assertArrayEquals(chunk.data, back.data)
        }
        assertTrue(GalleryWire.PLAIN_SIZE + PairSeal.OVERHEAD <= SharedCodec.MAX_VALUE)
        assertEquals(207, GalleryWire.MAX_CHUNKS)
    }

    @Test
    fun `pieces whose shape disagrees are refused`() {
        val good = GalleryWire.encode(Chunk(ByteArray(16), 0, 1, 10, ByteArray(32), ByteArray(10)))
        // count field (offset 19..20) says 2 for a 10-byte photo.
        assertNull(GalleryWire.decode(good.copyOf().also { it[20] = 2 }))
        // index 1 of 1.
        assertNull(GalleryWire.decode(good.copyOf().also { it[18] = 1 }))
        // total larger than the bound.
        assertNull(GalleryWire.decode(good.copyOf().also { it[21] = 0x7F }))
        assertNull(GalleryWire.decode(good.copyOf().also { it[it.size - 1] = 1 }))
        for (cut in 0 until good.size) assertNull(GalleryWire.decode(good.copyOf(cut)))
    }

    @Test
    fun `receipts round-trip at the pieces' size and are never read as pieces, nor pieces as receipts`() {
        val id = ByteArray(16) { (it * 7).toByte() }
        for (stored in listOf(true, false)) {
            val bytes = GalleryWire.encodeReceipt(Receipt(id, stored))
            assertEquals(GalleryWire.PLAIN_SIZE, bytes.size)
            val back = requireNotNull(GalleryWire.decodeReceipt(bytes))
            assertArrayEquals(id, back.photo)
            assertEquals(stored, back.stored)
            assertNull(GalleryWire.decode(bytes))
        }
        val piece = GalleryWire.encode(Chunk(ByteArray(16), 0, 1, 10, ByteArray(32), ByteArray(10)))
        assertNull(GalleryWire.decodeReceipt(piece))
        val good = GalleryWire.encodeReceipt(Receipt(id, true))
        // An answer other than 0 or 1, a byte after it, and every truncation are refused.
        assertNull(GalleryWire.decodeReceipt(good.copyOf().also { it[17] = 2 }))
        assertNull(GalleryWire.decodeReceipt(good.copyOf().also { it[18] = 1 }))
        for (cut in 0 until good.size) assertNull(GalleryWire.decodeReceipt(good.copyOf(cut)))
    }

    @Test
    fun `the gallery index round-trips and its decoder is total`() {
        val entries = List(3) { i ->
            GalleryEntry(ByteArray(16) { i.toByte() }, ByteArray(32) { 9 }, 1000 + i, GalleryState.entries[i])
        }
        val bytes = GalleryIndexCodec.encode(GalleryIndex(entries))
        val back = requireNotNull(GalleryIndexCodec.decode(bytes))
        assertEquals(entries.map { it.state }, back.entries.map { it.state })
        assertEquals(1002, back.entries[2].size)
        for (cut in 0 until bytes.size) assertNull(GalleryIndexCodec.decode(bytes.copyOf(cut)))
        // A duplicate identifier is refused.
        val twice = GalleryIndexCodec.encode(GalleryIndex(listOf(entries[0], entries[0])))
        assertNull(GalleryIndexCodec.decode(twice))
        assertNotNull(GalleryIndexCodec.decode(GalleryIndexCodec.encode(GalleryIndex.EMPTY)))
    }

    @Test
    fun `fuzz - random bytes never break a decoder`() {
        val random = Random(1210)
        repeat(RUNS) {
            val size = when (random.nextInt(3)) {
                0 -> CardWire.PLAIN_SIZE
                1 -> GalleryWire.PLAIN_SIZE
                else -> random.nextInt(0, 3000)
            }
            val bytes = random.nextBytes(size)
            if (bytes.isNotEmpty() && random.nextBoolean()) bytes[0] = (1 + random.nextInt(2)).toByte()
            CardWire.decode(bytes)
            GalleryWire.decode(bytes)
            GalleryWire.decodeReceipt(bytes)
            GalleryIndexCodec.decode(bytes)
        }
    }

    private companion object {
        const val RUNS = 4_000
    }
}
