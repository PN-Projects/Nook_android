package nook.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.component.NookProgressRing
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.media.BlurredPreview
import nook.core.storage.db.MessageKind

/*
 * Messenger-grade media bubbles (ADR-100, UX_SPEC 3.6). A photo or video is a rounded picture tile sized from the
 * offer's stated pixel size before any byte arrives; anything else is a file row. Nothing here decodes the item:
 * the tile shows only the tiny blurred thumbnail the database already holds (FR-MEDIA-3, INTIMATE_MEDIA_PROTECTION.md
 * leak path 7), or a tinted placeholder when there is none (always, for view-once). Progress is read in the ring's
 * own scope from a flow throttled to 10 Hz, so a moving transfer recomposes the ring and nothing else.
 */

/** A photo or video as a picture tile with its state drawn over it; [meta]: the time and ticks in the corner. */
@Composable
internal fun PictureTile(
    item: ChatItem,
    attachment: AttachmentView,
    phase: MediaPhase,
    viewModel: ChatMediaViewModel,
    onOpen: () -> Unit,
    meta: (@Composable () -> Unit)?,
) {
    val windowWidth = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
    val size = remember(attachment.width, attachment.height, windowWidth) {
        val widest = minOf(TILE_MAX_WIDTH.value, windowWidth.value * TILE_SHARE)
        mediaTileSize(attachment.width, attachment.height, widest, TILE_MAX_HEIGHT.value, TILE_MIN_SIDE.value)
    }
    val video = attachment.kind == MessageKind.Video
    val kind = stringResource(if (video) R.string.media_video else R.string.media_photo)
    val bytes = remember(attachment.size) { sizeLabel(attachment.size) }
    val length = remember(attachment.durationMillis) {
        attachment.durationMillis.takeIf { video && it > 0 }?.let(::durationLabel)
    }
    val spoken = listOfNotNull(kind, bytes, length).joinToString(" · ")
    val openable = phase == MediaPhase.Ready && attachment.ref != null
    val tapToView = stringResource(R.string.media_tap_to_view)
    Box(
        Modifier
            .size(size.width.dp, size.height.dp)
            .clip(Nook.shapes.card)
            .background(Nook.colors.surfaceRaised)
            .then(
                if (openable) {
                    Modifier.clickable(onClickLabel = tapToView, role = Role.Button, onClick = onOpen)
                } else {
                    Modifier
                },
            )
            .semantics { contentDescription = spoken },
    ) {
        // Always blurred until tapped (FR-MEDIA-3), even the sender's own copy; a view-once item has no thumbnail.
        BlurredPreview(attachment.thumbnail, "", Modifier.matchParentSize().clearAndSetSemantics {})
        when (phase) {
            MediaPhase.Ready -> ReadyOverlay(video, length, tapToView)
            is MediaPhase.Offered -> {
                Pill(listOfNotNull(bytes, length).joinToString(" · "), Modifier.align(Alignment.TopStart))
                Box(Modifier.align(Alignment.Center)) { DownloadButton(item.id, phase, viewModel, onMedia = true) }
            }
            is MediaPhase.Moving -> {
                Pill(bytes, Modifier.align(Alignment.TopStart))
                Box(Modifier.align(Alignment.Center)) { TransferRing(item.id, attachment, phase, viewModel, true) }
            }
            is MediaPhase.Failed -> Glyph(NookIcons.Alert, Nook.colors.onMedia, Nook.colors.scrim, Alignment.Center)
            is MediaPhase.Gone -> Unit
        }
        meta?.let { Box(Modifier.align(Alignment.BottomEnd).padding(Nook.spacing.xs)) { it() } }
    }
}

@Composable
private fun BoxScope.ReadyOverlay(video: Boolean, length: String?, tapToView: String) {
    if (video) {
        length?.let { Pill(it, Modifier.align(Alignment.TopStart)) }
        Glyph(NookIcons.Play, Nook.colors.onMedia, Nook.colors.scrim, Alignment.Center)
    } else {
        Pill(tapToView, Modifier.align(Alignment.Center))
    }
}

/**
 * A file, a voice note on its way, or anything that is not a picture (ADR-100): a round badge that is the action
 * (download, cancel inside the ring), the name on one ellipsized line, and the size.
 */
@Composable
internal fun FileRow(
    item: ChatItem,
    attachment: AttachmentView,
    phase: MediaPhase,
    viewModel: ChatMediaViewModel,
    onOpen: () -> Unit,
) {
    val voice = attachment.kind == MessageKind.VoiceNote
    val name = when {
        voice -> stringResource(R.string.media_voice)
        else -> attachment.name?.takeIf { it.isNotBlank() } ?: stringResource(R.string.media_file)
    }
    val detail = remember(attachment.size, attachment.durationMillis, voice) {
        val length = attachment.durationMillis.takeIf { voice && it > 0 }?.let(::durationLabel)
        listOfNotNull(length, sizeLabel(attachment.size)).joinToString(" · ")
    }
    val openable = phase == MediaPhase.Ready && attachment.ref != null
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
        modifier = Modifier
            .widthIn(min = FILE_MIN_WIDTH)
            .then(
                if (openable) {
                    Modifier.clickable(
                        onClickLabel = stringResource(R.string.media_tap_to_view),
                        role = Role.Button,
                        onClick = onOpen,
                    )
                } else {
                    Modifier
                },
            ),
    ) {
        when (phase) {
            is MediaPhase.Offered -> DownloadButton(item.id, phase, viewModel, onMedia = false)
            is MediaPhase.Moving -> TransferRing(item.id, attachment, phase, viewModel, onMedia = false)
            is MediaPhase.Failed -> Badge(NookIcons.Alert, Nook.colors.danger)
            else -> Badge(if (voice) NookIcons.Mic else NookIcons.File, Nook.colors.us)
        }
        Column(Modifier.weight(1f, fill = false)) {
            Text(
                name,
                style = Nook.type.body,
                color = Nook.colors.textPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(detail, style = Nook.type.caption, color = Nook.colors.textSecondary, maxLines = 1)
        }
    }
}

/** The download arrow (or Try again after a full phone): accepting is the only thing it does (FR-MEDIA-6). */
@Composable
private fun DownloadButton(id: String, phase: MediaPhase.Offered, viewModel: ChatMediaViewModel, onMedia: Boolean) {
    val label = when {
        phase.retry -> R.string.media_retry
        phase.restored -> R.string.media_restore
        else -> R.string.media_download
    }
    NookIconButton(
        icon = if (phase.retry) NookIcons.Retry else NookIcons.Download,
        label = stringResource(label),
        onClick = { viewModel.accept(id) },
        tint = if (onMedia) Nook.colors.onMedia else Nook.colors.onAccent,
        container = if (onMedia) Nook.colors.scrim else Nook.colors.us,
        size = BADGE_SIZE,
    )
}

/**
 * The percentage-free progress ring with a cancel in its centre. Sending: the sender's cancel. Receiving: stops the
 * download, which declines the item (TransferEngine has no per-item pause; ADR-100). Progress is read here only, so
 * each throttled update recomposes this ring and nothing around it.
 */
@Composable
private fun TransferRing(
    id: String,
    attachment: AttachmentView,
    phase: MediaPhase.Moving,
    viewModel: ChatMediaViewModel,
    onMedia: Boolean,
) {
    val progress = rememberProgress(id, attachment, viewModel)
    val ink = if (onMedia) Nook.colors.onMedia else Nook.colors.us
    Box(
        Modifier
            .size(BADGE_SIZE)
            .background(if (onMedia) Nook.colors.scrim else Color.Transparent, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        NookProgressRing(
            progress = progress.value,
            size = BADGE_SIZE,
            color = ink,
            track = ink.copy(alpha = TRACK_ALPHA),
        ) {
            NookIconButton(
                icon = NookIcons.Close,
                label = stringResource(if (phase.sending) R.string.media_cancel else R.string.media_stop_download),
                onClick = { if (phase.sending) viewModel.cancelSending(id) else viewModel.decline(id) },
                tint = ink,
                iconSize = CANCEL_ICON,
            )
        }
    }
}

/**
 * The shown progress of [id]: the live transfer's (throttled to 10 Hz in the view model) or, while no transfer of
 * it runs in this session, what the row last stored. A derived state, so equal values recompose nothing.
 */
@Composable
private fun rememberProgress(id: String, attachment: AttachmentView, viewModel: ChatMediaViewModel): State<Float> {
    val flow = remember(id, viewModel) { viewModel.progress(id) }
    val live by flow.collectAsStateWithLifecycle(initialValue = null)
    val stored by rememberUpdatedState(progressFraction(attachment.done, attachment.size))
    return remember(id) { derivedStateOf { maxOf(live ?: 0f, stored) } }
}

/** A short caption on a scrim pill over the picture, in the on-media ink (ADR-085). */
@Composable
private fun Pill(text: String, modifier: Modifier) {
    Text(
        text,
        style = Nook.type.caption,
        color = Nook.colors.onMedia,
        maxLines = 1,
        modifier = modifier
            .padding(Nook.spacing.xs)
            .background(Nook.colors.scrim, Nook.shapes.pill)
            .padding(horizontal = Nook.spacing.xs, vertical = 2.dp),
    )
}

/** A decorative round glyph (its meaning is in the tile's spoken label or the caption under it). */
@Composable
private fun BoxScope.Glyph(icon: ImageVector, tint: Color, container: Color, alignment: Alignment) {
    Box(
        Modifier
            .align(alignment)
            .size(BADGE_SIZE)
            .background(container, CircleShape),
        contentAlignment = Alignment.Center,
    ) { NookIcon(icon, tint = tint) }
}

/** A file row's decorative badge: the kind's icon in a tinted circle. */
@Composable
private fun Badge(icon: ImageVector, tint: Color) {
    Box(
        Modifier
            .size(BADGE_SIZE)
            .background(tint.copy(alpha = BADGE_ALPHA), CircleShape),
        contentAlignment = Alignment.Center,
    ) { NookIcon(icon, tint = tint) }
}

private val TILE_MAX_WIDTH = 260.dp
private val TILE_MAX_HEIGHT = 320.dp
private val TILE_MIN_SIDE = 120.dp

/** The tile's share of the window: inside the bubble's 78 percent with its padding and tail (ADR-085). */
private const val TILE_SHARE = 0.66f

/** Every badge, ring and centre control is at least the 48 dp touch target. */
private val BADGE_SIZE = 52.dp
private val CANCEL_ICON = 20.dp
private val FILE_MIN_WIDTH = 200.dp
private const val TRACK_ALPHA = 0.3f
private const val BADGE_ALPHA = 0.16f
