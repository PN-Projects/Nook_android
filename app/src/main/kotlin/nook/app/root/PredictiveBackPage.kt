package nook.app.root

import androidx.activity.BackEventCompat
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.unit.dp
import nook.core.designsystem.component.PredictiveBackPreview
import nook.core.designsystem.theme.Nook

/**
 * A page that previews going back (ADR-122). While [enabled], a back gesture on Android 14 and later shrinks the page
 * and rounds its corners as the finger moves ([PredictiveBackPreview]); releasing commits [onBack], cancelling springs
 * the page back. On earlier versions, and with three-button navigation, Back simply calls [onBack]. With reduced
 * motion the page does not move at all. The preview is drawn in the graphics layer only: nothing recomposes per
 * frame, and nothing under the page is composed (no hidden screen does work or marks messages read).
 *
 * A page's own back handlers registered inside [content] still come first, as with `BackHandler`.
 */
@Composable
internal fun NookPredictiveBackPage(
    enabled: Boolean,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    var progress by remember { mutableFloatStateOf(0f) }
    var fromLeft by remember { mutableStateOf(true) }
    val latestOnBack by rememberUpdatedState(onBack)
    PredictiveBackHandler(enabled = enabled) { events ->
        try {
            events.collect { event ->
                progress = event.progress
                fromLeft = event.swipeEdge == BackEventCompat.EDGE_LEFT
            }
            latestOnBack()
        } finally {
            // Committed or cancelled, the next page starts at rest.
            progress = 0f
        }
    }
    val still = Nook.motion.reduceMotion
    Box(modifier.fillMaxSize().background(Nook.colors.surfaceRaised)) {
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    // At rest (p = 0) every value is the identity: scale 1, no shift, no clip.
                    val p = if (still) 0f else progress
                    val scale = PredictiveBackPreview.scale(p)
                    scaleX = scale
                    scaleY = scale
                    translationX = PredictiveBackPreview.shift(p, fromLeft) * size.width
                    shape = RoundedCornerShape(CORNER * PredictiveBackPreview.corner(p))
                    clip = p > 0f
                },
        ) { content() }
    }
}

private val CORNER = 28.dp
