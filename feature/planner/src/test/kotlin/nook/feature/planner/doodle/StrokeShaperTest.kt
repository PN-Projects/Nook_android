package nook.feature.planner.doodle

import nook.core.common.result.Outcome
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt
import kotlin.random.Random

/** Ramer–Douglas–Peucker and the stroke shaper (ADR-115 item 2): correctness as a property, and the bounds. */
class StrokeShaperTest {
    @Test
    fun `the preview fits a stroke, keeps both ends and stays inside the sheet`() {
        assertNull(StrokeShaper.preview(0, PenWidth.Fine, FloatArray(4), FloatArray(4), 0))
        val random = Random(SEED)
        for (n in listOf(1, 2, StrokeCodec.MAX_POINTS, StrokeCodec.MAX_POINTS + 1, DoodleViewModel.LIVE_POINTS)) {
            // A scribble with no repeats, partly outside the sheet.
            val xs = FloatArray(n) { it * 7f + random.nextFloat() - 50f }
            val ys = FloatArray(n) { random.nextFloat() * (BoardSpace.HEIGHT + 200) - 100f }
            val preview = checkNotNull(StrokeShaper.preview(2, PenWidth.Bold, xs, ys, n))
            assertEquals(minOf(n, StrokeCodec.MAX_POINTS), preview.size)
            assertEquals(2, preview.ink)
            val shaped = checkNotNull(StrokeShaper.shape(2, PenWidth.Bold, xs, ys, n)).stroke
            // Both start and end where the shaped stroke does.
            assertEquals(shaped.x(0), preview.x(0))
            assertEquals(shaped.y(0), preview.y(0))
            assertEquals(shaped.x(shaped.size - 1), preview.x(preview.size - 1))
            assertEquals(shaped.y(shaped.size - 1), preview.y(preview.size - 1))
        }
    }

    @Test
    fun `every original point lies within epsilon of the simplified path`() {
        val random = Random(SEED)
        repeat(ROUNDS) {
            val n = random.nextInt(0, MAX_N)
            val (xs, ys) = walk(random, n)
            val epsilon = random.nextDouble(0.0, MAX_EPSILON)
            val kept = Rdp.simplify(xs, ys, n, epsilon)
            if (n == 0) {
                assertEquals(0, kept.size)
                return@repeat
            }
            assertEquals(0, kept.first())
            assertEquals(n - 1, kept.last())
            assertTrue((1 until kept.size).all { kept[it] > kept[it - 1] })
            // Each dropped point lies within epsilon of the segment between the kept points around it, which is
            // stronger than "within epsilon of the path".
            for (k in 1 until kept.size) {
                for (i in kept[k - 1]..kept[k]) {
                    val distance = sqrt(Rdp.segmentDistanceSquared(xs, ys, i, kept[k - 1], kept[k]))
                    assertTrue("distance $distance, epsilon $epsilon", distance <= epsilon + TOLERANCE)
                }
            }
        }
    }

    @Test
    fun `points on a line collapse to its ends, and a turning point is kept`() {
        val xs = IntArray(50) { it * 10 }
        val ys = IntArray(50) { it * 5 }
        assertArrayEquals(intArrayOf(0, 49), Rdp.simplify(xs, ys, 50, 0.5))
        // Out and back along one line: the segment distance keeps the far end, which a line distance would lose.
        val outX = intArrayOf(0, 100, 200, 100, 0)
        val outY = intArrayOf(0, 0, 0, 0, 0)
        assertArrayEquals(intArrayOf(0, 2, 4), Rdp.simplify(outX, outY, 5, 1.0))
    }

    @Test
    fun `epsilon zero keeps every point off the line`() {
        val xs = intArrayOf(0, 1, 2, 3)
        val ys = intArrayOf(0, 1, 0, 1)
        assertArrayEquals(intArrayOf(0, 1, 2, 3), Rdp.simplify(xs, ys, 4, 0.0))
    }

    @Test
    fun `shaped strokes always fit the codec and stay inside the board`() {
        val random = Random(SEED)
        repeat(SHAPES) {
            val n = random.nextInt(1, StrokeShaper.MAX_RAW_POINTS + 1)
            val reach = listOf(2f, 40f, 4000f).random(random)
            val xs = FloatArray(n)
            val ys = FloatArray(n)
            for (i in 1 until n) {
                // Some points fall outside the board: they are clamped, not refused.
                xs[i] = xs[i - 1] + random.nextFloat() * 2 * reach - reach
                ys[i] = ys[i - 1] + random.nextFloat() * 2 * reach - reach
            }
            val shaped = checkNotNull(StrokeShaper.shape(1, PenWidth.Bold, xs, ys, n))
            val stroke = shaped.stroke
            assertTrue(stroke.size <= StrokeCodec.MAX_POINTS)
            val encoded = StrokeCodec.encode(stroke)
            assertTrue(encoded is Outcome.Success && encoded.value.size <= StrokeCodec.MAX_BYTES)
            assertEquals(1, stroke.ink)
            assertEquals(PenWidth.Bold, stroke.width)
        }
    }

    @Test
    fun `a gentle stroke is simplified at the stated epsilon, a wild one escalates`() {
        val n = 800
        val xs = FloatArray(n) { 200f + it * 2f }
        val ys = FloatArray(n) { 1000f + 300f * kotlin.math.sin(it / 40.0).toFloat() }
        val gentle = checkNotNull(StrokeShaper.shape(0, PenWidth.Medium, xs, ys, n))
        assertEquals(StrokeShaper.EPSILON, gentle.epsilon, 0.0)
        assertTrue(gentle.stroke.size < n / 4)
        // A zigzag across the whole board cannot be simplified at 4 units into 512 points and 2 KiB.
        val zx = FloatArray(n) { if (it % 2 == 0) 0f else 3000f }
        val zy = FloatArray(n) { it * 5f }
        val wild = checkNotNull(StrokeShaper.shape(0, PenWidth.Medium, zx, zy, n))
        assertTrue(wild.epsilon > StrokeShaper.EPSILON)
        assertTrue(StrokeCodec.encodedSize(wild.stroke) <= StrokeCodec.MAX_BYTES)
    }

    @Test
    fun `quantizing drops repeats, clamps to the board and survives NaN`() {
        val xs = floatArrayOf(-50f, -50f, 10.4f, Float.NaN, 99_999f)
        val ys = floatArrayOf(-1f, -1f, 20.6f, 5f, 99_999f)
        val stroke = checkNotNull(StrokeShaper.shape(0, PenWidth.Fine, xs, ys, xs.size)).stroke
        assertEquals(0, stroke.x(0))
        assertEquals(0, stroke.y(0))
        assertEquals(BoardSpace.WIDTH - 1, stroke.x(stroke.size - 1))
        assertEquals(BoardSpace.HEIGHT - 1, stroke.y(stroke.size - 1))
        val tap = checkNotNull(StrokeShaper.shape(0, PenWidth.Fine, floatArrayOf(5f, 5.2f), floatArrayOf(7f, 7.1f), 2))
        assertEquals(1, tap.stroke.size)
        assertNull(StrokeShaper.shape(0, PenWidth.Fine, FloatArray(0), FloatArray(0), 0))
        assertNotNull(StrokeShaper.shape(0, PenWidth.Fine, floatArrayOf(1f), floatArrayOf(1f), 5))
    }

    private fun walk(random: Random, n: Int): Pair<IntArray, IntArray> {
        val reach = listOf(1, 5, 50, 1000).random(random)
        val xs = IntArray(n)
        val ys = IntArray(n)
        for (i in 1 until n) {
            xs[i] = xs[i - 1] + random.nextInt(-reach, reach + 1)
            ys[i] = ys[i - 1] + random.nextInt(-reach, reach + 1)
        }
        return xs to ys
    }

    private companion object {
        const val SEED = 6115L
        const val ROUNDS = 600
        const val MAX_N = 400
        const val MAX_EPSILON = 60.0
        const val TOLERANCE = 1e-9
        const val SHAPES = 120
    }
}
