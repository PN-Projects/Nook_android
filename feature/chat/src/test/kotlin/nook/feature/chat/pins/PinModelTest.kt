package nook.feature.chat.pins

import nook.core.protocol.chat.MessageId
import nook.core.shared.CollectionItem
import nook.core.storage.db.MessageKind
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** The pin value codec, the listing order, the announcement record and the preview rules (ADR-108). */
class PinModelTest {
    @Test
    fun `a pin value is version 1 and the time, big-endian, exactly 9 bytes`() {
        val bytes = PinCodec.encode(0x0102030405060708L)
        assertArrayEquals(byteArrayOf(1, 1, 2, 3, 4, 5, 6, 7, 8), bytes)
        assertEquals(0x0102030405060708L, PinCodec.decode(bytes))
        assertArrayEquals(byteArrayOf(1, 0, 0, 0, 0, 0, 0, 0, 0), PinCodec.encode(0))
    }

    @Test
    fun `round trip over random times`() {
        val random = Random(1)
        repeat(10_000) {
            val time = random.nextLong(0, Long.MAX_VALUE)
            assertEquals(time, PinCodec.decode(PinCodec.encode(time)))
        }
    }

    @Test
    fun `the decoder is total and refuses anything else`() {
        assertNull(PinCodec.decode(null))
        assertNull(PinCodec.decode(ByteArray(0)))
        assertNull(PinCodec.decode(ByteArray(PinCodec.SIZE)))
        assertNull(PinCodec.decode(byteArrayOf(2, 0, 0, 0, 0, 0, 0, 0, 1)))
        assertNull(PinCodec.decode(PinCodec.encode(5) + 0))
        // A negative time (top bit set) is refused.
        assertNull(PinCodec.decode(byteArrayOf(1, -128, 0, 0, 0, 0, 0, 0, 0)))
        val random = Random(2)
        repeat(20_000) {
            val bytes = random.nextBytes(random.nextInt(0, 24))
            val decoded = PinCodec.decode(bytes)
            if (decoded != null) assertArrayEquals(bytes, PinCodec.encode(decoded))
        }
    }

    @Test
    fun `the listing shows the newest twenty by pin time, then identifier, whatever the order read`() {
        val random = Random(3)
        val items = List(PinLimits.READ) { index ->
            CollectionItem(
                MessageId.of(1_000L + index, random.nextBytes(10)),
                PinCollections.ITEM_PIN,
                PinCodec.encode((index % 7).toLong()),
                null,
                valueByPartner = index % 2 == 0,
            )
        }
        val listing = PinListing.of(items)
        assertEquals(PinLimits.MAX_PINS, listing.shown.size)
        assertEquals(PinLimits.READ, listing.present)
        assertEquals(PinLimits.READ, listing.ordered.size)
        val expected = items.sortedWith(
            compareByDescending<CollectionItem> { PinCodec.decode(it.value) }.thenByDescending { it.id.text },
        ).take(PinLimits.MAX_PINS).map { it.id.text }
        assertEquals(expected, listing.shown.map { it.messageId })
        assertEquals(expected, PinListing.of(items.shuffled(random)).shown.map { it.messageId })
    }

    @Test
    fun `an unreadable pin value still counts and sorts as oldest`() {
        val random = Random(4)
        val readable = CollectionItem(MessageId.of(1, random.nextBytes(10)), 1, PinCodec.encode(9), null)
        val unreadable = CollectionItem(MessageId.of(2, random.nextBytes(10)), 1, byteArrayOf(9), null)
        val listing = PinListing.of(listOf(unreadable, readable))
        assertEquals(listOf(readable.id.text, unreadable.id.text), listing.shown.map { it.messageId })
        assertEquals(0L, listing.shown.last().pinnedAtMillis)
    }

    @Test
    fun `each partner pin is announced once, a few lines at most, and an empty read forgets nothing`() {
        val random = Random(5)
        val ids = List(10) { MessageId.of(1, random.nextBytes(10)).text }
        val first = PinAnnouncer.next(emptyList(), ids.take(2))
        assertEquals(2, first.lines)
        assertEquals(0, PinAnnouncer.next(first.remembered, ids.take(2)).lines)
        // Storage locking reads as no pins: the record is kept, so nothing is announced again after it.
        val empty = PinAnnouncer.next(first.remembered, emptyList())
        assertEquals(first.remembered, empty.remembered)
        assertEquals(0, PinAnnouncer.next(empty.remembered, ids.take(2)).lines)
        // Many new ones at once: a few lines, all remembered.
        val many = PinAnnouncer.next(first.remembered, ids)
        assertEquals(PinAnnouncer.MAX_LINES, many.lines)
        assertEquals(ids.toSet(), many.remembered.toSet())
        // The record round-trips and stays bounded.
        assertEquals(many.remembered, PinAnnouncer.decode(PinAnnouncer.encode(many.remembered)))
        var record = emptyList<String>()
        repeat(PinAnnouncer.MAX_REMEMBERED * 2) {
            record = PinAnnouncer.next(record, listOf(MessageId.of(1, random.nextBytes(10)).text)).remembered
        }
        assertEquals(PinAnnouncer.MAX_REMEMBERED, record.size)
    }

    @Test
    fun `the announcement record decoder is total`() {
        assertEquals(emptyList<String>(), PinAnnouncer.decode(null))
        assertEquals(emptyList<String>(), PinAnnouncer.decode(""))
        assertEquals(emptyList<String>(), PinAnnouncer.decode(",,,not-an-id,"))
        assertEquals(0, PinAnnouncer.next(emptyList(), listOf("junk", "")).lines)
        val random = Random(6)
        repeat(2_000) {
            val alphabet = "0123456789ABCDEFGHJKMNPQRSTVWXYZ,x"
            val text = String(CharArray(random.nextInt(0, 200)) { alphabet[random.nextInt(alphabet.length)] })
            PinAnnouncer.decode(text).forEach { assertEquals(it, MessageId.parse(it)?.text) }
        }
    }

    @Test
    fun `previews show nothing of protected, view-once, disappearing or deleted messages`() {
        val id = MessageId.of(1, ByteArray(10)).text
        assertEquals(MarkPreview.Hidden, MarkRules.preview(marked(id, protected = true)))
        assertEquals(MarkPreview.Hidden, MarkRules.preview(marked(id, viewOnce = true)))
        assertEquals(MarkPreview.Hidden, MarkRules.preview(marked(id, disappears = true)))
        assertEquals(MarkPreview.Hidden, MarkRules.preview(marked(id, kind = MessageKind.Photo, protected = true)))
        assertEquals(MarkPreview.Deleted, MarkRules.preview(marked(id, deleted = true)))
        assertEquals(MarkPreview.Missing, MarkRules.preview(null))
        assertEquals(MarkPreview.Missing, MarkRules.preview(marked(id, kind = MessageKind.System)))
        assertEquals(MarkPreview.Missing, MarkRules.preview(marked(id, archived = true)))
        assertEquals(MarkPreview.Hidden, MarkRules.preview(marked(id, body = "   ")))
        val text = MarkRules.preview(marked(id, body = "  see\nyou\t soon  ")) as MarkPreview.Text
        assertEquals("see you soon", text.text)
        val media = MarkRules.preview(marked(id, kind = MessageKind.Photo, body = "a caption")) as MarkPreview.Media
        assertEquals(MessageKind.Photo, media.kind)
        // A preview never carries the text in its string form.
        assertTrue(!text.toString().contains("see"))
    }

    @Test
    fun `a preview is one bounded line and never splits a surrogate pair`() {
        val long = "a".repeat(MarkRules.MAX_PREVIEW - 1) + "\uD83D\uDE00" + "tail"
        val line = MarkRules.oneLine(long)!!
        assertTrue(line.length <= MarkRules.MAX_PREVIEW)
        assertTrue(!Character.isHighSurrogate(line.last()))
        val random = Random(7)
        repeat(5_000) {
            val body = String(CharArray(random.nextInt(0, 400)) { random.nextInt(0, 0xFFFF).toChar() })
            val out = MarkRules.oneLine(body)
            if (out != null) {
                assertTrue(out.length <= MarkRules.MAX_PREVIEW)
                assertTrue(out.none { it == '\n' || it == '\t' })
            }
        }
    }

    @Test
    fun `who may be pinned or starred`() {
        val id = MessageId.of(1, ByteArray(10)).text
        assertTrue(MarkRules.pinnable(marked(id)))
        assertTrue(MarkRules.pinnable(marked(id, protected = true)))
        assertTrue(MarkRules.pinnable(marked(id, viewOnce = true)))
        assertTrue(!MarkRules.pinnable(marked(id, deleted = true)))
        assertTrue(!MarkRules.pinnable(marked(id, kind = MessageKind.System)))
        assertTrue(!MarkRules.pinnable(null))
        assertTrue(MarkRules.starrable(marked(id)))
        assertTrue(MarkRules.starrable(marked(id, kind = MessageKind.Photo)))
        assertTrue(!MarkRules.starrable(marked(id, protected = true)))
        assertTrue(!MarkRules.starrable(marked(id, viewOnce = true)))
        assertTrue(!MarkRules.starrable(marked(id, disappears = true)))
        assertTrue(!MarkRules.starrable(marked(id, deleted = true)))
    }

    @Test
    fun `an earlier partner's message may not be pinned or starred and shows nothing`() {
        // Security review H1: its identifier carries the time it was written, as ChatEngine.replyOf guards.
        val id = MessageId.of(1, ByteArray(10)).text
        val earlier = marked(id, thisPairing = false)
        assertTrue(!MarkRules.pinnable(earlier))
        assertTrue(!MarkRules.starrable(earlier))
        assertEquals(MarkPreview.Missing, MarkRules.preview(earlier))
        assertEquals(MarkPreview.Missing, MarkRules.preview(marked(id, thisPairing = false, deleted = true)))
    }

    @Test
    fun `pinned rows leave out deleted messages and keep the pin order`() {
        val random = Random(8)
        val ids = List(3) { MessageId.of(1, random.nextBytes(10)).text }
        val listing = PinListing(ids.mapIndexed { index, id -> Pin(id, 10L - index, byPartner = index == 1) }, 3)
        val rows = PinnedRow.of(
            listing,
            listOf(marked(ids[2], body = "third"), marked(ids[1], deleted = true), marked(ids[0], mine = false)),
        )
        assertEquals(listOf(ids[0], ids[2]), rows.map { it.messageId })
        assertEquals(false, rows[0].mine)
        // A pin whose message is not held in this pairing is ignored (security review H1): not on this phone, an
        // earlier partner's message, or an imported archive row.
        assertTrue(PinnedRow.of(listing, emptyList()).isEmpty())
        val notThisPairing = PinnedRow.of(
            listing,
            listOf(marked(ids[0], thisPairing = false), marked(ids[1], archived = true), marked(ids[2])),
        )
        assertEquals(listOf(ids[2]), notThisPairing.map { it.messageId })
    }

    @Test
    fun `partner pin lines are bounded by the window, and every fresh pin is remembered`() {
        val random = Random(9)
        val ids = List(6) { MessageId.of(1, random.nextBytes(10)).text }
        val spent = PinAnnouncer.next(emptyList(), ids.take(4), budget = 1)
        assertEquals(1, spent.lines)
        assertEquals(ids.take(4), spent.remembered)
        assertEquals(0, PinAnnouncer.next(spent.remembered, ids, budget = 0).lines)
        assertEquals(ids, PinAnnouncer.next(spent.remembered, ids, budget = 0).remembered)
        assertEquals(0, PinAnnouncer.next(emptyList(), ids, budget = -5).lines)
    }

    @Test
    fun `the line window starts again after an hour and reads anything totally`() {
        val hour = PinAnnouncer.WINDOW_MILLIS
        val fresh = PinLineWindow.at(null, 5_000)
        assertEquals(PinAnnouncer.MAX_LINES, fresh.budget)
        val used = fresh.plus(2)
        assertEquals("5000,2", used.encode())
        assertEquals(1, PinLineWindow.at(used.encode(), 5_000 + hour - 1).budget)
        assertEquals(0, PinLineWindow.at(used.plus(5).encode(), 5_000 + hour - 1).budget)
        assertEquals("a new hour", PinAnnouncer.MAX_LINES, PinLineWindow.at(used.encode(), 5_000 + hour).budget)
        assertEquals("the clock moved back", PinAnnouncer.MAX_LINES, PinLineWindow.at(used.encode(), 4_999).budget)
        listOf("", ",", "x,1", "1,x", "1,-1", "1,2,3", "9".repeat(100)).forEach {
            assertEquals(it, PinAnnouncer.MAX_LINES, PinLineWindow.at(it, 5_000).budget)
        }
        val random = Random(10)
        repeat(2_000) {
            val alphabet = "0123456789,-x"
            val text = String(CharArray(random.nextInt(0, 30)) { alphabet[random.nextInt(alphabet.length)] })
            val budget = PinLineWindow.at(text, random.nextLong(0, Long.MAX_VALUE)).budget
            assertTrue(budget in 0..PinAnnouncer.MAX_LINES)
        }
    }

    @Test
    fun `the record of pins to forget adds once, drops what went and stays bounded`() {
        val random = Random(11)
        val ids = List(PinForget.MAX + 10) { MessageId.of(1, random.nextBytes(10)).text }
        var record: String? = null
        ids.forEach { record = PinForget.add(record, it) }
        record = PinForget.add(record, ids.last())
        assertEquals(ids.takeLast(PinForget.MAX), PinForget.decode(record))
        assertEquals(PinForget.decode(record), PinForget.decode(PinForget.add(record, "not an id")))
        val left = PinForget.drop(record, ids.takeLast(PinForget.MAX - 1))
        assertEquals(listOf(ids[10]), PinForget.decode(left))
        assertNull(PinForget.drop(left, listOf(ids[10])))
        assertEquals(emptyList<String>(), PinForget.decode(",,junk,"))
    }
}
