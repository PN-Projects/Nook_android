package nook.core.designsystem.color

/**
 * Raw color tokens as packed 0xRRGGBB integers. Feature code never uses these directly; it reads the active
 * [NookColorTokens] from the theme. Default palette: UX_SPEC.md section 1.1.
 */
data class NookColorTokens(
    val name: ThemeName,
    val isDark: Boolean,
    val background: Int,
    val surface: Int,
    val surfaceRaised: Int,
    val hairline: Int,
    val textPrimary: Int,
    val textSecondary: Int,
    val success: Int,
    val warning: Int,
    val danger: Int,
    /** Default accent for "me" before the user picks one (Ember). */
    val defaultMyAccent: Int,
    /** Default accent for the partner before they pick one (Rose). */
    val defaultPartnerAccent: Int,
) {
    /** The three tones text is drawn on: background, surface and raised surface. */
    val surfaces: List<Int> get() = listOf(background, surface, surfaceRaised)

    /**
     * [color] as it is drawn for text and icons (ADR-122): adjusted just enough to reach WCAG 2.1 AA for normal text
     * (4.5:1) on every surface, so a status or accent colour may carry a caption, a section header or a danger row.
     * O(1): a bounded number of contrast steps.
     */
    fun readable(color: Int): Int = ColorMath.ensureContrastOnAll(color, surfaces, ColorMath.AA_TEXT)
}

/** Themes from COUPLE_UI_AND_ASSETS.md section 1.3. The time-aware theme is P2. */
enum class ThemeName { EmberNight, Moonlit, RoseDawn, Sunset, MidnightBlack }

object NookThemes {
    /** Ember Night: the default dark theme, exactly the UX_SPEC.md palette. */
    val EmberNight = NookColorTokens(
        name = ThemeName.EmberNight,
        isDark = true,
        background = 0x120F14,
        surface = 0x1A161D,
        surfaceRaised = 0x231E27,
        hairline = 0x2E2833,
        textPrimary = 0xF1EBF2,
        textSecondary = 0xA99FAE,
        success = 0x6FB08A,
        warning = 0xE3B04B,
        danger = 0xE0534F,
        defaultMyAccent = 0xE8795C,
        defaultPartnerAccent = 0xD95C8A,
    )

    /** Moonlit: cool dark with blue-violet surfaces. */
    val Moonlit = EmberNight.copy(
        name = ThemeName.Moonlit,
        background = 0x0E1118,
        surface = 0x151A24,
        surfaceRaised = 0x1D2330,
        hairline = 0x2A3242,
        textPrimary = 0xE9EDF5,
        textSecondary = 0x9DA6B8,
        defaultMyAccent = 0x8FA8E8,
        defaultPartnerAccent = 0xC99BE0,
    )

    /** Rose Dawn: the light theme (P2 in UX_SPEC, defined now so contrast is tested from the start). */
    val RoseDawn = NookColorTokens(
        name = ThemeName.RoseDawn,
        isDark = false,
        background = 0xFBF5F3,
        surface = 0xFFFFFF,
        surfaceRaised = 0xF4EAE7,
        hairline = 0xE6D8D4,
        textPrimary = 0x2A2026,
        textSecondary = 0x6E5F66,
        success = 0x2F7A52,
        warning = 0x8A6212,
        danger = 0xB3302C,
        defaultMyAccent = 0xB8482D,
        defaultPartnerAccent = 0xA8345F,
    )

    /** Sunset: warm dark with golden accents. */
    val Sunset = EmberNight.copy(
        name = ThemeName.Sunset,
        background = 0x16100C,
        surface = 0x1F1712,
        surfaceRaised = 0x2A1F18,
        hairline = 0x3A2C22,
        textPrimary = 0xF6ECE2,
        textSecondary = 0xB9A595,
        defaultMyAccent = 0xEBA64B,
        defaultPartnerAccent = 0xE07A5F,
    )

    /** Midnight Black: true black for OLED screens and sleep calls. */
    val MidnightBlack = EmberNight.copy(
        name = ThemeName.MidnightBlack,
        background = 0x000000,
        surface = 0x0B0A0C,
        surfaceRaised = 0x141216,
        hairline = 0x221F25,
        textPrimary = 0xE6E0E8,
        textSecondary = 0x948A99,
    )

    val all: List<NookColorTokens> = listOf(EmberNight, Moonlit, RoseDawn, Sunset, MidnightBlack)

    fun byName(name: ThemeName): NookColorTokens = all.first { it.name == name }
}

/**
 * The twelve harmonized personal accents a partner can choose (COUPLE_UI_AND_ASSETS.md section 1.2). Hues are spaced
 * around the wheel with similar perceived lightness so any pair blends well.
 */
enum class PartnerAccent(val rgb: Int) {
    Ember(0xE8795C),
    Rose(0xD95C8A),
    Coral(0xEE8A7A),
    Apricot(0xEBA64B),
    Honey(0xD9B44A),
    Sage(0x8FB58A),
    Teal(0x4FB3A9),
    Sky(0x6FAEDC),
    Periwinkle(0x8FA8E8),
    Lavender(0xA992E0),
    Orchid(0xC99BE0),
    Berry(0xC0587E),
}

/** Resolves the colors that depend on both partners: their own accents, adjusted for contrast, and the blend. */
data class CoupleColors(
    val mine: Int,
    val partner: Int,
    val us: Int,
    val bubbleMine: Int = 0,
    val bubbleTick: Int = 0,
) {
    companion object {
        /** How much of my accent tints my bubbles at most; lowered until both text colours keep AA on it. */
        private const val BUBBLE_TINT = 0.30
        private const val BUBBLE_STEPS = 10

        /**
         * Accents are adjusted so text drawn in them (section headers, captions, the typing line) stays readable: at
         * least 4.5:1 on every surface of the theme (WCAG 2.1 AA for normal text, ADR-122; before, 3:1 on the
         * background only). The shared color is the Oklab midpoint, adjusted the same way.
         */
        fun resolve(theme: NookColorTokens, mine: Int, partner: Int): CoupleColors {
            val us = theme.readable(ColorMath.blend(mine, partner))
            val bubble = bubbleFor(theme, mine)
            return CoupleColors(
                mine = theme.readable(mine),
                partner = theme.readable(partner),
                us = us,
                bubbleMine = bubble,
                bubbleTick = ColorMath.ensureContrast(us, bubble, ColorMath.AA_LARGE),
            )
        }

        /**
         * My bubble (ADR-074 item 4): the raised surface tinted towards my accent, as much as [BUBBLE_TINT] allows
         * while both text colours stay at AA on it. Bounded: at most [BUBBLE_STEPS] tries, and the untinted raised
         * surface (t = 0) always passes, because the theme guarantees AA there.
         */
        private fun bubbleFor(theme: NookColorTokens, accent: Int): Int {
            for (step in BUBBLE_STEPS downTo 1) {
                val candidate = ColorMath.blend(theme.surfaceRaised, accent, BUBBLE_TINT * step / BUBBLE_STEPS)
                val readable = ColorMath.contrast(theme.textPrimary, candidate) >= ColorMath.AA_TEXT &&
                    ColorMath.contrast(theme.textSecondary, candidate) >= ColorMath.AA_TEXT
                if (readable) return candidate
            }
            return theme.surfaceRaised
        }
    }
}
