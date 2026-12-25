package nook.feature.planner.countdown

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import kotlin.math.cos
import kotlin.math.sin

/**
 * The countdown ring (COUPLE_UI_AND_ASSETS.md section 3, "Countdown ring"): a circular track, the part of the day
 * that has gone drawn in the couple's blended gradient (my accent through the shared colour to my partner's), and a
 * small heart riding the end of the arc. [content] sits in the centre (the days, in serif display type).
 *
 * The arc eases to its value over the long motion duration, and grows from empty the first time it is shown. With
 * reduce motion on (the theme's flag, or the system's animator scale at 0) it is drawn at its value at once, and the
 * heart does not travel. Decorative: the caller gives the words TalkBack reads.
 */
@Composable
fun CountdownRing(
    progress: Float,
    modifier: Modifier = Modifier,
    size: Dp = RING_SIZE,
    stroke: Dp = RING_STROKE,
    content: @Composable BoxScope.() -> Unit = {},
) {
    val reduceMotion = rememberReduceMotion()
    val target = progress.coerceIn(0f, 1f)
    val shown = remember { Animatable(if (reduceMotion) target else 0f) }
    val millis = Nook.motion.longMillis * GROW_FACTOR
    val easing = Nook.motion.easeOut
    LaunchedEffect(target, reduceMotion) {
        if (reduceMotion) shown.snapTo(target) else shown.animateTo(target, tween(millis, easing = easing))
    }
    val colors = Nook.colors
    val gradient = remember(colors) { Brush.sweepGradient(listOf(colors.mine, colors.us, colors.partner, colors.mine)) }
    val heart = rememberVectorPainter(NookIcons.Heart)
    Box(modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val width = stroke.toPx()
            val inset = width / 2
            val arc = Size(this.size.width - width, this.size.height - width)
            val topLeft = Offset(inset, inset)
            drawArc(colors.surfaceRaised, 0f, FULL_TURN, false, topLeft, arc, style = Stroke(width))
            val sweep = FULL_TURN * shown.value
            // The sweep gradient starts at 3 o'clock; the arc starts at 12, so the gradient turns with it.
            rotate(START_ANGLE) {
                drawArc(gradient, 0f, sweep, false, topLeft, arc, style = Stroke(width, cap = StrokeCap.Round))
            }
            val radius = arc.width / 2
            val angle = Math.toRadians((START_ANGLE + sweep).toDouble())
            val heartSize = width * HEART_SCALE
            val centre = Offset(
                x = this.size.width / 2 + radius * cos(angle).toFloat(),
                y = this.size.height / 2 + radius * sin(angle).toFloat(),
            )
            translate(centre.x - heartSize / 2, centre.y - heartSize / 2) {
                with(heart) { draw(Size(heartSize, heartSize), colorFilter = ColorFilter.tint(colors.textPrimary)) }
            }
        }
        content()
    }
}

/** Reduce motion: the theme's flag, or the system's "remove animations" (animator duration scale 0). */
@Composable
fun rememberReduceMotion(): Boolean {
    val themed = Nook.motion.reduceMotion
    val context = LocalContext.current
    val system = remember(context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    return themed || system
}

private val RING_SIZE = 96.dp
private val RING_STROKE = 8.dp
private const val FULL_TURN = 360f
private const val START_ANGLE = -90f
private const val HEART_SCALE = 1.6f
private const val GROW_FACTOR = 3
