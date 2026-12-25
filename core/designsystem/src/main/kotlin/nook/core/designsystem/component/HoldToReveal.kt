package nook.core.designsystem.component

import android.content.Context
import android.os.SystemClock
import android.view.accessibility.AccessibilityManager
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import kotlinx.coroutines.delay
import nook.core.designsystem.R
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.secure.HoldToView
import nook.core.designsystem.theme.Nook

/**
 * Shows [content] only while a finger is held on this area (FR-MEDIA-12, ADR-101); letting go calls [onClosed] once,
 * as does the end of the accessible timed reveal. While covered, [content] is not composed at all, so nothing of the
 * item is decoded or drawn. Fingers are watched without being consumed, so pinch zoom and the player's buttons inside
 * [content] still work while held. With TalkBack or another touch-exploration service on, a "Show for 10 seconds"
 * button is offered (and the same action on the cover), because a held press is not something everyone can do.
 * Nothing here animates, so reduce motion has nothing to change. [coverColor] is the cover's text colour, for the
 * viewer's backdrop. The caller keeps the window secure (ADR-059).
 */
@Composable
fun HoldToReveal(
    onClosed: () -> Unit,
    modifier: Modifier = Modifier,
    coverColor: Color = Nook.colors.onMedia,
    content: @Composable (Modifier) -> Unit,
) {
    var state by remember { mutableStateOf<HoldToView>(HoldToView.Covered) }
    val closed by rememberUpdatedState(onClosed)
    val context = LocalContext.current
    val exploring = remember(context) { touchExploration(context) }
    LaunchedEffect(state) {
        when (val now = state) {
            HoldToView.Closed -> closed()
            is HoldToView.Timed -> {
                delay((now.untilMillis - SystemClock.elapsedRealtime()).coerceAtLeast(0))
                state = state.tick(SystemClock.elapsedRealtime())
            }
            else -> Unit
        }
    }
    val revealLabel = stringResource(R.string.hold_to_view_timed)
    val reveal = { state = state.reveal(SystemClock.elapsedRealtime(), HoldToView.TIMED_MILLIS) }
    Box(
        modifier
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    state = state.press()
                    do {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                    } while (event.changes.any { it.pressed })
                    state = state.release()
                }
            }
            .semantics {
                customActions = listOf(
                    CustomAccessibilityAction(revealLabel) {
                        reveal()
                        true
                    },
                )
            },
        contentAlignment = Alignment.Center,
    ) {
        if (state.visible) {
            content(Modifier.fillMaxSize())
        } else {
            Cover(exploring, revealLabel, coverColor, reveal)
        }
    }
}

@Composable
private fun Cover(exploring: Boolean, revealLabel: String, color: Color, onReveal: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
    ) {
        NookIcon(NookIcons.EyeOff, tint = color)
        Text(
            text = stringResource(R.string.hold_to_view_hint),
            style = Nook.type.body,
            color = color,
            textAlign = TextAlign.Center,
        )
        Text(
            text = stringResource(R.string.hold_to_view_note),
            style = Nook.type.caption,
            color = color,
            textAlign = TextAlign.Center,
        )
        if (exploring) NookCompactButton(text = revealLabel, onClick = onReveal)
    }
}

private fun touchExploration(context: Context): Boolean =
    (context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager)?.isTouchExplorationEnabled
        ?: false
