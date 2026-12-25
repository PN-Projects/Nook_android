package nook.feature.lock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** ADR-098 item 3: only a deliberate shake fires; ordinary motion and bad input never do. */
class ShakeDetectorTest {
    private val g = ShakeDetector.STANDARD_GRAVITY

    private fun ShakeDetector.jolt(atMillis: Long): Boolean = onSample(0f, 3f * g, 0f, atMillis * MS)

    private fun ShakeDetector.still(atMillis: Long): Boolean = onSample(0f, 0f, g, atMillis * MS)

    @Test
    fun `three firm jolts within the window make one shake`() {
        val detector = ShakeDetector()
        assertFalse(detector.jolt(0))
        assertFalse(detector.jolt(200))
        assertTrue(detector.jolt(400))
    }

    @Test
    fun `jolts spread wider than the window never fire`() {
        val detector = ShakeDetector()
        var fired = false
        for (i in 0 until JOLTS_PER_RUN) fired = fired || detector.jolt(i * 700L)
        assertFalse(fired)
    }

    @Test
    fun `samples of one swing count once`() {
        val detector = ShakeDetector()
        // Ten samples 20 ms apart are one jolt: below the minimum gap.
        val fired = (0 until 10).map { detector.jolt(it * 20L) }
        assertFalse(fired.any { it })
    }

    @Test
    fun `after a shake the cooldown keeps a long shake from firing twice`() {
        val detector = ShakeDetector()
        var shakes = 0
        // Three seconds of continuous shaking, a jolt every 150 ms.
        for (t in 0L..3_000L step 150L) if (detector.jolt(t)) shakes++
        assertEquals(2, shakes) // once at 300 ms, once more after the 2 s cooldown has passed
    }

    @Test
    fun `random ordinary motion below the jolt threshold never fires`() {
        val random = Random(SEED)
        val detector = ShakeDetector()
        var t = 0L
        repeat(SAMPLES) {
            t += random.nextLong(5, 80)
            // Walking, a bus, a pocket: up to about twice gravity in any direction.
            val scale = random.nextFloat() * 2.2f * g
            val (x, y, z) = Triple(random.nextFloat() - 0.5f, random.nextFloat() - 0.5f, random.nextFloat() - 0.5f)
            val norm = kotlin.math.sqrt(x * x + y * y + z * z).coerceAtLeast(1e-3f)
            assertFalse(detector.onSample(x / norm * scale, y / norm * scale, z / norm * scale, t * MS))
        }
    }

    @Test
    fun `a dropped phone (one hard jolt) or a phone lying still never fires`() {
        val detector = ShakeDetector()
        assertFalse(detector.onSample(0f, 0f, 8f * g, 0))
        for (t in 1L..2_000L step 20L) assertFalse(detector.still(t))
    }

    @Test
    fun `non-finite values and time going backwards are ignored`() {
        val detector = ShakeDetector()
        assertFalse(detector.onSample(Float.NaN, 0f, 0f, 0))
        assertFalse(detector.onSample(Float.POSITIVE_INFINITY, 0f, 0f, MS))
        assertFalse(detector.jolt(1_000))
        assertFalse(detector.jolt(1_200))
        assertFalse("backwards: ignored", detector.jolt(500))
        assertTrue(detector.jolt(1_400))
    }

    @Test
    fun `reset forgets the jolts so far`() {
        val detector = ShakeDetector()
        detector.jolt(0)
        detector.jolt(200)
        detector.reset()
        assertFalse(detector.jolt(400))
    }

    private companion object {
        const val MS = 1_000_000L
        const val SEED = 98L
        const val SAMPLES = 20_000
        const val JOLTS_PER_RUN = 10
    }
}
