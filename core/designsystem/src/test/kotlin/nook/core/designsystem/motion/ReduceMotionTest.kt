package nook.core.designsystem.motion

import nook.core.designsystem.theme.NookMotion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-122: the system's "Remove animations" (animator scale 0) is reduce motion, and durations then collapse. */
class ReduceMotionTest {

    @Test
    fun `only an animator scale of zero reduces motion`() {
        assertTrue(ReduceMotion.fromAnimatorScale(0f))
        listOf(0.5f, 1f, 1.5f, 10f).forEach { assertFalse(ReduceMotion.fromAnimatorScale(it)) }
    }

    @Test
    fun `durations are zero with reduced motion and unchanged otherwise`() {
        val still = NookMotion(reduceMotion = true)
        val moving = NookMotion(reduceMotion = false)
        listOf(still.shortMillis, still.mediumMillis, still.longMillis).forEach { assertEquals(0, still.duration(it)) }
        assertEquals(moving.shortMillis, moving.duration(moving.shortMillis))
        assertEquals(moving.longMillis, moving.duration(moving.longMillis))
    }
}
