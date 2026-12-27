package nook.core.location

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sqrt

/**
 * The coarse precisions (LOCATION_SHARING.md section 2.2, ADR-106 item 4 and its amendments). Exact needs no transform.
 * [cellMeters] is the side of one grid cell before its edges are shifted; the shared point is the centre of the cell
 * the person is in.
 */
enum class CoarseLevel(val cellMeters: Double) {
    /** 600 m cells: the shared point is at most [accuracyMeters] (594 m) from the true point. */
    Approximate(600.0),

    /** 16 km cells: at most about 16 km from the true point. */
    City(16_000.0),
    ;

    /**
     * The accuracy the shared point honestly carries: the farthest the true point can be from it, which is the half
     * diagonal of the cell grown by the largest edge shift ([PrecisionTransform.MAX_SHIFT_FRACTION]) on every side,
     * rounded up.
     */
    val accuracyMeters: Int
        get() = ceil(cellMeters * sqrt(2.0) * (HALF_CELL + PrecisionTransform.MAX_SHIFT_FRACTION)).toInt()

    private companion object {
        const val HALF_CELL = 0.5
    }
}

/**
 * One edge between two neighbouring cells, unordered. A [horizontal] edge lies between row [row] and row [row] + 1, in
 * the segment of column [column] counted in row [row]'s columns; a vertical edge lies between column [column] and
 * [column] + 1 of row [row].
 */
data class GridEdge(val level: CoarseLevel, val horizontal: Boolean, val row: Long, val column: Long)

/**
 * A pseudo-random fraction in [0, 1) for each [GridEdge], keyed by the pairing's secret (feature:location derives it
 * with HKDF from the grid seed). The partner, who does not hold the seed, cannot compute it.
 */
fun interface EdgeSecret {
    fun fraction(edge: GridEdge): Double
}

/**
 * The pairing's grid (ADR-106 item 4 and amendments): four offset fractions in [0, 1) that place the unshifted cell
 * boundaries, and the [EdgeSecret] that moves each edge by its own secret amount. Kept for the whole pairing, never per
 * share: a fresh grid per share would put the same spot in differently placed cells each time, and the centres of many
 * shares could then be averaged back towards the true point.
 *
 * **What is and is not secret.** The offsets are not secret from the partner: shared centres reveal where the cell
 * centres lie. The edge shifts are: they come from a one-way derivation over the seed, so seeing points never lets the
 * partner compute an edge they have not observed. An edge the person crosses or stands on often can be learned from
 * those observations, edge by edge. Redacted.
 */
class GridKey private constructor(
    private val approximateLat: Double,
    private val approximateLon: Double,
    private val cityLat: Double,
    private val cityLon: Double,
    private val edges: EdgeSecret,
) {
    internal fun latOffset(level: CoarseLevel): Double =
        if (level == CoarseLevel.Approximate) approximateLat else cityLat

    internal fun lonOffset(level: CoarseLevel): Double =
        if (level == CoarseLevel.Approximate) approximateLon else cityLon

    /** How far [edge] is moved, as a fraction of a cell in [-MAX_SHIFT_FRACTION, MAX_SHIFT_FRACTION]. */
    internal fun shift(edge: GridEdge): Double {
        val unit = edges.fraction(edge).takeIf { it.isFinite() }?.coerceIn(0.0, 1.0) ?: HALF
        return (2 * unit - 1) * PrecisionTransform.MAX_SHIFT_FRACTION
    }

    override fun toString(): String = "GridKey(redacted)"

    companion object {
        /** The offset bytes: four 4-byte groups. */
        const val SIZE = 16
        private const val HALF = 0.5
        private const val U32 = 4_294_967_296.0
        private const val BYTE_MASK = 0xFFL
        private const val PARTS = 4
        private const val APPROXIMATE_LAT = 0
        private const val APPROXIMATE_LON = 1
        private const val CITY_LAT = 2
        private const val CITY_LON = 3

        /**
         * Exactly [SIZE] offset bytes and the pairing's [edges], or null. Each 4-byte group of [offsets], read
         * big-endian as an unsigned value, is one fraction.
         */
        fun of(offsets: ByteArray, edges: EdgeSecret): GridKey? {
            if (offsets.size != SIZE) return null
            val parts = DoubleArray(PARTS) { unitFraction(offsets, it * Integer.BYTES) }
            return GridKey(parts[APPROXIMATE_LAT], parts[APPROXIMATE_LON], parts[CITY_LAT], parts[CITY_LON], edges)
        }

        /** Four bytes of [bytes] from [at], big-endian unsigned, as a fraction in [0, 1). */
        fun unitFraction(bytes: ByteArray, at: Int = 0): Double {
            var value = 0L
            for (i in at until at + Integer.BYTES) {
                value = (value shl Byte.SIZE_BITS) or (bytes[i].toLong() and BYTE_MASK)
            }
            return value / U32
        }
    }
}

/** One cell of the grid at [level]; [row] counts from the south pole, [column] from the antimeridian. */
data class GridCell(val level: CoarseLevel, val row: Long, val column: Long)

/** A transformed point: where to say the person is, how sure that is, and the cell it came from. */
class CoarsePoint(val point: GeoPoint, val accuracyMeters: Int, val cell: GridCell) {
    override fun toString(): String = "CoarsePoint(accuracy=$accuracyMeters, redacted)"
}

/**
 * Maps a true point to the centre of its cell (LOCATION_SHARING.md section 2.2 and 14, ADR-106 item 4 and amendments).
 * Pure and **stateless**: the cell depends only on the point and the pairing's key, never on history, so a running
 * share and a new one put the same place in the same cell. The guarantees, precisely:
 *
 * - **A partition with secret edges.** Every edge between two neighbouring cells is moved by its own secret amount, up
 *   to [MAX_SHIFT_FRACTION] of a cell either way (so cells are 0.6 to 1.4 cells long on each axis). Each point belongs
 *   to exactly one cell.
 * - **Bounded.** The shared point is never further than [CoarseLevel.accuracyMeters] from the true point (594 m for
 *   Approximate, about 16 km for City).
 * - **Stable.** Every point of one cell gives the same centre, so repeating or averaging any number of updates from one
 *   cell gives the partner that centre again, never a better estimate.
 * - **What it does not hide.** A change of shared cell tells the partner that the person crossed that cell's edge,
 *   whose place they know only to within the shift band (0.4 of a cell, 240 m for Approximate) until they have seen it
 *   crossed or stood on; someone standing right on an edge can be shown alternating between two cells. The engine adds
 *   a fresh random hold before showing each change ([CrossingHold]), so the moment of the change says less about the
 *   moment of the crossing. A long straight trip at a steady speed can still be narrowed by many changes together.
 *
 * Rows are [CoarseLevel.cellMeters] of latitude; each row's cells are as wide in longitude as that many meters at the
 * row's centre latitude, capped at the full circle near the poles. O(1) time and space (at most four edge lookups).
 */
object PrecisionTransform {
    /** The largest secret move of an edge, as a fraction of a cell, either way. Below 0.5, so only neighbours swap. */
    const val MAX_SHIFT_FRACTION = 0.2
    private const val METERS_PER_DEGREE = 111_320.0
    private const val MIN_COS = 0.01
    private const val HALF_TURN = 180.0
    private const val FULL_TURN = 360.0
    private const val QUARTER_TURN = 90.0

    /** Half a cell: from an edge to the centre. */
    private const val HALF = 0.5

    fun snap(point: GeoPoint, platformAccuracyMeters: Int, level: CoarseLevel, key: GridKey): CoarsePoint {
        val cell = cellOf(point, level, key)
        return CoarsePoint(centre(cell, key), accuracy(platformAccuracyMeters, level), cell)
    }

    /** Never better than the platform's own accuracy, nor than the level's bound. */
    fun accuracy(platformAccuracyMeters: Int, level: CoarseLevel): Int =
        max(platformAccuracyMeters, level.accuracyMeters).coerceAtMost(LocationFix.MAX_ACCURACY_METERS)

    /** The cell [point] lies in, with every edge moved by its secret shift. Stateless. */
    fun cellOf(point: GeoPoint, level: CoarseLevel, key: GridKey): GridCell {
        val y = (point.latitude + QUARTER_TURN) / latStep(level) + key.latOffset(level)
        val base = floor(y).toLong()
        val fraction = y - base
        val row = when {
            fraction >= 1 + key.shift(horizontal(point, level, key, base)) -> base + 1
            fraction < key.shift(horizontal(point, level, key, base - 1)) -> base - 1
            else -> base
        }
        val x = columnCoordinate(point, level, key, row)
        val column = floor(x).toLong()
        val across = x - column
        return when {
            across >= 1 + verticalShift(level, row, column, key) -> GridCell(level, row, column + 1)
            across < verticalShift(level, row, column - 1, key) -> GridCell(level, row, column - 1)
            else -> GridCell(level, row, column)
        }
    }

    /**
     * The centre of [cell] (before shifts), clamped to valid latitudes. The first and last cells of a row, cut by the
     * antimeridian, take the centre of their part inside [-180, 180), so a centre always lies in its own cell.
     */
    fun centre(cell: GridCell, key: GridKey): GeoPoint {
        val dLat = latStep(cell.level)
        val dLon = lonStep(cell.level, cell.row, key)
        val offset = key.lonOffset(cell.level)
        val latitude = (cell.row + HALF) * dLat - key.latOffset(cell.level) * dLat - QUARTER_TURN
        val west = ((cell.column - offset) * dLon - HALF_TURN).coerceAtLeast(-HALF_TURN)
        val east = ((cell.column + 1 - offset) * dLon - HALF_TURN).coerceAtMost(HALF_TURN)
        return GeoPoint.of(latitude.coerceIn(-QUARTER_TURN, QUARTER_TURN), (west + east) / 2)
    }

    /**
     * The secret shift of the vertical edge between [column] and [column] + 1 of [row]. Edges of the first and last
     * cells of a row (at the antimeridian) are not moved, so no point is ever put in a cell beyond it.
     */
    private fun verticalShift(level: CoarseLevel, row: Long, column: Long, key: GridKey): Double {
        val last = ceil(FULL_TURN / lonStep(level, row, key) + key.lonOffset(level)).toLong() - 1
        return if (column <= 0 || column + 1 >= last) {
            0.0
        } else {
            key.shift(GridEdge(level, horizontal = false, row = row, column = column))
        }
    }

    /**
     * Whether [point] is within the farthest reach any shifted [cell] can have ([MAX_SHIFT_FRACTION] past its unshifted
     * edges): showing [cell] for such a point still keeps [CoarseLevel.accuracyMeters].
     */
    fun withinReach(cell: GridCell, point: GeoPoint, key: GridKey): Boolean {
        val centre = centre(cell, key)
        val reach = HALF + MAX_SHIFT_FRACTION
        return abs(point.latitude - centre.latitude) <= latStep(cell.level) * reach &&
            abs(wrap(point.longitude - centre.longitude)) <= lonStep(cell.level, cell.row, key) * reach
    }

    /** The horizontal edge above row [lower] at [point]'s longitude, counted in row [lower]'s columns. */
    private fun horizontal(point: GeoPoint, level: CoarseLevel, key: GridKey, lower: Long): GridEdge =
        GridEdge(
            level,
            horizontal = true,
            row = lower,
            column = floor(columnCoordinate(point, level, key, lower)).toLong(),
        )

    private fun columnCoordinate(point: GeoPoint, level: CoarseLevel, key: GridKey, row: Long): Double =
        (point.longitude + HALF_TURN) / lonStep(level, row, key) + key.lonOffset(level)

    private fun latStep(level: CoarseLevel): Double = level.cellMeters / METERS_PER_DEGREE

    private fun lonStep(level: CoarseLevel, row: Long, key: GridKey): Double {
        val dLat = latStep(level)
        val rowCentre = ((row + HALF) * dLat - key.latOffset(level) * dLat - QUARTER_TURN)
            .coerceIn(-QUARTER_TURN, QUARTER_TURN)
        val cos = max(cos(GeoMath.radians(rowCentre)), MIN_COS)
        return (level.cellMeters / (METERS_PER_DEGREE * cos)).coerceAtMost(FULL_TURN)
    }

    private fun wrap(degrees: Double): Double = ((degrees + HALF_TURN) % FULL_TURN + FULL_TURN) % FULL_TURN - HALF_TURN
}

/**
 * The fresh random hold before a change of cell is shown (ADR-106 amendment, security re-review M-C): when the cell
 * changes, the previous one stays shown for a fresh random 0 to [maxWindows] sampling windows ([draw] gives a uniform
 * integer below its bound, from a secure source), but never once the point leaves the previous cell's farthest reach
 * ([PrecisionTransform.withinReach]), so the accuracy bound always holds. A return to the shown cell cancels the hold.
 * One per share; O(1) state; not thread-safe.
 */
class CrossingHold(private val maxWindows: Int, private val draw: (Int) -> Int) {
    private var shown: GridCell? = null
    private var pending: GridCell? = null
    private var left = 0

    /** What to show for [snapped], the stateless cell of [point], at one sampling window. */
    fun apply(snapped: CoarsePoint, point: GeoPoint, key: GridKey): CoarsePoint {
        val current = shown
        if (current == null || current.level != snapped.cell.level || current == snapped.cell) {
            shown = snapped.cell
            pending = null
            return snapped
        }
        if (pending != snapped.cell) {
            // One draw per departure from the shown cell: moving on to a third cell during a hold does not extend it.
            if (pending == null) left = draw(maxWindows + 1).coerceIn(0, maxWindows)
            pending = snapped.cell
        }
        if (left > 0 && PrecisionTransform.withinReach(current, point, key)) {
            left--
            return CoarsePoint(PrecisionTransform.centre(current, key), snapped.accuracyMeters, current)
        }
        shown = snapped.cell
        pending = null
        return snapped
    }
}
