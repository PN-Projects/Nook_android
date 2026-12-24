package nook.core.designsystem.color

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Automated contrast test over the token table (UX_SPEC.md section 1.1: every text pair meets AA) and over every pair
 * of partner accents in every theme (COUPLE_UI_AND_ASSETS.md section 1.2).
 */
class ContrastTest {

    @Test
    fun `known contrast reference values`() {
        assertEquals(21.0, ColorMath.contrast(0x000000, 0xFFFFFF), 0.01)
        assertEquals(1.0, ColorMath.contrast(0x777777, 0x777777), 0.0001)
    }

    @Test
    fun `primary and secondary text meet AA on every surface of every theme`() {
        NookThemes.all.forEach { theme ->
            listOf(theme.background, theme.surface, theme.surfaceRaised).forEach { bg ->
                assertAtLeast(theme, "textPrimary", theme.textPrimary, bg, ColorMath.AA_TEXT)
                assertAtLeast(theme, "textSecondary", theme.textSecondary, bg, ColorMath.AA_TEXT)
            }
        }
    }

    @Test
    fun `status colors are distinguishable as large text and icons on every theme`() {
        NookThemes.all.forEach { theme ->
            listOf(theme.success, theme.warning, theme.danger).forEach { color ->
                assertAtLeast(theme, "status", color, theme.background, ColorMath.AA_LARGE)
                assertAtLeast(theme, "status", color, theme.surface, ColorMath.AA_LARGE)
            }
        }
    }

    @Test
    fun `every accent pair resolves to readable mine, partner and blended colors`() {
        NookThemes.all.forEach { theme ->
            PartnerAccent.entries.forEach { mine ->
                PartnerAccent.entries.forEach { partner ->
                    val couple = CoupleColors.resolve(theme, mine.rgb, partner.rgb)
                    assertAtLeast(theme, "mine", couple.mine, theme.background, ColorMath.AA_LARGE)
                    assertAtLeast(theme, "partner", couple.partner, theme.background, ColorMath.AA_LARGE)
                    assertAtLeast(theme, "us", couple.us, theme.background, ColorMath.AA_LARGE)
                    assertAtLeast(theme, "bubble text", theme.textPrimary, couple.bubbleMine, ColorMath.AA_TEXT)
                    assertAtLeast(theme, "bubble meta", theme.textSecondary, couple.bubbleMine, ColorMath.AA_TEXT)
                    assertAtLeast(theme, "read ticks", couple.bubbleTick, couple.bubbleMine, ColorMath.AA_LARGE)
                }
            }
        }
    }

    @Test
    fun `ensureContrast always reaches the requested ratio`() {
        val backgrounds = NookThemes.all.map { it.background } + listOf(0x808080, 0x3366FF)
        for (fg in 0..0xFFFFFF step 0x050B11) {
            backgrounds.forEach { bg ->
                val adjusted = ColorMath.ensureContrast(fg, bg, ColorMath.AA_TEXT)
                assertTrue(ColorMath.contrast(adjusted, bg) >= ColorMath.AA_TEXT)
            }
        }
    }

    @Test
    fun `blend endpoints return the inputs`() {
        assertEquals(0xE8795C, ColorMath.blend(0xE8795C, 0xD95C8A, 0.0))
        assertEquals(0xD95C8A, ColorMath.blend(0xE8795C, 0xD95C8A, 1.0))
    }

    private fun assertAtLeast(theme: NookColorTokens, role: String, fg: Int, bg: Int, minimum: Double) {
        val ratio = ColorMath.contrast(fg, bg)
        assertTrue("${theme.name} $role %06X on %06X is %.2f < $minimum".format(fg, bg, ratio), ratio >= minimum)
    }
}
