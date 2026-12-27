package nook.feature.planner.doodle

import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.shared.CollectionItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Decoding a board's items (ADR-115): authorship from the engine, unreadable strokes counted but not shown, decoded
 * strokes reused, and the frame generations that keep the renderer O(new strokes).
 */
class BoardSnapshotTest {
    private val limits = DoodleLimits(maxStrokes = 3)

    private fun id(n: Int): MessageId = MessageId.of(n + 1L, ByteArray(MessageId.SIZE - 6))

    private fun stroke(x: Int): Stroke = Stroke(0, PenWidth.Fine, intArrayOf(x), intArrayOf(x))

    private fun item(n: Int, x: Int = n, byPartner: Boolean = false, value: ByteArray? = null): CollectionItem =
        CollectionItem(
            id(n),
            DoodleCollections.ITEM_STROKE,
            value ?: (StrokeCodec.encode(stroke(x)) as Outcome.Success).value,
            null,
            byPartner,
        )

    private val header = CollectionItem(
        DoodleCollections.HEADER,
        DoodleCollections.ITEM_BOARD,
        DoodleCollections.HEADER_VALUE,
        null,
    )

    @Test
    fun `authorship comes from the engine, and unreadable strokes count but do not show`() {
        val decoder = StrokeDecoder(1, limits)
        val snapshot = decoder.snapshot(
            listOf(header, item(1), item(2, byPartner = true), item(3, value = byteArrayOf(9, 9, 9)), item(4)),
        )
        assertEquals(listOf(id(1), id(2), id(4)), snapshot.strokes.map { it.id })
        assertEquals(listOf(true, false, true), snapshot.strokes.map { it.mine })
        assertEquals(4, snapshot.count.present)
        assertTrue(snapshot.count.hasHeader)
        // The newest of this phone's own (an unreadable one of its own counts too: it can be undone).
        assertEquals(id(4), snapshot.count.lastMine)
        assertFalse(snapshot.canDraw)
    }

    @Test
    fun `a partner's stroke is never this phone's last`() {
        val count = BoardCount.of(listOf(item(1, byPartner = true), item(2, byPartner = true)))
        assertNull(count.lastMine)
        assertTrue(count.exists)
        assertFalse(BoardCount.of(emptyList()).exists)
    }

    @Test
    fun `a stroke item with no value is never this phone's, however new its identifier`() {
        // What a partner's Add without a value looks like here: the engine reports no partner author for it.
        val empty = CollectionItem(id(FAR_FUTURE), DoodleCollections.ITEM_STROKE, null, null, false)
        val items = listOf(header, item(1), item(2, byPartner = true), empty)
        val count = BoardCount.of(items)
        assertEquals(id(1), count.lastMine)
        assertEquals(3, count.present)
        assertFalse(BoardCount.isMine(empty, empty.value))
        // The decoder counts in the same pass and agrees.
        val snapshot = StrokeDecoder(1, DoodleLimits()).snapshot(items)
        assertEquals(id(1), snapshot.count.lastMine)
        assertEquals(count.bytes, snapshot.count.bytes)
        assertEquals(count.strokes, snapshot.count.strokes)
        assertEquals(listOf(id(1), id(2)), snapshot.strokes.map { it.id })
        // Only an empty item of its own kind: nothing of this phone's to undo.
        assertNull(BoardCount.of(listOf(empty)).lastMine)
        assertFalse(StrokeDecoder(1, DoodleLimits()).snapshot(listOf(header, empty)).canUndo)
    }

    @Test
    fun `decoded strokes are reused while their bytes stay the same`() {
        val decoder = StrokeDecoder(1, limits)
        val first = decoder.snapshot(listOf(item(1), item(2)))
        val second = decoder.snapshot(listOf(item(1), item(2), item(3)))
        assertSame(first.strokes[0].stroke, second.strokes[0].stroke)
        val rewritten = decoder.snapshot(listOf(item(1, x = 50), item(2), item(3)))
        assertNotSame(second.strokes[0].stroke, rewritten.strokes[0].stroke)
        assertEquals(stroke(50), rewritten.strokes[0].stroke)
    }

    @Test
    fun `appends keep the generation, anything else starts a new one`() {
        val decoder = StrokeDecoder(1, DoodleLimits())
        val tracker = FrameTracker()
        val start = tracker.next(decoder.snapshot(listOf(item(1), item(2)))).generation
        assertEquals(start, tracker.next(decoder.snapshot(listOf(item(1), item(2), item(3)))).generation)
        // An undo.
        val undone = tracker.next(decoder.snapshot(listOf(item(1), item(2)))).generation
        assertTrue(undone != start)
        // A stroke from the partner that sorts before the others.
        val inserted = tracker.next(decoder.snapshot(listOf(item(0), item(1), item(2)))).generation
        assertTrue(inserted != undone)
        // A value the partner rewrote in place.
        val rewritten = tracker.next(decoder.snapshot(listOf(item(0), item(1, x = 70), item(2)))).generation
        assertTrue(rewritten != inserted)
        // Appending after that stays in the same generation.
        val appended = tracker.next(decoder.snapshot(listOf(item(0), item(1, x = 70), item(2), item(5))))
        assertEquals(rewritten, appended.generation)
    }

    private companion object {
        const val FAR_FUTURE = 4_000_000
    }
}
