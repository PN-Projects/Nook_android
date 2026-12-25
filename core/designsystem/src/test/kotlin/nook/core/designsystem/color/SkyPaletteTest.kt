package nook.core.designsystem.color

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Two Skies palette (ADR-092): readable at every minute, deterministic, and continuous across midnight. */
class SkyPaletteTest {
    @Test
    fun `the ink over the sky meets AA for body text at every minute of the day`() {
        for (minute in 0 until SkyPalette.DAY_MINUTES) {
            val sky = SkyPalette.at(minute)
            val top = ColorMath.contrast(SkyPalette.INK, sky.top)
            val bottom = ColorMath.contrast(SkyPalette.INK, sky.bottom)
            assertTrue("minute $minute top $top", top >= ColorMath.AA_TEXT)
            assertTrue("minute $minute bottom $bottom", bottom >= ColorMath.AA_TEXT)
        }
    }

    @Test
    fun `the same minute always gives the same sky and the day wraps`() {
        assertEquals(SkyPalette.at(MIDDAY), SkyPalette.at(MIDDAY))
        assertEquals(SkyPalette.at(0), SkyPalette.at(SkyPalette.DAY_MINUTES))
        assertEquals(SkyPalette.at(SkyPalette.DAY_MINUTES - 1), SkyPalette.at(-1))
        assertNotEquals(SkyPalette.at(MIDDAY), SkyPalette.at(0))
    }

    @Test
    fun `neighbouring minutes change the sky only a little`() {
        for (minute in 0 until SkyPalette.DAY_MINUTES) {
            val now = SkyPalette.at(minute)
            val next = SkyPalette.at(minute + 1)
            assertTrue("minute $minute top", step(now.top, next.top) <= MAX_STEP)
            assertTrue("minute $minute bottom", step(now.bottom, next.bottom) <= MAX_STEP)
        }
    }

    @Test
    fun `night is from half past eight in the evening until six`() {
        assertTrue(SkyPalette.isNight(0))
        assertTrue(SkyPalette.isNight(20 * 60 + 30))
        assertTrue(SkyPalette.isNight(5 * 60 + 59))
        assertFalse(SkyPalette.isNight(6 * 60))
        assertFalse(SkyPalette.isNight(MIDDAY))
    }

    private fun step(a: Int, b: Int): Int = maxOf(
        kotlin.math.abs(ColorMath.red(a) - ColorMath.red(b)),
        kotlin.math.abs(ColorMath.green(a) - ColorMath.green(b)),
        kotlin.math.abs(ColorMath.blue(a) - ColorMath.blue(b)),
    )

    private companion object {
        const val MIDDAY = 12 * 60
        const val MAX_STEP = 4
    }
}
