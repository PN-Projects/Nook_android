package nook.core.location

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.byte
import io.kotest.property.arbitrary.byteArray
import io.kotest.property.arbitrary.constant
import io.kotest.property.arbitrary.double
import io.kotest.property.arbitrary.enum
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import java.util.SplittableRandom
import kotlin.math.cos
import kotlin.math.sin

/**
 * The precision transform (LOCATION_SHARING.md section 2.2 and 14, ADR-106 item 4 and its amendments, acceptance test
 * 3): a stateless partition with secret edge shifts. The shared point is a cell centre that does not move while the
 * person stays in the cell, is never further from the true point than the level's stated accuracy (with or without the
 * crossing hold), can never be averaged back to the true point, and a place maps to one cell whatever came before.
 */
class PrecisionTransformTest {

    private val seeds = Arb.byteArray(Arb.constant(GridKey.SIZE), Arb.byte())
    private val latitudes = Arb.double(-80.0, 80.0, includeNaNs = false)
    private val longitudes = Arb.double(-179.99, 179.99, includeNaNs = false)

    @Test
    fun `the shared point is within the stated accuracy and never the exact point`() = runTest {
        checkAll(PropTestConfig(iterations = 3_000), seeds, Arb.enum<CoarseLevel>(), latitudes, longitudes) {
                seed, level, lat, lon ->
            val point = GeoPoint.of(lat, lon)
            val shared = PrecisionTransform.snap(point, 5, level, testKey(seed))
            val distance = GeoMath.distanceMeters(point, shared.point)
            assertTrue("$level within its accuracy: $distance", distance <= level.accuracyMeters * TOLERANCE)
            assertNotEquals("the exact coordinate never leaves", point, shared.point)
            assertTrue("never better than the bound", shared.accuracyMeters >= level.accuracyMeters)
        }
    }

    @Test
    fun `accuracy is never better than the platform's`() {
        val key = testKey(ByteArray(GridKey.SIZE) { it.toByte() })
        val shared = PrecisionTransform.snap(GeoPoint.of(48.0, 11.0), 2_000, CoarseLevel.Approximate, key)
        assertEquals(2_000, shared.accuracyMeters)
        assertEquals(594, CoarseLevel.Approximate.accuracyMeters)
    }

    @Test
    fun `every update from one cell gives the same point, so averaging learns nothing more`() = runTest {
        checkAll(PropTestConfig(iterations = 300), seeds, Arb.enum<CoarseLevel>(), latitudes, longitudes) {
                seed, level, lat, lon ->
            val key = testKey(seed)
            val random = Random(seed.contentHashCode().toLong())
            // A person standing within 15 percent of a cell's centre: shifted edges stay at least 30 percent away.
            val centre = PrecisionTransform.centre(PrecisionTransform.cellOf(GeoPoint.of(lat, lon), level, key), key)
            val latStep = level.cellMeters / METERS_PER_DEGREE
            val lonStep = latStep / cos(Math.toRadians(centre.latitude))
            val truth = GeoPoint.of(
                centre.latitude + (random.nextDouble() - 0.5) * 0.3 * latStep,
                centre.longitude + (random.nextDouble() - 0.5) * 0.3 * lonStep,
            )
            val shared = (0 until UPDATES).map {
                // GPS noise of about 20 m around a person standing still.
                val noisy = GeoPoint.of(
                    truth.latitude + random.nextGaussian() * NOISE_DEGREES,
                    truth.longitude + random.nextGaussian() * NOISE_DEGREES,
                )
                PrecisionTransform.snap(noisy, 20, level, key)
            }
            val first = shared.first()
            assertTrue("one point for the whole stay", shared.all { it.point == first.point })
            val meanLat = shared.map { it.point.latitude }.average()
            val meanLon = shared.map { it.point.longitude }.average()
            val averaged = GeoMath.distanceMeters(truth, GeoPoint.of(meanLat, meanLon))
            val single = GeoMath.distanceMeters(truth, first.point)
            assertEquals("averaging gets no closer than one update", single, averaged, 1.0)
        }
    }

    @Test
    fun `a cell's centre lies in that cell and snapping gives it`() = runTest {
        checkAll(PropTestConfig(iterations = 500), seeds, Arb.enum<CoarseLevel>(), latitudes, longitudes) {
                seed, level, lat, lon ->
            val key = testKey(seed)
            val cell = PrecisionTransform.cellOf(GeoPoint.of(lat, lon), level, key)
            val centre = PrecisionTransform.centre(cell, key)
            assertEquals(cell, PrecisionTransform.cellOf(centre, level, key))
            assertEquals(centre, PrecisionTransform.snap(GeoPoint.of(lat, lon), 1, level, key).point)
        }
    }

    /**
     * Security re-review M-C: the partition is stateless. A place maps to the same cell whatever the walk that led
     * there, so a new share and a running one agree; with the crossing hold, they agree as soon as the hold ends, and
     * the bound holds throughout.
     */
    @Test
    fun `the same point maps to the same cell with or without history, and the hold keeps the bound`() = runTest {
        checkAll(PropTestConfig(iterations = 150), seeds, Arb.enum<CoarseLevel>(), latitudes, longitudes) {
                seed, level, lat, lon ->
            val key = testKey(seed)
            val random = Random(seed.contentHashCode().toLong())
            val hold = CrossingHold(HOLD_WINDOWS) { bound -> random.nextInt(bound) }
            val walk = randomWalk(random, level, lat, lon)
            val fresh = walk.map { PrecisionTransform.cellOf(it, level, key) }
            // The same places in reverse order: each one maps to the same cell.
            assertEquals(fresh, walk.reversed().map { PrecisionTransform.cellOf(it, level, key) }.reversed())
            var heldSteps = 0
            walk.forEachIndexed { i, truth ->
                val shown = hold.apply(PrecisionTransform.snap(truth, 5, level, key), truth, key)
                val distance = GeoMath.distanceMeters(truth, shown.point)
                assertTrue("$level within its accuracy, held or not", distance <= level.accuracyMeters * TOLERANCE)
                if (shown.cell == fresh[i]) heldSteps = 0 else heldSteps++
                assertTrue("a hold lasts at most $HOLD_WINDOWS windows", heldSteps <= HOLD_WINDOWS)
            }
        }
    }

    @Test
    fun `a hold of zero windows shows exactly the stateless cell`() {
        val key = testKey(ByteArray(GridKey.SIZE) { (it * 5).toByte() })
        val random = Random(3)
        val hold = CrossingHold(0) { 0 }
        randomWalk(random, CoarseLevel.Approximate, 45.0, 7.0).forEach { truth ->
            val snapped = PrecisionTransform.snap(truth, 5, CoarseLevel.Approximate, key)
            assertEquals(snapped.cell, hold.apply(snapped, truth, key).cell)
        }
    }

    /**
     * Each edge is moved by its own secret amount: walking north across one edge, the cell changes within 0.2 of a cell
     * of the unshifted edge, at a place that differs from pairing to pairing (spread over the band), and at the same
     * place whichever way the edge is crossed (one shift per unordered edge).
     */
    @Test
    fun `each edge's place is secret per pairing and the same in both directions`() {
        val offsets = ByteArray(GridKey.SIZE) { (it * 13).toByte() }
        val level = CoarseLevel.Approximate
        val places = (0 until KEYS).map { seed ->
            val key = GridKey.of(offsets, seededEdges(seed.toLong()))!!
            // Both walks on one meridian, from the centres of the two cells that share the edge.
            val below = PrecisionTransform.centre(PrecisionTransform.cellOf(GeoPoint.of(47.3, 8.5), level, key), key)
            val above = GeoPoint.of(below.latitude + level.cellMeters / METERS_PER_DEGREE, below.longitude)
            val north = changeAt(key, level, below, step = STEP)
            val south = changeAt(key, level, above, step = -STEP)
            assertTrue("within the band: $north", kotlin.math.abs(north) <= BAND * level.cellMeters + STEP)
            assertEquals("one place for the edge, whichever way it is crossed", north, south, 2 * STEP)
            north
        }
        val spread = places.max() - places.min()
        assertTrue("spread over the band, $spread m", spread >= SPREAD_FRACTION * level.cellMeters)
    }

    @Test
    fun `the grid key is redacted, sized and shifts the grid`() {
        assertNull(GridKey.of(ByteArray(15), EDGES))
        val a = testKey(ByteArray(GridKey.SIZE))
        val b = testKey(ByteArray(GridKey.SIZE) { 0x55 })
        assertEquals("GridKey(redacted)", a.toString())
        val point = GeoPoint.of(40.0, -3.7)
        assertNotEquals(
            PrecisionTransform.snap(point, 5, CoarseLevel.City, a).point,
            PrecisionTransform.snap(point, 5, CoarseLevel.City, b).point,
        )
        assertEquals("GeoPoint(redacted)", point.toString())
    }

    @Test
    fun `cells near the poles and the antimeridian stay valid`() {
        val key = testKey(ByteArray(GridKey.SIZE) { (it * 11).toByte() })
        val edges = listOf(
            GeoPoint.of(89.99, 10.0),
            GeoPoint.of(-89.99, -170.0),
            GeoPoint.of(0.0, 179.999),
            GeoPoint.of(0.0, -180.0),
        )
        edges.forEach { point ->
            CoarseLevel.entries.forEach { level ->
                val shared = PrecisionTransform.snap(point, 5, level, key).point
                assertTrue(shared.latitudeE7 in -GeoPoint.MAX_LATITUDE_E7..GeoPoint.MAX_LATITUDE_E7)
                assertTrue(shared.longitudeE7 in -GeoPoint.MAX_LONGITUDE_E7 until GeoPoint.MAX_LONGITUDE_E7)
            }
        }
    }

    /**
     * Walks along [start]'s meridian from [start] (a cell centre) in [step]-metre steps north (or south); how far past
     * the unshifted edge, in metres north of it, the cell changed: the edge's secret shift, to within one step.
     */
    private fun changeAt(key: GridKey, level: CoarseLevel, start: GeoPoint, step: Double): Double {
        val firstCell = PrecisionTransform.cellOf(start, level, key)
        val half = level.cellMeters / METERS_PER_DEGREE / 2
        val edge = if (step > 0) start.latitude + half else start.latitude - half
        var metres = 0.0
        while (kotlin.math.abs(metres) < level.cellMeters) {
            metres += step
            val point = GeoPoint.of(start.latitude + metres / METERS_PER_DEGREE, start.longitude)
            if (PrecisionTransform.cellOf(point, level, key) != firstCell) {
                return (point.latitude - edge) * METERS_PER_DEGREE
            }
        }
        error("never changed")
    }

    /** Steps of mixed speed (2 to 60 m, scaled to the level) in random directions from (lat, lon). */
    private fun randomWalk(random: Random, level: CoarseLevel, lat: Double, lon: Double): List<GeoPoint> {
        val scale = level.cellMeters / CoarseLevel.Approximate.cellMeters
        var y = lat
        var x = lon
        return (0 until WALK_STEPS).map {
            val metres = (2 + random.nextDouble() * 58) * scale
            val heading = random.nextDouble() * 2 * Math.PI
            y = (y + metres * cos(heading) / METERS_PER_DEGREE).coerceIn(-80.0, 80.0)
            x += metres * sin(heading) / (METERS_PER_DEGREE * cos(Math.toRadians(y)))
            x = ((x + 180.0) % 360.0 + 360.0) % 360.0 - 180.0
            GeoPoint.of(y, x)
        }
    }

    private companion object {
        /** A pairing's edge secret for tests: a seeded pseudo-random fraction per edge. */
        fun seededEdges(seed: Long) = EdgeSecret { edge -> SplittableRandom(seed * 31 + edge.hashCode()).nextDouble() }

        val EDGES = seededEdges(0)

        fun testKey(seed: ByteArray): GridKey = GridKey.of(seed, seededEdges(seed.contentHashCode().toLong()))!!

        const val WALK_STEPS = 120
        const val HOLD_WINDOWS = 3
        const val KEYS = 200
        const val STEP = 1.0
        const val BAND = 0.2
        const val SPREAD_FRACTION = 0.25
        const val TOLERANCE = 1.05
        const val UPDATES = 200
        const val NOISE_DEGREES = 0.0002
        const val METERS_PER_DEGREE = 111_320.0
    }
}
