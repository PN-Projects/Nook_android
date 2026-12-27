package nook.core.designsystem.theme

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import nook.core.assets.R
import nook.core.designsystem.color.ColorMath
import nook.core.designsystem.color.CoupleColors
import nook.core.designsystem.color.MediaInk
import nook.core.designsystem.color.NookColorTokens
import nook.core.designsystem.color.NookThemes

/** Theme-resolved colors as Compose colors. Elevation is expressed by surface tone, not shadows (UX_SPEC 1.3). */
@Immutable
data class NookColors(
    val background: Color,
    val surface: Color,
    val surfaceRaised: Color,
    val hairline: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val success: Color,
    val warning: Color,
    val danger: Color,
    val mine: Color,
    val partner: Color,
    val us: Color,
    val isDark: Boolean,
    /** My chat bubble: tinted towards my accent, text at AA on it (ADR-074 item 4). */
    val bubbleMine: Color = surfaceRaised,
    /** The partner's chat bubble. */
    val bubblePartner: Color = surfaceRaised,
    /** The read ticks on my bubble: the shared colour, at least 3:1 against [bubbleMine]. */
    val bubbleTick: Color = us,
    /** Text and icons on my accent ([mine]): black or white, whichever contrasts more (ADR-085). */
    val onAccent: Color = Color.White,
    /** Text and icons over video, photos and the player: always light, always over [scrim] (ADR-085). */
    val onMedia: Color = MEDIA_LIGHT,
    /** Dims what lies behind sheets, menus and media controls (ADR-085). */
    val scrim: Color = SCRIM,
)

/** Light ink over media, slightly off white so it does not glare in a dark room. */
private val MEDIA_LIGHT = MediaInk.ON_MEDIA.toColor()

/**
 * Black at 60 percent: [MEDIA_LIGHT] text over it reaches AA (4.5:1) even over a white picture (ADR-122: at 56
 * percent it reached only 4.4:1 there; TextContrastTest computes it).
 */
private val SCRIM = Color(red = 0f, green = 0f, blue = 0f, alpha = MediaInk.SCRIM_ALPHA)

/** Bundled fonts only, no downloads (UX_SPEC.md section 1.2). */
object NookFonts {
    val Sans = FontFamily(
        Font(R.font.nook_sans_regular, FontWeight.Normal),
        Font(R.font.nook_sans_medium, FontWeight.Medium),
        Font(R.font.nook_sans_semibold, FontWeight.SemiBold),
    )
    val Serif = FontFamily(
        Font(R.font.nook_serif_light, FontWeight.Light),
        Font(R.font.nook_serif_regular, FontWeight.Normal),
        Font(R.font.nook_serif_semibold, FontWeight.SemiBold),
    )

    /** Handwritten face, used only for sealed letters and text stickers (COUPLE_UI_AND_ASSETS.md section 3.6). */
    val Hand = FontFamily(Font(R.font.nook_hand_medium, FontWeight.Medium))
}

/** Type scale on a 4 dp baseline. Sizes are in sp so system font scaling up to 200 percent applies. */
@Immutable
data class NookTypography(
    val display: TextStyle = TextStyle(
        fontFamily = NookFonts.Serif,
        fontWeight = FontWeight.Light,
        fontSize = 40.sp,
        lineHeight = 48.sp
    ),
    val headline: TextStyle = TextStyle(
        fontFamily = NookFonts.Serif,
        fontWeight = FontWeight.Normal,
        fontSize = 28.sp,
        lineHeight = 36.sp
    ),
    val title: TextStyle = TextStyle(
        fontFamily = NookFonts.Sans,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 28.sp
    ),
    val body: TextStyle = TextStyle(
        fontFamily = NookFonts.Sans,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp
    ),
    val label: TextStyle = TextStyle(
        fontFamily = NookFonts.Sans,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    val caption: TextStyle = TextStyle(
        fontFamily = NookFonts.Sans,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp
    ),
    val letter: TextStyle = TextStyle(
        fontFamily = NookFonts.Hand,
        fontWeight = FontWeight.Medium,
        fontSize = 24.sp,
        lineHeight = 32.sp
    ),
)

/** Corner radii from UX_SPEC.md section 1.3. */
@Immutable
data class NookShapes(
    val card: RoundedCornerShape = RoundedCornerShape(20.dp),
    val input: RoundedCornerShape = RoundedCornerShape(14.dp),
    val pill: RoundedCornerShape = RoundedCornerShape(percent = 50),
)

/** 4 dp spacing grid and the 48 dp minimum touch target (UX_SPEC.md section 5). */
@Immutable
data class NookSpacing(
    val xxs: Dp = 4.dp,
    val xs: Dp = 8.dp,
    val sm: Dp = 12.dp,
    val md: Dp = 16.dp,
    val lg: Dp = 24.dp,
    val xl: Dp = 32.dp,
    val xxl: Dp = 48.dp,
    val minTouchTarget: Dp = 48.dp,
)

/** Motion specs from UX_SPEC.md section 1.3. [reduceMotion] disables flourishes everywhere. */
@Immutable
data class NookMotion(
    val reduceMotion: Boolean = false,
    val shortMillis: Int = 180,
    val mediumMillis: Int = 220,
    val longMillis: Int = 260,
    val reactionMinMillis: Int = 1_200,
    val reactionMaxMillis: Int = 2_000,
    val easeOut: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f),
) {
    /** [millis], or 0 when motion is reduced: a transition then cuts instead of moving (ADR-122). */
    fun duration(millis: Int): Int = if (reduceMotion) 0 else millis
}

private val LocalNookColors = staticCompositionLocalOf<NookColors> { error("NookTheme not applied") }
private val LocalNookTypography = staticCompositionLocalOf { NookTypography() }
private val LocalNookShapes = staticCompositionLocalOf { NookShapes() }
private val LocalNookSpacing = staticCompositionLocalOf { NookSpacing() }
private val LocalNookMotion = staticCompositionLocalOf { NookMotion() }

/** Accessors for the active theme: `Nook.colors.surface`, `Nook.type.body`, and so on. */
object Nook {
    val colors: NookColors
        @Composable @ReadOnlyComposable
        get() = LocalNookColors.current
    val type: NookTypography
        @Composable @ReadOnlyComposable
        get() = LocalNookTypography.current
    val shapes: NookShapes
        @Composable @ReadOnlyComposable
        get() = LocalNookShapes.current
    val spacing: NookSpacing
        @Composable @ReadOnlyComposable
        get() = LocalNookSpacing.current
    val motion: NookMotion
        @Composable @ReadOnlyComposable
        get() = LocalNookMotion.current
}

/**
 * Root theme. Material 3 is only the base layer (component internals); every visible color, shape and type style
 * comes from the Nook tokens so nothing reads as a Material default.
 */
@Composable
fun NookTheme(
    tokens: NookColorTokens = NookThemes.EmberNight,
    myAccent: Int = tokens.defaultMyAccent,
    partnerAccent: Int = tokens.defaultPartnerAccent,
    reduceMotion: Boolean = false,
    content: @Composable () -> Unit,
) {
    val couple = CoupleColors.resolve(tokens, myAccent, partnerAccent)
    val colors = NookColors(
        background = tokens.background.toColor(),
        surface = tokens.surface.toColor(),
        surfaceRaised = tokens.surfaceRaised.toColor(),
        hairline = tokens.hairline.toColor(),
        textPrimary = tokens.textPrimary.toColor(),
        textSecondary = tokens.textSecondary.toColor(),
        // ADR-122: status colours carry text too (a danger row, a warning caption), so they are drawn at 4.5:1 on
        // every surface.
        success = tokens.readable(tokens.success).toColor(),
        warning = tokens.readable(tokens.warning).toColor(),
        danger = tokens.readable(tokens.danger).toColor(),
        mine = couple.mine.toColor(),
        partner = couple.partner.toColor(),
        us = couple.us.toColor(),
        isDark = tokens.isDark,
        bubbleMine = couple.bubbleMine.toColor(),
        bubblePartner = tokens.surfaceRaised.toColor(),
        bubbleTick = couple.bubbleTick.toColor(),
        onAccent = onColor(couple.mine).toColor(),
    )
    CompositionLocalProvider(
        LocalNookColors provides colors,
        LocalNookMotion provides NookMotion(reduceMotion = reduceMotion),
    ) {
        MaterialTheme(
            colorScheme = materialColors(colors, tokens),
            typography = materialTypography(),
            content = content,
        )
    }
}

/**
 * Every Material color role from the Nook tokens (ADR-085), so no Material component (menus, dialogs, switches,
 * progress) falls back to Material's baseline palette. Elevation is surface tone, never a tint.
 */
private fun materialColors(colors: NookColors, tokens: NookColorTokens): ColorScheme {
    val base = if (tokens.isDark) darkColorScheme() else lightColorScheme()
    return base.copy(
        primary = colors.mine,
        onPrimary = colors.onAccent,
        primaryContainer = colors.surfaceRaised,
        onPrimaryContainer = colors.textPrimary,
        secondary = colors.partner,
        onSecondary = onColor(colors.partner.toArgb() and RGB_MASK).toColor(),
        secondaryContainer = colors.surfaceRaised,
        onSecondaryContainer = colors.textPrimary,
        tertiary = colors.us,
        background = colors.background,
        onBackground = colors.textPrimary,
        surface = colors.surface,
        onSurface = colors.textPrimary,
        surfaceVariant = colors.surfaceRaised,
        onSurfaceVariant = colors.textSecondary,
        surfaceTint = Color.Transparent,
        surfaceBright = colors.surfaceRaised,
        surfaceDim = colors.background,
        surfaceContainerLowest = colors.background,
        surfaceContainerLow = colors.surface,
        surfaceContainer = colors.surface,
        surfaceContainerHigh = colors.surfaceRaised,
        surfaceContainerHighest = colors.surfaceRaised,
        inverseSurface = colors.textPrimary,
        inverseOnSurface = colors.background,
        inversePrimary = colors.us,
        outline = colors.hairline,
        outlineVariant = colors.hairline,
        error = colors.danger,
        onError = onColor(tokens.readable(tokens.danger)).toColor(),
        errorContainer = colors.surfaceRaised,
        onErrorContainer = colors.textPrimary,
        scrim = colors.scrim,
    )
}

/** Material's type roles mapped onto the Nook scale, so Material components never draw in Roboto (ADR-085). */
private fun materialTypography(type: NookTypography = NookTypography()): Typography = Typography(
    displayLarge = type.display,
    displayMedium = type.display,
    displaySmall = type.headline,
    headlineLarge = type.headline,
    headlineMedium = type.headline,
    headlineSmall = type.title,
    titleLarge = type.title,
    titleMedium = type.label.copy(fontSize = type.body.fontSize, lineHeight = type.body.lineHeight),
    titleSmall = type.label,
    bodyLarge = type.body,
    bodyMedium = type.body,
    bodySmall = type.caption,
    labelLarge = type.label,
    labelMedium = type.caption.copy(fontWeight = type.label.fontWeight),
    labelSmall = type.caption,
)

/** Black or white ink for text on [background], whichever contrasts more (badges, avatars, accent fills). */
fun inkOn(background: Color): Color = onColor(background.toArgb() and RGB_MASK).toColor()

/** Black or white ink, whichever contrasts more with [background] (packed 0xRRGGBB). */
private fun onColor(background: Int): Int = ColorMath.inkFor(background)

private const val RGB_MASK = 0xFFFFFF

/** Packed 0xRRGGBB to an opaque Compose color. */
fun Int.toColor(): Color = Color(0xFF000000.toInt() or this)
