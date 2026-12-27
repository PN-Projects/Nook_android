package nook.feature.watch

import android.content.Context
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.component.NookLineField
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.designsystem.theme.inkOn
import nook.core.protocol.overlay.OverlayText
import nook.core.rtc.overlay.TextSend

/**
 * The lines over the film (ADR-113, UX_SPEC.md 3.5): pills stacked near the lower third, mine with my accent dot and
 * the partner's with theirs, each for six seconds. They take no touches. With reduce motion on they appear and leave
 * in place; otherwise they fade. The partner's newest line is spoken politely, at most every two seconds.
 */
@Composable
internal fun OnScreenTextLayer(board: TextBoard, modifier: Modifier = Modifier) {
    val reduce = reducedMotion()
    BoxWithConstraints(modifier.fillMaxSize()) {
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = maxHeight * LOWER_THIRD)
                .padding(horizontal = Nook.spacing.lg),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
        ) {
            board.items.forEach { item -> key(item.id) { TextPill(item, reduce) } }
        }
        board.announcement?.let { spoken ->
            val said = stringResource(R.string.watch_text_from_partner, spoken.text)
            Box(
                Modifier
                    .align(Alignment.TopCenter)
                    .size(1.dp)
                    .semantics {
                        liveRegion = LiveRegionMode.Polite
                        contentDescription = said
                    },
            )
        }
    }
}

@Composable
private fun TextPill(item: ShownText, reduce: Boolean) {
    val alpha = remember(item.id) { Animatable(if (reduce) 1f else 0f) }
    LaunchedEffect(item.id, reduce) {
        if (reduce) {
            alpha.snapTo(1f)
            return@LaunchedEffect
        }
        alpha.animateTo(1f, tween(FADE_MILLIS))
        val left = item.untilMillis - uiNowMillis() - FADE_MILLIS
        if (left > 0) delay(left)
        alpha.animateTo(0f, tween(FADE_MILLIS))
    }
    val accent = if (item.mine) Nook.colors.mine else Nook.colors.partner
    val described = stringResource(
        if (item.mine) R.string.watch_text_mine else R.string.watch_text_from_partner,
        item.text,
    )
    Row(
        modifier = Modifier
            .widthIn(max = PILL_MAX_WIDTH)
            // Two lines at the largest font scale fit; anything a partner's text tries to draw beyond is cut off.
            .heightIn(max = PILL_MAX_HEIGHT)
            .graphicsLayer { this.alpha = alpha.value }
            .background(Nook.colors.scrim, Nook.shapes.pill)
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs)
            .clearAndSetSemantics { contentDescription = described },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        Canvas(Modifier.size(DOT)) { drawCircle(accent) }
        Text(
            text = item.text,
            // Stacked marks (bounded by OverlayText, still) never draw over the film or the player's controls.
            modifier = Modifier.clipToBounds(),
            style = Nook.type.body,
            color = Nook.colors.onMedia,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Start,
        )
    }
}

/**
 * The one-line field that slides up over the film (UX_SPEC.md 3.5) with the composer's keyboard privacy
 * ([NookLineField]). At most [OverlayText.MAX_BYTES] bytes can be typed. Send keeps the field open with a calm line
 * when the text cannot go yet; it closes once the text is on both screens. Back closes it.
 */
@Composable
internal fun TextComposer(open: Boolean, onSend: (String, (TextSend) -> Unit) -> Unit, onClose: () -> Unit) {
    val reduce = reducedMotion()
    AnimatedVisibility(
        visible = open,
        enter = if (reduce) EnterTransition.None else slideInVertically { it } + fadeIn(),
        exit = if (reduce) ExitTransition.None else slideOutVertically { it } + fadeOut(),
        modifier = Modifier.fillMaxSize(),
    ) {
        val state = rememberTextFieldState()
        var hint by remember { mutableStateOf<Int?>(null) }
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) { focus.requestFocus() }
        BackHandler(onBack = onClose)
        val send = {
            val typed = state.text.toString()
            onSend(typed) { result ->
                hint = when (result) {
                    TextSend.Sent -> null
                    TextSend.Empty -> null
                    TextSend.Throttled -> R.string.watch_text_wait
                    TextSend.Unavailable -> R.string.watch_text_unavailable
                }
                if (result == TextSend.Sent) {
                    state.clearText()
                    onClose()
                }
            }
        }
        Box(Modifier.fillMaxSize()) {
            Column(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .background(Nook.colors.scrim)
                    .safeDrawingPadding()
                    .imePadding()
                    .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs),
            ) {
                hint?.let {
                    Text(
                        stringResource(it),
                        style = Nook.type.caption,
                        color = Nook.colors.onMedia,
                        modifier = Modifier
                            .padding(bottom = Nook.spacing.xxs)
                            .semantics { liveRegion = LiveRegionMode.Polite },
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    NookIconButton(
                        NookIcons.Close,
                        stringResource(R.string.watch_text_close),
                        onClose,
                        tint = Nook.colors.onMedia,
                    )
                    NookLineField(
                        state = state,
                        label = stringResource(R.string.watch_text_field),
                        fits = { OverlayText.utf8Bytes(it) <= OverlayText.MAX_BYTES },
                        onSend = send,
                        modifier = Modifier
                            .weight(1f)
                            .padding(horizontal = Nook.spacing.xs)
                            .focusRequester(focus),
                    )
                    NookIconButton(
                        NookIcons.Send,
                        stringResource(R.string.watch_text_send),
                        send,
                        tint = inkOn(Nook.colors.us),
                        container = Nook.colors.us,
                    )
                }
            }
        }
    }
}

/** Nook's own reduce-motion setting, or the system's animations turned off. */
@Composable
internal fun reducedMotion(): Boolean {
    val context = LocalContext.current
    val systemOff = remember(context) { animatorScale(context) <= 0f }
    return Nook.motion.reduceMotion || systemOff
}

private fun animatorScale(context: Context): Float =
    Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)

/** The UI's monotonic clock for line lifetimes, in milliseconds. */
internal fun uiNowMillis(): Long = System.nanoTime() / NANOS_PER_MILLI

private const val NANOS_PER_MILLI = 1_000_000L
private const val LOWER_THIRD = 0.28f
private const val FADE_MILLIS = 300
private val PILL_MAX_WIDTH = 480.dp
private val PILL_MAX_HEIGHT = 128.dp
private val DOT = 8.dp
