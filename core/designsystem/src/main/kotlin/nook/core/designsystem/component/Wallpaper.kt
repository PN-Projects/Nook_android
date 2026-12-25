package nook.core.designsystem.component

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import nook.core.designsystem.theme.Nook

/**
 * The conversation's wallpaper (ADR-085): the background tone with a faint doodle of small line drawings (hearts,
 * stars, the couple's two circles, a moon, a letter), as messengers draw behind a chat. It is drawn in code: no image
 * asset, nothing downloaded.
 *
 * Cost: one tile (about 180 dp square) is drawn once into a bitmap when the size or theme changes, then repeated by a
 * shader, so each frame is one rectangle fill whatever the list does. The ink is the primary text colour at 4 to 6
 * percent: it never competes with bubbles, and text contrast is measured against the bubbles, not this.
 */
@Composable
fun Modifier.nookWallpaper(): Modifier {
    val background = Nook.colors.background
    val ink = Nook.colors.textPrimary.copy(alpha = if (Nook.colors.isDark) DARK_INK else LIGHT_INK)
    return drawWithCache {
        val side = TILE.toPx()
        val bitmap = ImageBitmap(side.toInt().coerceAtLeast(1), side.toInt().coerceAtLeast(1))
        CanvasDrawScope().draw(this, LayoutDirection.Ltr, Canvas(bitmap), Size(side, side)) {
            val unit = side / UNITS
            val stroke = Stroke(width = STROKE.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            DOODLES.forEach { doodle ->
                translate(doodle.x * unit, doodle.y * unit) {
                    rotate(doodle.degrees, pivot = Offset.Zero) {
                        scale(doodle.scale * unit / GLYPH, pivot = Offset.Zero) {
                            drawPath(doodle.path, ink, style = stroke)
                        }
                    }
                }
            }
        }
        val brush = ShaderBrush(ImageShader(bitmap, TileMode.Repeated, TileMode.Repeated))
        onDrawBehind {
            drawRect(background)
            drawRect(brush)
        }
    }
}

/** One glyph of the tile, placed in tile units (the tile is [UNITS] wide) and drawn from a 24-unit path. */
private class Doodle(val path: Path, val x: Float, val y: Float, val scale: Float, val degrees: Float)

private fun glyph(data: String): Path = PathParser().parsePathString(data).toPath()

private val HEART = glyph("M12 20s-7-4.4-7-10a4 4 0 0 1 7-2.6A4 4 0 0 1 19 10c0 5.6-7 10-7 10z")
private val STAR = glyph("M12 3l2.6 5.6 6 .7-4.5 4.1 1.2 6L12 16.4 6.7 19.4l1.2-6L3.4 9.3l6-.7z")
private val CIRCLES = glyph("M9 6a6 6 0 1 0 0 12a6 6 0 1 0 0-12zM15 6a6 6 0 1 0 0 12a6 6 0 1 0 0-12z")
private val MOON = glyph("M15 4a8 8 0 1 0 5 13.5A7 7 0 0 1 15 4z")
private val LETTER = glyph("M4 7h16v11H4zM4 7l8 6 8-6")
private val SPARKLE = glyph("M12 4v16M4 12h16M7 7l10 10M17 7L7 17")
private val NOTE = glyph(
    "M9 17V6l9-2v11M9 17a2.5 2.5 0 1 1-5 0a2.5 2.5 0 1 1 5 0M18 15a2.5 2.5 0 1 1-5 0a2.5 2.5 0 1 1 5 0",
)

/** A hand-placed arrangement so the repeat does not read as a grid; every glyph stays inside its tile. */
private val DOODLES = listOf(
    Doodle(HEART, 4f, 6f, 9f, -12f),
    Doodle(STAR, 40f, 2f, 7f, 10f),
    Doodle(CIRCLES, 70f, 10f, 10f, -6f),
    Doodle(MOON, 18f, 34f, 8f, 18f),
    Doodle(LETTER, 52f, 30f, 9f, -8f),
    Doodle(SPARKLE, 84f, 40f, 5f, 0f),
    Doodle(NOTE, 6f, 64f, 8f, 6f),
    Doodle(HEART, 40f, 60f, 6f, 14f),
    Doodle(STAR, 66f, 70f, 6f, -14f),
    Doodle(CIRCLES, 24f, 84f, 7f, 8f),
    Doodle(SPARKLE, 56f, 88f, 4f, 0f),
    Doodle(MOON, 82f, 84f, 6f, -20f),
)

private val TILE = 180.dp
private val STROKE = 1.3.dp
private const val UNITS = 100f
private const val GLYPH = 24f
private const val DARK_INK = 0.045f
private const val LIGHT_INK = 0.06f
