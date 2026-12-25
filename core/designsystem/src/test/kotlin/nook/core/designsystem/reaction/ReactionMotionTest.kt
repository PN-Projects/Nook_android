package nook.core.designsystem.reaction

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-090: reduce-motion turns the rising flight into a fade in place, and the paths stay in range. */
class ReactionMotionTest {
    private val sprite = ReactionSprite(1, 1, mine = false, position = 0.5f, startNanos = 0, 1_600, phase = 0.3f)

    @Test
    fun reducedMotionOrAnimationsOffSelectTheFade() {
        assertEquals(ReactionMotion.Rise, ReactionMotion.select(reduceMotion = false, animatorScale = 1f))
        assertEquals(ReactionMotion.Rise, ReactionMotion.select(reduceMotion = false, animatorScale = 0.5f))
        assertEquals(ReactionMotion.Fade, ReactionMotion.select(reduceMotion = true, animatorScale = 1f))
        assertEquals(ReactionMotion.Fade, ReactionMotion.select(reduceMotion = false, animatorScale = 0f))
        assertEquals(ReactionMotion.Fade, ReactionMotion.select(reduceMotion = false, animatorScale = -1f))
        assertEquals(ReactionMotion.Fade, ReactionMotion.select(reduceMotion = false, animatorScale = Float.NaN))
    }

    @Test
    fun theFadeNeverMovesOrScales() {
        steps().forEach { progress ->
            assertEquals(0f, ReactionPath.rise(ReactionMotion.Fade, progress))
            assertEquals(0f, ReactionPath.wobble(ReactionMotion.Fade, sprite, progress))
            assertEquals(1f, ReactionPath.scale(ReactionMotion.Fade, progress))
            assertTrue(ReactionPath.alpha(ReactionMotion.Fade, progress) in 0f..1f)
        }
        assertEquals("gone at the end", 0f, ReactionPath.alpha(ReactionMotion.Fade, 1f))
    }

    @Test
    fun theRiseClimbsSteadilyAndStaysInRange() {
        var last = -1f
        steps().forEach { progress ->
            val rise = ReactionPath.rise(ReactionMotion.Rise, progress)
            assertTrue("monotonic", rise >= last)
            last = rise
            assertTrue(ReactionPath.wobble(ReactionMotion.Rise, sprite, progress) in -1f..1f)
            assertTrue(ReactionPath.alpha(ReactionMotion.Rise, progress) in 0f..1f)
            assertTrue(ReactionPath.scale(ReactionMotion.Rise, progress) in 0.6f..1f)
        }
        assertEquals(1f, ReactionPath.rise(ReactionMotion.Rise, 1f))
    }

    @Test
    fun progressIsClampedToTheSpritesLife() {
        assertEquals(0f, ReactionPath.progress(sprite, -5))
        assertEquals(0.5f, ReactionPath.progress(sprite, 800_000_000L))
        assertEquals(1f, ReactionPath.progress(sprite, Long.MAX_VALUE))
    }

    private fun steps(): List<Float> = (0..STEPS).map { it / STEPS.toFloat() }

    private companion object {
        const val STEPS = 100
    }
}
