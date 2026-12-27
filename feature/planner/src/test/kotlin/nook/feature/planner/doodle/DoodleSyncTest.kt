package nook.feature.planner.doodle

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.OpKind
import nook.feature.planner.doodle.StrokeCodecTest.Companion.randomStroke
import nook.feature.planner.lists.settle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Doodle boards between two phones over core:shared (ADR-115): strokes reach the partner, authorship comes from the
 * engine, Undo removes only this person's own last stroke, Clear removes everything present and keeps what was drawn
 * meanwhile, the bounds hold on both sides, and random interleavings of offline drawing converge with duplicated and
 * reordered messages.
 */
class DoodleSyncTest {
    private fun TestScope.phones(
        seed: Long,
        limitsA: DoodleLimits = DoodleLimits(),
        limitsB: DoodleLimits = DoodleLimits(),
    ): Triple<DoodlePhone, DoodlePhone, DoodleWire> {
        val a = DoodlePhone(rank = 0, test = this, seed = seed, limits = limitsA)
        val b = DoodlePhone(rank = 1, test = this, seed = seed + 1, limits = limitsB)
        return Triple(a, b, DoodleWire(a, b, Random(seed)))
    }

    private fun <T> Outcome<T>.value(): T = (this as Outcome.Success).value

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    private suspend fun DoodlePhone.refused(place: Int, stroke: Stroke): ErrorCode? =
        doodles.addStroke(place, doodles.newStrokeId(), stroke).code()

    private fun line(x: Int, ink: Int = 0): Stroke =
        Stroke(ink, PenWidth.Medium, intArrayOf(x, x + 10, x + 30), intArrayOf(100, 140, 120))

    @Test
    fun `a stroke reaches the partner as theirs, and one add and one value travel`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val place = a.doodles.createBoard().value()
        assertEquals(1, place)
        val id = a.draw(place, line(50, ink = 3))
        settle()
        assertEquals(listOf(1), b.places())
        val seen = b.board(place).strokes.single()
        assertEquals(id, seen.id)
        assertEquals(line(50, ink = 3), seen.stroke)
        assertFalse(seen.mine)
        assertTrue(a.board(place).strokes.single().mine)
        assertEquals(a.shown(place), b.shown(place))
        // The stroke is one Add and one SetValue; the header was written once when the board was made.
        val kinds = a.store.allOps(DoodleCollections.board(place).text).map { it.kind }
        assertEquals(2, kinds.count { it == OpKind.Add.id })
        assertTrue(wire.aborts.isEmpty())
    }

    @Test
    fun `undo removes only this person's own newest stroke`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val place = a.doodles.createBoard().value()
        val first = a.draw(place, line(10))
        val second = a.draw(place, line(20))
        val theirs = b.draw(place, line(30))
        settle()
        assertTrue(a.doodles.undo(place).value())
        settle()
        assertEquals(listOf(first, theirs), b.board(place).strokes.map { it.id })
        assertTrue(a.doodles.undo(place).value())
        // Nothing of a's own is left: the partner's stroke is never undone from here.
        assertFalse(a.doodles.undo(place).value())
        settle()
        assertEquals(listOf(theirs), a.board(place).strokes.map { it.id })
        assertEquals(a.shown(place), b.shown(place))
        assertFalse(second in b.board(place).strokes.map { it.id })
    }

    @Test
    fun `an empty stroke item from the partner never steers undo`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val place = a.doodles.createBoard().value()
        val first = a.draw(place, line(10))
        val newest = a.draw(place, line(20))
        settle()
        // The partner adds a stroke item under a far-future identifier and never gives it a value.
        val planted = MessageId.of(FAR_FUTURE_MILLIS, ByteArray(MessageId.SIZE - 6) { 7 })
        val added = b.engine.change(DoodleCollections.board(place)) { add(planted, DoodleCollections.ITEM_STROKE) }
        assertTrue(added.isSuccess)
        settle()
        assertTrue(planted in present(a, place))
        assertEquals(newest, a.board(place).count.lastMine)
        // Undo removes this person's own newest stroke, then the one before, and never the partner's item.
        assertTrue(a.doodles.undo(place).value())
        assertEquals(first, a.board(place).count.lastMine)
        assertTrue(a.doodles.undo(place).value())
        assertFalse(a.doodles.undo(place).value())
        assertFalse(a.board(place).canUndo)
        settle()
        for (phone in listOf(a, b)) assertEquals(listOf(planted), present(phone, place))
        assertTrue(wire.aborts.isEmpty())
    }

    @Test
    fun `a restart with the clock set back still gives this phone's next stroke the newest identifier`() = runTest {
        val (a, _, _) = phones(SEED)
        val place = a.doodles.createBoard().value()
        // A stroke drawn while the clock read far ahead (the scheduler's clock is near zero now).
        val earlier = MessageId.of(FAR_FUTURE_MILLIS, ByteArray(MessageId.SIZE - 6) { 3 })
        assertTrue(a.doodles.addStroke(place, earlier, line(10)).isSuccess)
        // A new store over the same engine: what a process restart sees. The screen reads the board before drawing.
        val restarted = DoodleStore(a.engine)
        assertEquals(earlier, restarted.board(place).first().count.lastMine)
        val next = restarted.newStrokeId()
        assertTrue(next > earlier)
        assertTrue(restarted.addStroke(place, next, line(20)).isSuccess)
        // Undo takes the stroke just drawn, not the earlier one.
        assertTrue(restarted.undo(place).value())
        assertEquals(listOf(earlier), restarted.board(place).first().strokes.map { it.id })
    }

    /** Every stroke item [phone] holds on [place], values or not. */
    private suspend fun present(phone: DoodlePhone, place: Int): List<MessageId> =
        phone.engine.items(DoodleCollections.board(place), DoodleLimits().readLimit).first()
            .filter { it.type == DoodleCollections.ITEM_STROKE }
            .map { it.id }

    @Test
    fun `clear removes every stroke present, and a stroke drawn apart meanwhile stays`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val place = a.doodles.createBoard().value()
        repeat(CLEAR_STROKES) { a.draw(place, line(it)) }
        repeat(CLEAR_STROKES) { b.draw(place, line(it + 1000)) }
        settle()
        wire.disconnect()
        // More than one transaction's worth: Clear works in batches of 64 removes.
        assertEquals(2 * CLEAR_STROKES, a.doodles.clear(place).value())
        val late = b.draw(place, line(2000))
        wire.connect()
        settle()
        for (phone in listOf(a, b)) {
            assertEquals(listOf(late), phone.board(place).strokes.map { it.id })
            assertEquals(listOf(place), phone.places())
        }
    }

    @Test
    fun `deleting a board frees its place on both phones, and drawing on it meanwhile keeps it`() = runTest {
        val (a, b, wire) = phones(SEED)
        wire.connect()
        val one = a.doodles.createBoard().value()
        settle()
        val two = b.doodles.createBoard().value()
        assertEquals(listOf(1, 2), listOf(one, two))
        a.draw(two, line(5))
        settle()
        assertTrue(a.doodles.deleteBoard(two).isSuccess)
        settle()
        assertEquals(listOf(1), b.places())
        // Made again: the freed place is reused, so the engine's collections never grow.
        assertEquals(2, b.doodles.createBoard().value())
        settle()
        wire.disconnect()
        assertTrue(a.doodles.deleteBoard(two).isSuccess)
        b.draw(two, line(9))
        wire.connect()
        settle()
        assertEquals(listOf(1, 2), a.places())
        assertEquals(a.shown(two), b.shown(two))
        assertEquals(1, a.board(two).strokes.size)
    }

    @Test
    fun `two boards made apart in the same free place become one board with both drawings`() = runTest {
        val (a, b, wire) = phones(SEED)
        val mine = a.draw(a.doodles.createBoard().value(), line(1))
        val theirs = b.draw(b.doodles.createBoard().value(), line(2))
        wire.connect()
        settle()
        for (phone in listOf(a, b)) {
            assertEquals(listOf(1), phone.places())
            assertEquals(setOf(mine, theirs), phone.board(1).strokes.map { it.id }.toSet())
        }
        assertEquals(a.shown(1), b.shown(1))
    }

    @Test
    fun `this phone's strokes sort in drawing order, even within one millisecond`() = runTest {
        val (a, _, _) = phones(SEED)
        val place = a.doodles.createBoard().value()
        val ids = List(20) { a.draw(place, line(it)) }
        assertEquals(ids, a.board(place).strokes.map { it.id })
        // Undo takes the last one drawn.
        assertTrue(a.doodles.undo(place).value())
        assertEquals(ids.dropLast(1), a.board(place).strokes.map { it.id })
    }

    @Test
    fun `at most ten boards, refused calmly`() = runTest {
        val (a, _, _) = phones(SEED)
        repeat(DoodleCollections.MAX_BOARDS) { assertEquals(it + 1, a.doodles.createBoard().value()) }
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, a.doodles.createBoard().code())
        assertTrue(a.doodles.deleteBoard(4).isSuccess)
        assertEquals(4, a.doodles.createBoard().value())
    }

    @Test
    fun `a full board refuses new strokes, counts both phones, and shows the same strokes on both`() = runTest {
        val limits = DoodleLimits(maxStrokes = 3)
        val (a, b, wire) = phones(SEED, limits, limits)
        wire.connect()
        val place = a.doodles.createBoard().value()
        settle()
        wire.disconnect()
        repeat(3) {
            a.draw(place, line(it))
            b.draw(place, line(it + 100))
        }
        assertFalse(a.board(place).canDraw)
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, a.refused(place, line(9)))
        wire.connect()
        settle()
        // Six present (twice the bound): both show all six in the same order, and both refuse a seventh.
        assertEquals(6, a.board(place).strokes.size)
        assertEquals(a.shown(place), b.shown(place))
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, b.refused(place, line(9)))
    }

    @Test
    fun `a phone shows at most twice its bound, cut the same way on both phones`() = runTest {
        val (a, b, wire) = phones(SEED, limitsB = DoodleLimits(maxStrokes = 2))
        wire.connect()
        val place = a.doodles.createBoard().value()
        val ids = List(7) { a.draw(place, line(it)) }
        settle()
        assertEquals(ids.take(4), b.board(place).strokes.map { it.id })
        assertEquals(7, a.board(place).strokes.size)
        assertEquals(4, b.board(place).count.present)
    }

    @Test
    fun `the board's byte budget refuses a stroke that would pass it`() = runTest {
        val (a, _, _) = phones(SEED, limitsA = DoodleLimits(maxBoardBytes = StrokeCodec.MAX_BYTES))
        val place = a.doodles.createBoard().value()
        // 300 points with steps of about 100 units: four bytes a point, about 1.2 KiB.
        val big = Stroke(
            0,
            PenWidth.Fine,
            IntArray(300) { if (it % 2 == 0) 100 else 200 },
            IntArray(300) { if (it % 2 == 0) 100 else 230 },
        )
        assertTrue(StrokeCodec.encodedSize(big) in 1_000..1_300)
        a.draw(place, big)
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, a.refused(place, big))
        // A small stroke still fits.
        a.draw(place, line(1))
    }

    @Test
    fun `adding a stroke is idempotent on its identifier`() = runTest {
        val (a, _, _) = phones(SEED)
        val place = a.doodles.createBoard().value()
        val id = a.doodles.newStrokeId()
        assertTrue(a.doodles.addStroke(place, id, line(1)).isSuccess)
        assertTrue(a.doodles.addStroke(place, id, line(2)).isSuccess)
        assertEquals(listOf(line(1)), a.board(place).strokes.map { it.stroke })
    }

    @Test
    fun `random interleavings of offline drawing converge, with duplicated and reordered messages`() {
        var eventful = 0
        repeat(HISTORIES) { round ->
            runTest {
                val seed = SEED + round * 7L
                val random = Random(seed)
                val (a, b, wire) = phones(seed)
                wire.connect()
                repeat(STEPS) {
                    val phone = if (random.nextBoolean()) a else b
                    val place = random.nextInt(1, BOARDS_USED + 1)
                    when (random.nextInt(20)) {
                        0, 1 -> wire.disconnect()
                        2, 3 -> wire.connect(duplicate = 3, reorder = 3)
                        4 -> settle()
                        5 -> phone.doodles.undo(place)
                        6 -> if (random.nextInt(4) == 0) phone.doodles.clear(place) else Unit
                        7 -> if (random.nextInt(6) == 0) phone.doodles.deleteBoard(place) else Unit
                        8 -> phone.doodles.createBoard()
                        else -> phone.doodles.addStroke(place, phone.doodles.newStrokeId(), randomStroke(random, 24))
                    }
                }
                wire.connect()
                settle()
                settle()
                assertEquals("seed $seed", a.places(), b.places())
                for (place in DoodleCollections.places) {
                    assertEquals("seed $seed board $place", a.shown(place), b.shown(place))
                    // Each stroke is one phone's own and the other's partner's.
                    val mineA = a.board(place).strokes.map { it.mine }
                    val mineB = b.board(place).strokes.map { !it.mine }
                    assertEquals("seed $seed board $place authors", mineA, mineB)
                }
                if (DoodleCollections.places.any { a.board(it).strokes.size >= 2 }) eventful++
                assertTrue(wire.aborts.none { it })
            }
        }
        // The generator is not vacuous: most histories end with drawings on some board.
        assertTrue("eventful $eventful", eventful > HISTORIES / 2)
    }

    private companion object {
        const val SEED = 2115L
        const val FAR_FUTURE_MILLIS = 4_000_000_000_000L
        const val CLEAR_STROKES = 40
        const val HISTORIES = 40
        const val STEPS = 80
        const val BOARDS_USED = 3
    }
}
