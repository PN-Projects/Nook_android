package nook.core.designsystem.color

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WCAG 2.1 AA for text (success criterion 1.4.3, 4.5:1 for normal text) computed from the token colours in every
 * theme, dark and light (ADR-122). It covers every pair the screens draw text in: the text tokens on every surface and
 * on both bubbles, accents and status colours used as text (section headers, the typing line, danger rows, warning
 * captions) on every surface, the ink on accent fills (badges, avatars), and the on-media ink on the scrim over any
 * picture. Non-text marks (icons, switch tracks, the read ticks) keep 3:1 (criterion 1.4.11), as in ContrastTest.
 */
class TextContrastTest {

    private val accents = PartnerAccent.entries.map { it.rgb }

    @Test
    fun `there is at least one dark and one light theme under test`() {
        assertTrue(NookThemes.all.any { it.isDark })
        assertTrue(NookThemes.all.any { !it.isDark })
    }

    @Test
    fun `body and caption text reach AA on every surface and on both bubbles`() {
        NookThemes.all.forEach { theme ->
            accents.forEach { mine ->
                val couple = CoupleColors.resolve(theme, mine, theme.defaultPartnerAccent)
                (theme.surfaces + couple.bubbleMine).forEach { bg ->
                    assertText(theme, "textPrimary", theme.textPrimary, bg)
                    assertText(theme, "textSecondary", theme.textSecondary, bg)
                }
            }
        }
    }

    @Test
    fun `status colours drawn as text reach AA on every surface`() {
        NookThemes.all.forEach { theme ->
            listOf("success" to theme.success, "warning" to theme.warning, "danger" to theme.danger)
                .forEach { (role, raw) ->
                    val drawn = theme.readable(raw)
                    theme.surfaces.forEach { bg -> assertText(theme, role, drawn, bg) }
                }
        }
    }

    @Test
    fun `readable keeps a colour that already passes unchanged`() {
        NookThemes.all.forEach { theme ->
            assertEquals(theme.textPrimary, theme.readable(theme.textPrimary))
        }
    }

    @Test
    fun `every accent pair as text reaches AA on every surface`() {
        NookThemes.all.forEach { theme ->
            accents.forEach { mine ->
                accents.forEach { partner ->
                    val couple = CoupleColors.resolve(theme, mine, partner)
                    theme.surfaces.forEach { bg ->
                        assertText(theme, "mine", couple.mine, bg)
                        assertText(theme, "partner", couple.partner, bg)
                        assertText(theme, "us", couple.us, bg)
                    }
                }
            }
        }
    }

    @Test
    fun `ink on an accent fill reaches AA for badge and avatar text`() {
        NookThemes.all.forEach { theme ->
            accents.forEach { mine ->
                accents.forEach { partner ->
                    val couple = CoupleColors.resolve(theme, mine, partner)
                    listOf("mine" to couple.mine, "partner" to couple.partner, "us" to couple.us)
                        .forEach { (role, fill) -> assertText(theme, "ink on $role", ColorMath.inkFor(fill), fill) }
                }
            }
        }
    }

    @Test
    fun `primary button text reaches AA in every theme`() {
        // NookPrimaryButton: the background colour on a textPrimary fill.
        NookThemes.all.forEach { theme -> assertText(theme, "primary button", theme.background, theme.textPrimary) }
    }

    @Test
    fun `on-media ink on the scrim reaches AA over white, black and mid grey pictures`() {
        listOf(0xFFFFFF, 0x000000, 0x808080, 0xFFE0A0, 0xA0E0FF).forEach { picture ->
            val scrim = ColorMath.blackOver(MediaInk.SCRIM_ALPHA, picture)
            val ratio = ColorMath.contrast(MediaInk.ON_MEDIA, scrim)
            assertTrue("on-media over %06X is %.2f".format(picture, ratio), ratio >= ColorMath.AA_TEXT)
        }
    }

    @Test
    fun `the old 56 percent scrim fell short over white, which is why it changed`() {
        val old = ColorMath.blackOver(OLD_SCRIM_ALPHA, 0xFFFFFF)
        assertTrue(ColorMath.contrast(MediaInk.ON_MEDIA, old) < ColorMath.AA_TEXT)
    }

    @Test
    fun `ensureContrastOnAll reaches the ratio against every background or falls back to white or ink`() {
        val dark = listOf(0x120F14, 0x1A161D, 0x231E27)
        val light = listOf(0xFBF5F3, 0xFFFFFF, 0xF4EAE7)
        for (fg in 0..0xFFFFFF step 0x0A1337) {
            listOf(dark, light).forEach { backgrounds ->
                val adjusted = ColorMath.ensureContrastOnAll(fg, backgrounds, ColorMath.AA_TEXT)
                backgrounds.forEach { bg ->
                    val ratio = ColorMath.contrast(adjusted, bg)
                    assertTrue("%06X on %06X is %.2f".format(adjusted, bg, ratio), ratio >= ColorMath.AA_TEXT)
                }
            }
        }
    }

    @Test
    fun `blackOver composites by channel`() {
        assertEquals(0x000000, ColorMath.blackOver(1f, 0xFFFFFF))
        assertEquals(0xFFFFFF, ColorMath.blackOver(0f, 0xFFFFFF))
        assertEquals(0x666666, ColorMath.blackOver(0.6f, 0xFFFFFF))
    }

    private fun assertText(theme: NookColorTokens, role: String, fg: Int, bg: Int) {
        val ratio = ColorMath.contrast(fg, bg)
        assertTrue(
            "${theme.name} $role %06X on %06X is %.2f < 4.5".format(fg, bg, ratio),
            ratio >= ColorMath.AA_TEXT,
        )
    }

    private companion object {
        const val OLD_SCRIM_ALPHA = 0x8F / 255f
    }
}
