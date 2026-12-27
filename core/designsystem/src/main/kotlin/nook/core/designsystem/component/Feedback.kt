package nook.core.designsystem.component

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.designsystem.theme.inkOn

/** What a [NookBanner] reports; the tone sets its icon and edge colour, never its text colour (contrast stays AA). */
enum class BannerTone { Info, Warning, Danger }

/**
 * A banner under a header (ADR-085): a tonal card with an icon, a message read politely by TalkBack, and an optional
 * action. The status colour is the icon and the left edge only, so the text keeps its AA contrast.
 */
@Composable
fun NookBanner(
    text: String,
    modifier: Modifier = Modifier,
    tone: BannerTone = BannerTone.Info,
    title: String? = null,
    icon: ImageVector? = null,
    action: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val accent = when (tone) {
        BannerTone.Info -> Nook.colors.us
        BannerTone.Warning -> Nook.colors.warning
        BannerTone.Danger -> Nook.colors.danger
    }
    val glyph = icon ?: if (tone == BannerTone.Info) NookIcons.Info else NookIcons.Alert
    Row(
        modifier
            .fillMaxWidth()
            .clip(Nook.shapes.card)
            .background(Nook.colors.surface)
            .border(width = EDGE, color = accent.copy(alpha = EDGE_ALPHA), shape = Nook.shapes.card)
            .padding(Nook.spacing.md),
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
        verticalAlignment = Alignment.Top,
    ) {
        NookIcon(icon = glyph, tint = accent, size = BANNER_ICON)
        Column(Modifier.weight(1f)) {
            if (title != null) {
                Text(text = title, style = Nook.type.label, color = Nook.colors.textPrimary)
                Spacer(Modifier.height(Nook.spacing.xxs))
            }
            Text(
                text = text,
                style = Nook.type.body,
                color = Nook.colors.textSecondary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (action != null && onAction != null) {
                Spacer(Modifier.height(Nook.spacing.xs))
                NookCompactButton(text = action, onClick = onAction)
            }
        }
    }
}

/** A count or short status as a pill: at least 20 dp tall, the shared colour, ink chosen for contrast. */
@Composable
fun NookBadge(text: String, modifier: Modifier = Modifier, color: Color = Nook.colors.us) {
    Box(
        modifier
            .heightIn(min = BADGE_HEIGHT)
            .widthIn(min = BADGE_HEIGHT)
            .clip(Nook.shapes.pill)
            .background(color)
            .padding(horizontal = Nook.spacing.xs - 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = text, style = Nook.type.caption, color = inkOn(color), maxLines = 1)
    }
}

/**
 * A determinate progress ring (ADR-085) with an optional centre ([content]: a cancel button, a percent). [progress]
 * is clamped to 0..1 and eased over 250 ms, so chunked progress reads as motion rather than jumps. TalkBack reads it
 * as a progress bar.
 */
@Composable
fun NookProgressRing(
    progress: Float,
    modifier: Modifier = Modifier,
    size: Dp = RING_SIZE,
    stroke: Dp = RING_STROKE,
    color: Color = Nook.colors.onMedia,
    track: Color = Nook.colors.onMedia.copy(alpha = TRACK_ALPHA),
    content: @Composable BoxScope.() -> Unit = {},
) {
    val target = progress.coerceIn(0f, 1f)
    val shown by animateFloatAsState(
        targetValue = target,
        animationSpec = tween(if (Nook.motion.reduceMotion) 0 else PROGRESS_MILLIS),
        label = "progress",
    )
    Box(
        modifier
            .size(size)
            .semantics { progressBarRangeInfo = ProgressBarRangeInfo(target, 0f..1f) },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val width = stroke.toPx()
            val inset = width / 2
            val arc = Size(this.size.width - width, this.size.height - width)
            val topLeft = Offset(inset, inset)
            drawArc(track, 0f, FULL_TURN, false, topLeft, arc, style = Stroke(width))
            val sweep = FULL_TURN * shown
            drawArc(color, START_ANGLE, sweep, false, topLeft, arc, style = Stroke(width, cap = StrokeCap.Round))
        }
        content()
    }
}

/**
 * An empty state (ADR-085): the couple motif, a serif headline and a caption, centred; never a bare line of text.
 * [action] is the one obvious next step, if any.
 */
@Composable
fun NookEmptyState(
    headline: String,
    caption: String,
    modifier: Modifier = Modifier,
    motifDescription: String = "",
    action: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(Nook.spacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        UsMotif(closeness = 1f, contentDescription = motifDescription, size = EMPTY_MOTIF)
        Spacer(Modifier.height(Nook.spacing.lg))
        Text(text = headline, style = Nook.type.headline, color = Nook.colors.textPrimary, textAlign = TextAlign.Center)
        Spacer(Modifier.height(Nook.spacing.xs))
        Text(text = caption, style = Nook.type.body, color = Nook.colors.textSecondary, textAlign = TextAlign.Center)
        if (action != null && onAction != null) {
            Spacer(Modifier.height(Nook.spacing.lg))
            NookPrimaryButton(text = action, onClick = onAction)
        }
    }
}

/**
 * An error state (ADR-122): the counterpart of [NookEmptyState] when a screen could not load. A calm icon in a tonal
 * circle, a serif headline that says what happened, a caption that says what to do, and [action] (usually "Try
 * again"). The icon is in the warning colour, the text stays in the text tokens (AA). Read politely by TalkBack.
 */
@Composable
fun NookErrorState(
    headline: String,
    caption: String,
    modifier: Modifier = Modifier,
    action: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(Nook.spacing.xl)
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            Modifier
                .size(ERROR_CIRCLE)
                .clip(CircleShape)
                .background(Nook.colors.surfaceRaised),
            contentAlignment = Alignment.Center,
        ) {
            NookIcon(icon = NookIcons.Alert, tint = Nook.colors.warning, size = ERROR_ICON)
        }
        Spacer(Modifier.height(Nook.spacing.lg))
        Text(text = headline, style = Nook.type.headline, color = Nook.colors.textPrimary, textAlign = TextAlign.Center)
        Spacer(Modifier.height(Nook.spacing.xs))
        Text(text = caption, style = Nook.type.body, color = Nook.colors.textSecondary, textAlign = TextAlign.Center)
        if (action != null && onAction != null) {
            Spacer(Modifier.height(Nook.spacing.lg))
            NookQuietButton(text = action, onClick = onAction)
        }
    }
}

/**
 * The partner's avatar without a photo (ADR-085): their initial on their accent. A photo, when one exists, is drawn by
 * the caller in the same circle. Decorative: the name beside it is what TalkBack reads.
 */
@Composable
fun NookAvatar(initial: String, modifier: Modifier = Modifier, color: Color = Nook.colors.partner, size: Dp = AVATAR) {
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(color),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = initial.take(1).uppercase(),
            style = if (size >= AVATAR) Nook.type.title else Nook.type.label,
            color = inkOn(color),
        )
    }
}

private val EDGE = 1.dp
private const val EDGE_ALPHA = 0.6f
private val BANNER_ICON = 22.dp
private val BADGE_HEIGHT = 20.dp
private val RING_SIZE = 48.dp
private val RING_STROKE = 3.dp
private const val TRACK_ALPHA = 0.3f
private const val PROGRESS_MILLIS = 250
private const val FULL_TURN = 360f
private const val START_ANGLE = -90f
private val EMPTY_MOTIF = 120.dp
private val AVATAR = 40.dp
private val ERROR_CIRCLE = 72.dp
private val ERROR_ICON = 32.dp
