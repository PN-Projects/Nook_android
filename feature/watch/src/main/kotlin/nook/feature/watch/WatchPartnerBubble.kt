package nook.feature.watch

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import nook.core.designsystem.theme.Nook
import kotlin.math.roundToInt

/**
 * The partner's live video as a round bubble over the film (ADR-113, UX_SPEC.md 3.5). It starts in the top end corner,
 * follows a drag, and settles against the nearer side when let go; dragged more than half off the screen it hides
 * ([onHide]; the controls offer it back). A double tap makes it bigger or smaller. TalkBack gets the same as actions.
 * [interactive] is false while the player is locked, which ignores everything but its own unlock. Shown only when
 * [PartnerBubbleRules.shown] says so; [video] is the call's renderer, provided by the app.
 */
@Composable
internal fun PartnerBubble(interactive: Boolean, onHide: () -> Unit, video: @Composable (Modifier) -> Unit) {
    val reduce = reducedMotion()
    var large by rememberSaveable { mutableStateOf(false) }
    val diameter by animateDpAsState(
        targetValue = if (large) LARGE else SMALL,
        animationSpec = if (reduce) snap() else tween(RESIZE_MILLIS),
        label = "bubble",
    )
    val hide by rememberUpdatedState(onHide)
    BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(Nook.spacing.md)) {
        val density = LocalDensity.current
        val bubblePx = with(density) { diameter.toPx() }
        val maxX = (with(density) { maxWidth.toPx() } - bubblePx).coerceAtLeast(0f)
        val maxY = (with(density) { maxHeight.toPx() } - bubblePx).coerceAtLeast(0f)
        val top = with(density) { TOP_GAP.toPx() }.coerceAtMost(maxY)
        val offset = remember { Animatable(Offset(maxX, top), Offset.VectorConverter) }
        val scope = rememberCoroutineScope()
        // A new size or screen keeps the bubble on screen, against the side it sat on.
        LaunchedEffect(maxX, maxY) {
            val side = if (offset.value.x > maxX / 2) maxX else 0f
            offset.snapTo(Offset(side, offset.value.y.coerceIn(0f, maxY)))
        }
        val settle: (Offset) -> Unit = { target ->
            scope.launch { if (reduce) offset.snapTo(target) else offset.animateTo(target, tween(SETTLE_MILLIS)) }
        }
        val label = stringResource(R.string.watch_bubble_label)
        val resize = stringResource(if (large) R.string.watch_bubble_smaller else R.string.watch_bubble_bigger)
        val hideLabel = stringResource(R.string.watch_bubble_hide)
        Box(
            Modifier
                .offset { IntOffset(offset.value.x.roundToInt(), offset.value.y.roundToInt()) }
                .size(diameter)
                .clip(CircleShape)
                .background(Nook.colors.surfaceRaised)
                .border(BORDER, Nook.colors.partner, CircleShape)
                .semantics {
                    contentDescription = label
                    if (interactive) {
                        customActions = listOf(
                            CustomAccessibilityAction(resize) {
                                large = !large
                                true
                            },
                            CustomAccessibilityAction(hideLabel) {
                                hide()
                                true
                            },
                        )
                    }
                }
                .pointerInput(interactive) {
                    if (interactive) detectTapGestures(onDoubleTap = { large = !large })
                }
                .pointerInput(interactive, maxX, maxY, bubblePx) {
                    if (!interactive) return@pointerInput
                    detectDragGestures(
                        onDragEnd = {
                            val x = offset.value.x
                            val gone = x < -bubblePx / 2 || x > maxX + bubblePx / 2
                            val side = if (x > maxX / 2) maxX else 0f
                            if (gone) {
                                // Back against the side it left, for when the person shows it again.
                                scope.launch { offset.snapTo(Offset(side, offset.value.y.coerceIn(0f, maxY))) }
                                hide()
                            } else {
                                settle(Offset(side, offset.value.y.coerceIn(0f, maxY)))
                            }
                        },
                        onDragCancel = {
                            val side = if (offset.value.x > maxX / 2) maxX else 0f
                            settle(Offset(side, offset.value.y.coerceIn(0f, maxY)))
                        },
                    ) { change, drag ->
                        change.consume()
                        val next = offset.value + drag
                        // Sideways it may leave the screen (to hide it); up and down it stays on screen.
                        val bounded = Offset(next.x.coerceIn(-bubblePx, maxX + bubblePx), next.y.coerceIn(0f, maxY))
                        scope.launch { offset.snapTo(bounded) }
                    }
                },
        ) {
            video(Modifier.fillMaxSize())
        }
    }
}

private val SMALL = 112.dp
private val LARGE = 196.dp
private val TOP_GAP = 64.dp
private val BORDER = 2.dp
private const val RESIZE_MILLIS = 220
private const val SETTLE_MILLIS = 240
