package nook.feature.sealed

import android.content.Context
import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import nook.core.designsystem.theme.Nook

/**
 * The sealed envelope (COUPLE_UI_AND_ASSETS.md section 2): a card-coloured envelope whose flap carries the couple's
 * blended accent and a wax seal in the partner's accent. [open] runs from 0 (sealed) to 1 (flap folded up, seal
 * broken). Drawn on the phone from design tokens: no image file, nothing downloaded. Decorative: the text beside it
 * says what it is.
 */
@Composable
internal fun Envelope(open: Float, modifier: Modifier = Modifier, width: Dp = ENVELOPE_WIDTH) {
    val body = Nook.colors.surfaceRaised
    val edge = Nook.colors.hairline
    val flap = Nook.colors.us
    val seal = Nook.colors.partner
    // Room above the body for the flap as it folds up.
    Canvas(modifier.size(width, width * (BODY_RATIO + FLAP_ROOM))) {
        val w = size.width
        val top = w * FLAP_ROOM
        val h = w * BODY_RATIO
        val stroke = Stroke(width = 1.dp.toPx())
        val corner = CornerRadius(w * CORNER)
        val bodySize = Size(w, h)
        drawRoundRect(body, topLeft = Offset(0f, top), size = bodySize, cornerRadius = corner)
        drawRoundRect(edge, topLeft = Offset(0f, top), size = bodySize, cornerRadius = corner, style = stroke)
        val folds = Path().apply {
            moveTo(0f, top + h)
            lineTo(w / 2, top + h * FOLD_DEPTH)
            lineTo(w, top + h)
        }
        drawPath(folds, edge, style = stroke)
        // The flap's tip travels from inside the body (closed) to above it (open).
        val tip = top + h * TIP_DEPTH * (1f - 2f * open.coerceIn(0f, 1f))
        val flapPath = Path().apply {
            moveTo(0f, top)
            lineTo(w, top)
            lineTo(w / 2, tip)
            close()
        }
        drawPath(flapPath, flap.copy(alpha = FLAP_ALPHA))
        if (open < SEAL_BREAKS) drawCircle(seal, radius = w * SEAL_RADIUS, center = Offset(w / 2, tip))
    }
}

/**
 * Reduce motion (UX_SPEC.md section 5): the app's setting, or animations turned off for the whole phone. Read once
 * per composition of the caller.
 */
@Composable
internal fun reduceMotion(): Boolean {
    val context = LocalContext.current
    val app = Nook.motion.reduceMotion
    return remember(app) { app || animatorsOff(context) }
}

private fun animatorsOff(context: Context): Boolean =
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f

private val ENVELOPE_WIDTH = 56.dp
private const val BODY_RATIO = 0.7f
private const val FLAP_ROOM = 0.42f
private const val FOLD_DEPTH = 0.5f
private const val TIP_DEPTH = 0.58f
private const val CORNER = 0.08f
private const val FLAP_ALPHA = 0.9f
private const val SEAL_RADIUS = 0.09f
private const val SEAL_BREAKS = 0.35f
