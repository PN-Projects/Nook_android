package nook.core.designsystem.component

import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import nook.core.designsystem.theme.Nook

/**
 * What the "Cover and lock now" tab does and says (FR-MEDIA-16); provided once by the app root. [panic], when given,
 * is the quick gesture of the panic lock (FR-SEC-6, ADR-098): pressing and holding the tab locks and leaves at once,
 * announced to TalkBack as [panicLabel].
 */
class CoverAndLock(
    val idleText: String,
    val armedText: String,
    val action: () -> Unit,
    val panicLabel: String? = null,
    val panic: (() -> Unit)? = null,
)

/**
 * The tab for the window being composed. A dialog is a window of its own above the activity's, so every full-screen
 * dialog that can show private media puts [CoverAndLockInWindow] in its content too (security review M5); null outside
 * the unlocked app.
 */
val LocalCoverAndLock = staticCompositionLocalOf<CoverAndLock?> { null }

/** The tab over a whole dialog window, when the app provides one. */
@Composable
fun CoverAndLockInWindow() {
    val cover = LocalCoverAndLock.current ?: return
    Box(Modifier.fillMaxSize()) { CoverAndLockTab(cover) }
}

/**
 * "Cover and lock now" (FR-MEDIA-16), over every unlocked screen: a small tab on the edge. The first tap opens it,
 * the second covers the camera and microphone of a running call and locks Nook at once, so it is two taps from
 * anywhere and one stray touch never locks by itself. The open tab folds back after a few seconds. Pressing and
 * holding it, armed or not, runs the panic lock when the app provides one (ADR-098): a deliberate gesture, so it
 * needs no second step.
 */
@Composable
fun BoxScope.CoverAndLockTab(cover: CoverAndLock) {
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(armed) {
        if (armed) {
            delay(FOLD_AFTER_MILLIS)
            armed = false
        }
    }
    val shape = RoundedCornerShape(topStart = CORNER, bottomStart = CORNER)
    val haptics = LocalHapticFeedback.current
    Box(
        Modifier
            .align(Alignment.CenterEnd)
            .safeDrawingPadding()
            .sizeIn(minWidth = TOUCH, minHeight = TOUCH)
            .background(if (armed) Nook.colors.danger else Nook.colors.surface.copy(alpha = IDLE_ALPHA), shape)
            .combinedClickable(
                role = Role.Button,
                onLongClickLabel = cover.panicLabel,
                onLongClick = cover.panic?.let { panic ->
                    {
                        armed = false
                        haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                        panic()
                    }
                },
            ) {
                if (armed) {
                    armed = false
                    cover.action()
                } else {
                    armed = true
                }
            }
            .padding(horizontal = Nook.spacing.xs, vertical = Nook.spacing.sm),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            if (armed) cover.armedText else cover.idleText,
            style = Nook.type.caption,
            color = if (armed) Nook.colors.background else Nook.colors.textSecondary,
        )
    }
}

private const val FOLD_AFTER_MILLIS = 4_000L
private const val IDLE_ALPHA = 0.85f
private val CORNER = 12.dp

/** The minimum touch target (UX_SPEC.md accessibility: 48 dp). */
private val TOUCH = 48.dp
