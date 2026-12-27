package nook.feature.planner.doodle

import kotlin.math.roundToInt

/**
 * Ramer–Douglas–Peucker simplification of a polyline (ADR-115 item 2). Keeps the first and last points and, between
 * two kept points, the point farthest from the segment joining them whenever that distance is above epsilon. Every
 * dropped point therefore lies within epsilon of the segment between the kept points around it, so every original
 * point lies within epsilon of the simplified path (the property test checks exactly this).
 *
 * Iterative with an explicit stack, so a long stroke never deepens the call stack. Distances are to the segment, not
 * to the infinite line, so a stroke that doubles back keeps its turning point. O(n log n) time for typical strokes,
 * O(n²) in the worst case (each split removes one point); O(n) space. n is bounded by [StrokeShaper.MAX_RAW_POINTS].
 */
object Rdp {
    /** The indices of [xs] and [ys] (first [count] points) to keep, ascending; empty when [count] is 0. */
    fun simplify(xs: IntArray, ys: IntArray, count: Int, epsilon: Double): IntArray {
        require(count in 0..minOf(xs.size, ys.size) && epsilon >= 0.0) { "Invariant: input" }
        if (count <= 2) return IntArray(count) { it }
        val keep = BooleanArray(count)
        keep[0] = true
        keep[count - 1] = true
        val limit = epsilon * epsilon
        // At most one pending span per kept point, so 2n slots are enough.
        val stack = IntArray(2 * count)
        var top = 0
        stack[top++] = 0
        stack[top++] = count - 1
        while (top > 0) {
            val last = stack[--top]
            val first = stack[--top]
            var farthest = -1
            var farthestDistance = limit
            for (i in first + 1 until last) {
                val distance = segmentDistanceSquared(xs, ys, i, first, last)
                if (distance > farthestDistance) {
                    farthest = i
                    farthestDistance = distance
                }
            }
            if (farthest < 0) continue
            keep[farthest] = true
            stack[top++] = first
            stack[top++] = farthest
            stack[top++] = farthest
            stack[top++] = last
        }
        var kept = 0
        keep.forEach { if (it) kept++ }
        val out = IntArray(kept)
        var at = 0
        keep.forEachIndexed { i, k -> if (k) out[at++] = i }
        return out
    }

    /** Squared distance from point [p] to the segment from [a] to [b]. O(1). */
    fun segmentDistanceSquared(xs: IntArray, ys: IntArray, p: Int, a: Int, b: Int): Double =
        segmentDistanceSquared(
            xs[p].toDouble(),
            ys[p].toDouble(),
            xs[a].toDouble(),
            ys[a].toDouble(),
            xs[b].toDouble(),
            ys[b].toDouble(),
        )

    @Suppress("LongParameterList") // Three points as six coordinates, to stay free of allocation.
    fun segmentDistanceSquared(px: Double, py: Double, ax: Double, ay: Double, bx: Double, by: Double): Double {
        val dx = bx - ax
        val dy = by - ay
        val length = dx * dx + dy * dy
        val t = if (length == 0.0) 0.0 else (((px - ax) * dx + (py - ay) * dy) / length).coerceIn(0.0, 1.0)
        val cx = ax + t * dx - px
        val cy = ay + t * dy - py
        return cx * cx + cy * cy
    }
}

/**
 * Turns the points a finger drew into a [Stroke] that fits the codec (ADR-115 item 2), in board units:
 * 1. quantize each point to whole units, clamped inside [BoardSpace], and drop repeats of the point before;
 * 2. simplify with [Rdp] at [EPSILON] units (about 1.4 pixels on a 1080-pixel-wide board: invisible);
 * 3. if the result has more than [StrokeCodec.MAX_POINTS] points or encodes to more than [StrokeCodec.MAX_BYTES],
 *    simplify again from the quantized points with the epsilon doubled, at most [MAX_ESCALATIONS] times (up to 128
 *    units);
 * 4. if it still does not fit (only a scribble of thousands of long jumps), keep every other point, the last always,
 *    until it fits. Two points always fit, so this ends.
 *
 * O(k · n²) worst case for n ≤ [MAX_RAW_POINTS] raw points and k ≤ [MAX_ESCALATIONS] + 1 passes; typical
 * strokes take one O(n log n) pass. O(n) space. Runs off the main thread ([DoodleViewModel.commit] shows [preview]
 * meanwhile).
 */
object StrokeShaper {
    const val EPSILON = 4.0
    const val MAX_ESCALATIONS = 5
    const val MAX_RAW_POINTS = 4096

    /** A shaped stroke and the epsilon it was simplified with (for tests). */
    class Shaped(val stroke: Stroke, val epsilon: Double)

    /**
     * What the screen draws while [shape] runs off the main thread, so a finished stroke never blinks out: step 1 only,
     * then, past [StrokeCodec.MAX_POINTS] points, evenly spaced points with the first and last kept. Never saved.
     * O(n) time and space; null when [count] is 0.
     */
    fun preview(ink: Int, width: PenWidth, xs: FloatArray, ys: FloatArray, count: Int): Stroke? {
        val n = minOf(count, xs.size, ys.size, MAX_RAW_POINTS)
        if (n <= 0) return null
        val qx = IntArray(n)
        val qy = IntArray(n)
        val m = quantizeInto(xs, ys, n, qx, qy)
        val k = minOf(m, StrokeCodec.MAX_POINTS)
        // k >= 1; with k > 1 index i maps to i * (m - 1) / (k - 1), which runs from 0 to m - 1 without repeats.
        val kept = if (k == m) IntArray(m) { it } else IntArray(k) { ((it.toLong() * (m - 1)) / (k - 1)).toInt() }
        return Stroke(ink, width, IntArray(k) { qx[kept[it]] }, IntArray(k) { qy[kept[it]] })
    }

    /** Null when [count] is 0. [xs] and [ys] are in board units; only the first [count] (at most the cap) are read. */
    fun shape(ink: Int, width: PenWidth, xs: FloatArray, ys: FloatArray, count: Int): Shaped? {
        val n = minOf(count, xs.size, ys.size, MAX_RAW_POINTS)
        if (n <= 0) return null
        val qx = IntArray(n)
        val qy = IntArray(n)
        val m = quantizeInto(xs, ys, n, qx, qy)
        var epsilon = EPSILON
        var kept = Rdp.simplify(qx, qy, m, epsilon)
        var escalations = 0
        while (!(kept.size <= StrokeCodec.MAX_POINTS && fits(strokeOf(ink, width, qx, qy, kept))) &&
            escalations < MAX_ESCALATIONS
        ) {
            epsilon *= 2
            escalations++
            kept = Rdp.simplify(qx, qy, m, epsilon)
        }
        var stroke = strokeOf(ink, width, qx, qy, kept)
        while (!fits(stroke)) stroke = halve(stroke)
        return Shaped(stroke, epsilon)
    }

    /** Step 1 into [qx] and [qy]; returns how many points remain (at least 1 for [n] >= 1). O(n). */
    private fun quantizeInto(xs: FloatArray, ys: FloatArray, n: Int, qx: IntArray, qy: IntArray): Int {
        var m = 0
        for (i in 0 until n) {
            val x = quantize(xs[i], BoardSpace.WIDTH)
            val y = quantize(ys[i], BoardSpace.HEIGHT)
            if (m > 0 && qx[m - 1] == x && qy[m - 1] == y) continue
            qx[m] = x
            qy[m] = y
            m++
        }
        return m
    }

    private fun fits(stroke: Stroke): Boolean =
        stroke.size <= StrokeCodec.MAX_POINTS && StrokeCodec.encodedSize(stroke) <= StrokeCodec.MAX_BYTES

    private fun quantize(value: Float, bound: Int): Int =
        if (value.isNaN()) 0 else value.roundToInt().coerceIn(0, bound - 1)

    /** A stroke of the [kept] indices; more than the codec allows is cut down by [halve]'s rule first. */
    private fun strokeOf(ink: Int, width: PenWidth, xs: IntArray, ys: IntArray, kept: IntArray): Stroke {
        var indices = kept
        while (indices.size > StrokeCodec.MAX_POINTS) indices = everyOther(indices)
        return Stroke(
            ink,
            width,
            IntArray(indices.size) { xs[indices[it]] },
            IntArray(indices.size) { ys[indices[it]] },
        )
    }

    private fun halve(stroke: Stroke): Stroke {
        val indices = everyOther(IntArray(stroke.size) { it })
        return Stroke(
            stroke.ink,
            stroke.width,
            IntArray(indices.size) { stroke.x(indices[it]) },
            IntArray(indices.size) { stroke.y(indices[it]) },
        )
    }

    /** Even positions, and always the last one. */
    private fun everyOther(indices: IntArray): IntArray {
        if (indices.size <= 2) return indices
        val half = (indices.size + 1) / 2
        val evens = IntArray(half) { indices[it * 2] }
        return if (evens.last() == indices.last()) evens else evens + indices.last()
    }
}
