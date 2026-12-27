package nook.feature.call.ringlight

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.provider.Settings
import android.view.WindowManager
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.theme.Nook
import nook.core.rtc.webrtc.CallVideo
import nook.feature.call.mode.CallModeState

/**
 * The ring light as the call screen draws it: whether its control shows ([offered]), whether the person turned it on
 * ([on]) and whether it lights now ([lit]); [onToggle] turns it on or off for this call.
 */
@Stable
class RingLightControl(val offered: Boolean, val on: Boolean, val lit: Boolean, val onToggle: () -> Unit)

/**
 * The ring light (ADR-123) for one call: off at the start of every call ([callKey] changes per call), metering the
 * camera only while [RingLightPolicy.meters] allows, offered in a dim scene, and brightening the window while lit.
 */
@Composable
fun rememberRingLight(video: CallVideo, mode: CallModeState, selfVideo: Boolean, callKey: Long?): RingLightControl {
    var on by rememberSaveable(callKey) { mutableStateOf(false) }
    var dim by remember(callKey) { mutableStateOf(false) }
    val scene by video.localScene.collectAsStateWithLifecycle()
    // Every reading counts once, including repeats of the same value (each carries its own time).
    LaunchedEffect(video, callKey) {
        val readings = DimScene()
        video.localScene.collect { dim = readings.onScene(it) }
    }
    val inputs = RingLightInputs(mode, selfVideo, onScreen = true, scene = scene)
    val meters = RingLightPolicy.meters(inputs)
    DisposableEffect(video, meters) {
        video.meterLocalScene(meters)
        onDispose { video.meterLocalScene(false) }
    }
    val lit = RingLightPolicy.lit(inputs, on)
    if (lit) BrightWindow()
    return RingLightControl(
        offered = RingLightPolicy.offered(inputs, dim, on),
        on = on,
        lit = lit,
        onToggle = { on = !on },
    )
}

/**
 * A soft white frame over the call (ADR-123): a wide glow along the screen's edges, fading in unless reduce motion is
 * on (then it appears at once, CLAUDE.md UI rules). Takes no touches.
 */
@Composable
fun RingLightGlow(lit: Boolean, modifier: Modifier = Modifier) {
    val reduceMotion = reducedMotion()
    val alpha by animateFloatAsState(
        targetValue = if (lit) GLOW_ALPHA else 0f,
        animationSpec = tween(if (reduceMotion) 0 else FADE_MILLIS),
        label = "ringLight",
    )
    if (alpha <= 0f) return
    val light = Nook.colors.onMedia
    Box(modifier.fillMaxSize().drawBehind { drawGlow(light.copy(alpha = alpha), GLOW_WIDTH.toPx()) })
}

/** The white ring around this phone's own picture while the ring light is lit, in [light] and the tile's [shape]. */
fun Modifier.ringLightRing(lit: Boolean, light: Color, shape: Shape): Modifier =
    if (lit) border(RING_WIDTH, light, shape) else this

private fun DrawScope.drawGlow(light: Color, width: Float) {
    val clear = light.copy(alpha = 0f)
    val w = size.width
    val h = size.height
    drawRect(Brush.verticalGradient(listOf(light, clear), 0f, width), Offset.Zero, Size(w, width))
    drawRect(Brush.verticalGradient(listOf(clear, light), h - width, h), Offset(0f, h - width), Size(w, width))
    drawRect(Brush.horizontalGradient(listOf(light, clear), 0f, width), Offset.Zero, Size(width, h))
    drawRect(Brush.horizontalGradient(listOf(clear, light), w - width, w), Offset(w - width, 0f), Size(width, h))
}

/** Reduce motion from the theme, or the system's animator scale turned off. */
@Composable
private fun reducedMotion(): Boolean {
    val context = LocalContext.current
    val systemOff = remember(context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    return Nook.motion.reduceMotion || systemOff
}

/** Turns this window's brightness fully up while composed, and back to what it was afterwards. */
@Composable
private fun BrightWindow() {
    val activity = LocalContext.current.findActivity()
    DisposableEffect(activity) {
        val window = activity?.window
        val before = window?.attributes?.screenBrightness
        window?.let { it.attributes = it.attributes.apply { screenBrightness = FULL_BRIGHTNESS } }
        onDispose {
            window?.let {
                it.attributes = it.attributes.apply {
                    screenBrightness = before ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private const val FULL_BRIGHTNESS = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_FULL
private const val GLOW_ALPHA = 0.9f
private const val FADE_MILLIS = 400
private val GLOW_WIDTH = 36.dp
private val RING_WIDTH = 6.dp
