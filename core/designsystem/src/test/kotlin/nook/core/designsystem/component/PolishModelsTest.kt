package nook.core.designsystem.component

import io.kotest.property.Arb
import io.kotest.property.arbitrary.boolean
import io.kotest.property.arbitrary.filter
import io.kotest.property.arbitrary.float
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-122: the predictive back preview and the loading placeholders' bounds, as pure functions. */
class PolishModelsTest {
    /** Finite progress values in 0..1 (the generator's edge cases include NaN, covered by the bounds test). */
    private val unit = Arb.float(0f, 1f).filter { !it.isNaN() }

    @Test
    fun `the page is untouched at rest and at its smallest at the commit point`() {
        assertEquals(1f, PredictiveBackPreview.scale(0f), 0f)
        assertEquals(0f, PredictiveBackPreview.shift(0f, fromLeft = true), 0f)
        assertEquals(0f, PredictiveBackPreview.corner(0f), 0f)
        assertEquals(PredictiveBackPreview.MIN_SCALE, PredictiveBackPreview.scale(1f), 1e-6f)
        assertEquals(PredictiveBackPreview.MAX_SHIFT, PredictiveBackPreview.shift(1f, fromLeft = true), 1e-6f)
        assertEquals(-PredictiveBackPreview.MAX_SHIFT, PredictiveBackPreview.shift(1f, fromLeft = false), 1e-6f)
    }

    @Test
    fun `any progress, even out of range or NaN, stays within the preview's bounds`() = runTest {
        checkAll(Arb.float(), Arb.boolean()) { progress, fromLeft ->
            val scale = PredictiveBackPreview.scale(progress)
            val shift = PredictiveBackPreview.shift(progress, fromLeft)
            val corner = PredictiveBackPreview.corner(progress)
            assertTrue(scale in PredictiveBackPreview.MIN_SCALE..1f)
            assertTrue(kotlin.math.abs(shift) <= PredictiveBackPreview.MAX_SHIFT)
            assertTrue(corner in 0f..1f)
        }
    }

    @Test
    fun `a larger progress never grows the page back`() = runTest {
        checkAll(unit, unit) { a, b ->
            val (low, high) = if (a <= b) a to b else b to a
            assertTrue(PredictiveBackPreview.scale(high) <= PredictiveBackPreview.scale(low))
        }
    }

    @Test
    fun `placeholders draw between one and the maximum number of items`() = runTest {
        checkAll(Arb.int()) { requested ->
            assertTrue(NookSkeleton.itemCount(requested) in 1..NookSkeleton.MAX_ITEMS)
        }
        assertEquals(5, NookSkeleton.itemCount(5))
    }
}
