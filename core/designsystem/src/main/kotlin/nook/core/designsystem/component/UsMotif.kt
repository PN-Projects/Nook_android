package nook.core.designsystem.component

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import nook.core.designsystem.theme.Nook

/**
 * The "Us" motif (COUPLE_UI_AND_ASSETS.md section 1.1): two overlapping circles, each in one partner's accent, with
 * the lens where they meet filled in the blended shared color. [closeness] is 0 when apart (circles separated by a
 * dotted line) and 1 when together (circles overlap). Changes animate unless reduce-motion is on.
 *
 * Drawing cost is constant: two circles, one path intersection, at most one dashed line.
 */
@Composable
fun UsMotif(
    closeness: Float,
    contentDescription: String,
    modifier: Modifier = Modifier,
    size: Dp = 96.dp,
    mine: Color = Nook.colors.mine,
    partner: Color = Nook.colors.partner,
    us: Color = Nook.colors.us,
) {
    val motion = Nook.motion
    val target = closeness.coerceIn(0f, 1f)
    val animated by animateFloatAsState(
        targetValue = target,
        animationSpec = tween(
            durationMillis = if (motion.reduceMotion) 0 else motion.longMillis * SLIDE_DURATION_FACTOR,
            easing = motion.easeOut,
        ),
        label = "usCloseness",
    )
    val hairline = Nook.colors.hairline
    val canvasModifier = modifier
        .size(size * ASPECT_RATIO, size)
        .semantics { this.contentDescription = contentDescription }
    Canvas(modifier = canvasModifier) {
        val radius = this.size.height * RADIUS_FRACTION
        val centerY = this.size.height / 2f
        // Fully apart the centers sit APART_SEPARATION radii apart; together, TOGETHER_SEPARATION radii (a lens).
        val separation = radius * (APART_SEPARATION - (APART_SEPARATION - TOGETHER_SEPARATION) * animated)
        val leftCenter = Offset(this.size.width / 2f - separation / 2f, centerY)
        val rightCenter = Offset(this.size.width / 2f + separation / 2f, centerY)
        val stroke = Stroke(width = radius * STROKE_FRACTION, cap = StrokeCap.Round)

        drawCircle(color = mine.copy(alpha = FILL_ALPHA), radius = radius, center = leftCenter)
        drawCircle(color = partner.copy(alpha = FILL_ALPHA), radius = radius, center = rightCenter)
        drawCircle(color = mine, radius = radius, center = leftCenter, style = stroke)
        drawCircle(color = partner, radius = radius, center = rightCenter, style = stroke)

        if (separation < radius * 2f) {
            val left = Path().apply { addOval(Rect(leftCenter, radius)) }
            val right = Path().apply { addOval(Rect(rightCenter, radius)) }
            val lens = Path().apply { op(left, right, PathOperation.Intersect) }
            drawPath(lens, color = us.copy(alpha = LENS_ALPHA))
        } else {
            drawLine(
                color = hairline,
                start = Offset(leftCenter.x + radius * CONNECTOR_INSET, centerY),
                end = Offset(rightCenter.x - radius * CONNECTOR_INSET, centerY),
                strokeWidth = radius * CONNECTOR_WIDTH,
                cap = StrokeCap.Round,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(radius * DOT_LENGTH, radius * DOT_GAP)),
            )
        }
    }
}

private const val ASPECT_RATIO = 1.6f
private const val RADIUS_FRACTION = 0.36f
private const val APART_SEPARATION = 3.2f
private const val TOGETHER_SEPARATION = 1.1f
private const val STROKE_FRACTION = 0.08f
private const val FILL_ALPHA = 0.22f
private const val LENS_ALPHA = 0.85f
private const val CONNECTOR_INSET = 1.15f
private const val CONNECTOR_WIDTH = 0.06f
private const val DOT_LENGTH = 0.05f
private const val DOT_GAP = 0.2f
private const val SLIDE_DURATION_FACTOR = 3
