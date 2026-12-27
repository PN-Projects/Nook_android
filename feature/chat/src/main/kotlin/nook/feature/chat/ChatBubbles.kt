package nook.feature.chat

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.zIndex
import kotlinx.coroutines.launch
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.storage.db.MessageState
import java.text.DateFormat
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Date
import kotlin.math.roundToInt

/**
 * A chat bubble's outline (ADR-074 item 4): a rounded body inset by [tailWidth] on the author's side, smaller corners
 * on that side inside a run, and, on the last bubble of a run, a small curved tail at the bottom corner.
 */
internal class BubbleShape(
    private val mine: Boolean,
    private val tail: Boolean,
    private val runTop: Boolean,
    private val radius: Dp = 18.dp,
    private val joined: Dp = 6.dp,
    private val tailWidth: Dp = TAIL_WIDTH,
) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val r = with(density) { radius.toPx() }
        val j = with(density) { joined.toPx() }
        val t = with(density) { tailWidth.toPx() }
        // The author's side is the end side: right in left-to-right layouts, left in right-to-left ones.
        val right = mine == (layoutDirection == LayoutDirection.Ltr)
        val left = if (right) 0f else t
        val bodyRight = if (right) size.width - t else size.width
        val authorTop = if (runTop) r else j
        val authorBottom = if (tail) 0f else j
        val body = RoundRect(
            left = left,
            top = 0f,
            right = bodyRight,
            bottom = size.height,
            topLeftCornerRadius = CornerRadius(if (right) r else authorTop),
            topRightCornerRadius = CornerRadius(if (right) authorTop else r),
            bottomRightCornerRadius = CornerRadius(if (right) authorBottom else r),
            bottomLeftCornerRadius = CornerRadius(if (right) r else authorBottom),
        )
        val path = Path().apply { addRoundRect(body) }
        if (tail) {
            val h = size.height
            val rise = minOf(h, t * TAIL_RISE)
            if (right) {
                path.moveTo(bodyRight, h - rise)
                path.cubicTo(bodyRight, h - rise * TAIL_BEND, bodyRight + t * TAIL_BEND, h, size.width, h)
                path.lineTo(bodyRight, h)
            } else {
                path.moveTo(t, h - rise)
                path.cubicTo(t, h - rise * TAIL_BEND, t - t * TAIL_BEND, h, 0f, h)
                path.lineTo(t, h)
            }
            path.close()
        }
        return Outline.Generic(path)
    }
}

/**
 * Text with the time and ticks tucked after its last line when they fit there, or on a line of their own when not
 * (ADR-074 item 4). One measure pass: the text first, then the meta beside or under its last line.
 */
@Composable
internal fun TextWithMeta(
    text: @Composable (onLayout: (TextLayoutResult) -> Unit) -> Unit,
    meta: @Composable () -> Unit,
) {
    val last = remember { arrayOfNulls<TextLayoutResult>(1) }
    val gap = with(LocalDensity.current) { META_GAP.roundToPx() }
    Layout(content = {
        text { last[0] = it }
        meta()
    }) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val body = measurables[0].measure(loose)
        val stamp = measurables[1].measure(loose)
        val layout = last[0]
        val lastLine = layout?.let { it.lineCount - 1 }
        val lastWidth = if (layout != null && lastLine != null && lastLine >= 0) {
            (layout.getLineRight(lastLine) - layout.getLineLeft(lastLine)).roundToInt()
        } else {
            body.width
        }
        val inline = lastWidth + gap + stamp.width <= constraints.maxWidth
        val width = if (inline) maxOf(body.width, lastWidth + gap + stamp.width) else maxOf(body.width, stamp.width)
        val height = if (inline) maxOf(body.height, stamp.height) else body.height + stamp.height
        layout(width.coerceIn(constraints.minWidth, constraints.maxWidth), height) {
            body.placeRelative(0, 0)
            stamp.placeRelative(width - stamp.width, height - stamp.height)
        }
    }
}

/**
 * The time, "edited" and, on my messages, the delivery ticks; one TalkBack phrase for all of them, which also speaks
 * the reactions shown in the chip under the bubble ([ReactionChip]). [overMedia]: on a scrim pill in a picture
 * tile's corner, in the on-media ink (ADR-100).
 */
@Composable
internal fun BubbleMeta(item: ChatItem, onBubble: Boolean = true, overMedia: Boolean = false) {
    // Formatted once per message, not on every recomposition.
    val time = remember(item.timeMillis) { DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(item.timeMillis)) }
    val edited = if (item.edited && !item.deleted) stringResource(R.string.chat_edited) else null
    val state = if (item.mine) stringResource(item.state.label()) else null
    val reactions = listOfNotNull(item.myReaction, item.partnerReaction)
    val spoken = listOfNotNull(edited, time, state).joinToString(", ") +
        reactions.joinToString(prefix = if (reactions.isEmpty()) "" else ", ", separator = " ")
    val color = if (overMedia) Nook.colors.onMedia else Nook.colors.textSecondary
    val pill = when {
        overMedia -> Nook.colors.scrim
        onBubble -> null
        else -> Nook.colors.surface
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(META_SPACING),
        modifier = Modifier
            .then(
                if (pill == null) {
                    Modifier
                } else {
                    Modifier
                        .background(pill, Nook.shapes.pill)
                        .padding(horizontal = Nook.spacing.xs, vertical = 2.dp)
                },
            )
            .semantics(mergeDescendants = true) { contentDescription = spoken },
    ) {
        if (edited != null) Text(edited, style = Nook.type.caption, color = color)
        Text(time, style = Nook.type.caption, color = color)
        if (item.mine) Ticks(item.state, overMedia)
    }
}

@Composable
private fun Ticks(state: MessageState, overMedia: Boolean) {
    // Over a picture every tick is in the on-media ink: an accent there has no contrast guarantee (ADR-100). The
    // spoken phrase still tells read from delivered.
    if (overMedia && state != MessageState.Failed) {
        val icon = when (state) {
            MessageState.Queued, MessageState.Sending -> NookIcons.Clock
            MessageState.Sent -> NookIcons.Check
            else -> NookIcons.DoubleCheck
        }
        NookIcon(icon, tint = Nook.colors.onMedia, size = TICK_SIZE)
        return
    }
    val (icon, tint) = when (state) {
        MessageState.Queued, MessageState.Sending -> NookIcons.Clock to Nook.colors.textSecondary
        MessageState.Sent -> NookIcons.Check to Nook.colors.textSecondary
        MessageState.Delivered -> NookIcons.DoubleCheck to Nook.colors.textSecondary
        MessageState.Read -> NookIcons.DoubleCheck to Nook.colors.bubbleTick
        MessageState.Failed -> NookIcons.Alert to Nook.colors.danger
    }
    NookIcon(icon, tint = tint, size = TICK_SIZE)
}

internal fun MessageState.label(): Int = when (this) {
    MessageState.Queued, MessageState.Sending -> R.string.chat_state_waiting
    MessageState.Sent -> R.string.chat_state_sent
    MessageState.Delivered -> R.string.chat_state_delivered
    MessageState.Read -> R.string.chat_state_read
    MessageState.Failed -> R.string.chat_state_failed
}

/** The centred date between days: Today, Yesterday, or the date. */
@Composable
internal fun DatePill(day: LocalDate) {
    val today = LocalDate.now(ZoneId.systemDefault())
    val text = when (day) {
        today -> stringResource(R.string.chat_today)
        today.minusDays(1) -> stringResource(R.string.chat_yesterday)
        else -> day.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM))
    }
    Box(Modifier.fillMaxWidth().padding(vertical = Nook.spacing.xs), contentAlignment = Alignment.Center) {
        Text(
            text,
            style = Nook.type.label,
            color = Nook.colors.textSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .background(Nook.colors.surface, Nook.shapes.pill)
                .padding(horizontal = Nook.spacing.sm, vertical = Nook.spacing.xxs),
        )
    }
}

/**
 * A bubble row: aligned to its author's side, swipe right to reply (with a haptic tick at the threshold and a
 * TalkBack action for the same), tap and long press for the actions menu.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun BubbleRow(
    item: ChatItem,
    shape: RowShape,
    onReply: () -> Unit,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
    highlighted: Boolean = false,
    /** The tonal bubble behind the content; a sticker or a bare picture tile has none (ADR-100). */
    surface: Boolean = item.sticker == null || item.deleted,
    content: @Composable ColumnScope.() -> Unit,
) {
    val swipe = rememberSwipeToReply(item.id, enabled = !item.deleted, onReply = onReply)
    val bubble = surface
    // A shown original (a tapped quote) lights its row up briefly.
    val flash by animateColorAsState(
        if (highlighted) Nook.colors.us.copy(alpha = HIGHLIGHT_ALPHA) else Color.Transparent,
        tween(Nook.motion.duration(Nook.motion.shortMillis)),
        label = "flash",
    )
    // Wide enough for prose, narrow enough to tell the sides apart on any phone.
    val maxWidth = with(LocalDensity.current) {
        min(BUBBLE_MAX_WIDTH, (LocalWindowInfo.current.containerSize.width * BUBBLE_SHARE).toDp())
    }
    Box(
        Modifier
            .fillMaxWidth()
            .background(flash)
            .padding(top = if (shape.runTop) Nook.spacing.xs else 2.dp)
            .padding(horizontal = Nook.spacing.xs)
            .then(swipe.modifier),
        contentAlignment = if (item.mine) Alignment.CenterEnd else Alignment.CenterStart,
    ) {
        // The reply hint fades and grows in from the start edge while the bubble is pulled, and takes the shared
        // colour once letting go would reply (ADR-122).
        NookIcon(
            NookIcons.Reply,
            tint = if (swipe.armed) Nook.colors.us else Nook.colors.textSecondary,
            modifier = Modifier
                .align(Alignment.CenterStart)
                .graphicsLayer {
                    val progress = swipe.progress
                    alpha = progress
                    val scale = HINT_MIN_SCALE + (1f - HINT_MIN_SCALE) * progress
                    scaleX = scale
                    scaleY = scale
                },
        )
        Column(
            Modifier.offset { IntOffset(swipe.offset.value.roundToInt(), 0) },
            horizontalAlignment = if (item.mine) Alignment.End else Alignment.Start,
        ) {
            BubbleBody(item, shape, bubble, maxWidth, onTap, onLongPress, content)
            ReactionChip(item)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BubbleBody(
    item: ChatItem,
    shape: RowShape,
    bubble: Boolean,
    maxWidth: Dp,
    onTap: () -> Unit,
    onLongPress: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        Modifier
            .widthIn(max = maxWidth)
            .then(if (bubble) Modifier.bubbleSurface(item.mine, shape) else Modifier)
            .combinedClickable(
                onClickLabel = stringResource(R.string.chat_actions),
                onLongClick = onLongPress,
                onClick = onTap,
            )
            .padding(
                start = if (bubble && !item.mine) TAIL_WIDTH + BUBBLE_PAD_H else BUBBLE_PAD_H,
                end = if (bubble && item.mine) TAIL_WIDTH + BUBBLE_PAD_H else BUBBLE_PAD_H,
                top = BUBBLE_PAD_V,
                bottom = BUBBLE_PAD_V,
            ),
    ) { content() }
}

/**
 * The reactions as a small pill overlapping the bubble's lower edge, on its author's side. Silent for TalkBack: the
 * bubble's meta phrase already speaks them.
 */
@Composable
private fun ReactionChip(item: ChatItem) {
    val reactions = listOfNotNull(item.myReaction, item.partnerReaction)
    if (reactions.isEmpty() || item.deleted) return
    Text(
        reactions.joinToString(" "),
        style = Nook.type.caption,
        modifier = Modifier
            .zIndex(1f)
            .offset(y = -REACTION_OVERLAP)
            .padding(horizontal = TAIL_WIDTH + Nook.spacing.xs)
            .background(Nook.colors.surfaceRaised, Nook.shapes.pill)
            .padding(horizontal = Nook.spacing.xs, vertical = 2.dp)
            .clearAndSetSemantics {},
    )
}

@Composable
private fun Modifier.bubbleSurface(mine: Boolean, shape: RowShape): Modifier = background(
    if (mine) Nook.colors.bubbleMine else Nook.colors.bubblePartner,
    BubbleShape(mine, shape.tail, shape.runTop),
)

/**
 * A row's swipe to reply: how far it is pulled, whether letting go would reply, and the gesture and TalkBack action
 * that pull it.
 */
internal class SwipeToReply(
    val offset: Animatable<Float, *>,
    private val trigger: Float,
    private val armedState: State<Boolean>,
    val modifier: Modifier,
) {
    val progress: Float get() = (offset.value / trigger).coerceIn(0f, 1f)
    val armed: Boolean get() = armedState.value
}

/**
 * Swipe to reply (ADR-074, ADR-122): the bubble follows the finger one to one up to the reply point, then with
 * resistance ([SwipeFeel.resist]); crossing the point ticks the haptics once, and letting go past it replies. The
 * bubble springs back softly, or jumps back with reduced motion. In right-to-left layouts the pull mirrors. O(1) per
 * pointer event.
 */
@Composable
private fun rememberSwipeToReply(key: String, enabled: Boolean, onReply: () -> Unit): SwipeToReply {
    val scope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    val density = LocalDensity.current
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val still = Nook.motion.reduceMotion
    val limit = with(density) { SWIPE_LIMIT.toPx() }
    val trigger = with(density) { SWIPE_TRIGGER.toPx() }
    val offset = remember(key) { Animatable(0f) }
    val armed = remember(key) { mutableStateOf(false) }
    // The finger's own travel; the bubble's offset is this after resistance.
    val travel = remember(key) { floatArrayOf(0f) }
    val replyLabel = stringResource(R.string.chat_reply)
    val settle = {
        armed.value = false
        travel[0] = 0f
        scope.launch {
            if (still) offset.snapTo(0f) else offset.animateTo(0f, spring(SETTLE_DAMPING, Spring.StiffnessMediumLow))
        }
    }
    val gesture = Modifier.pointerInput(key, enabled, rtl) {
        if (!enabled) return@pointerInput
        detectHorizontalDragGestures(
            onDragEnd = {
                if (armed.value) onReply()
                settle()
            },
            onDragCancel = { settle() },
        ) { change, delta ->
            travel[0] = (travel[0] + SwipeFeel.towardsReply(delta, rtl)).coerceIn(0f, limit / SwipeFeel.RESISTANCE)
            val next = SwipeFeel.resist(travel[0], trigger, limit)
            if (next != offset.value) change.consume()
            scope.launch { offset.snapTo(next) }
            val nowArmed = next >= trigger
            if (nowArmed && !armed.value) haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            armed.value = nowArmed
        }
    }
    val action = Modifier.semantics {
        if (enabled) customActions = listOf(CustomAccessibilityAction(replyLabel) { onReply().let { true } })
    }
    return SwipeToReply(offset, trigger, armed, gesture.then(action))
}

/**
 * The quoted message above a reply: a bar in the shared colour and two lines of its text. A tap shows the original
 * when it is loaded ([onShow]).
 */
@Composable
internal fun ReplyQuote(reply: ReplyPreview, onShow: () -> Unit = {}) {
    val text = if (reply.deleted || reply.body == null) stringResource(R.string.chat_deleted) else reply.body
    Row(
        Modifier
            .padding(bottom = Nook.spacing.xxs)
            // Tappable, so at least the 48 dp touch target even for a one-line quote.
            .heightIn(min = Nook.spacing.minTouchTarget)
            .height(IntrinsicSize.Min)
            .background(Nook.colors.background.copy(alpha = QUOTE_ALPHA), Nook.shapes.input)
            .clickable(onClickLabel = stringResource(R.string.chat_quote_show), onClick = onShow),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(QUOTE_BAR).fillMaxHeight().background(Nook.colors.us))
        Text(
            text,
            style = Nook.type.caption,
            color = Nook.colors.textSecondary,
            maxLines = 2,
            modifier = Modifier.padding(horizontal = Nook.spacing.xs, vertical = Nook.spacing.xxs),
        )
    }
}

internal val TAIL_WIDTH = 6.dp
internal val BUBBLE_MAX_WIDTH = 320.dp
private const val BUBBLE_SHARE = 0.78f
private const val HIGHLIGHT_ALPHA = 0.18f
private val REACTION_OVERLAP = 6.dp
private val BUBBLE_PAD_H = 10.dp
private val BUBBLE_PAD_V = 6.dp
private val META_GAP = 8.dp
private val META_SPACING = 3.dp
private val TICK_SIZE = 16.dp
private val SWIPE_LIMIT = 80.dp
private val SWIPE_TRIGGER = 56.dp
private const val HINT_MIN_SCALE = 0.6f
private const val SETTLE_DAMPING = 0.8f
private val QUOTE_BAR = 3.dp
private const val QUOTE_ALPHA = 0.35f
private const val TAIL_RISE = 2.2f
private const val TAIL_BEND = 0.45f
