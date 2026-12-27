package nook.feature.watch.look

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import nook.core.designsystem.component.CoverAndLockInWindow
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookDialog
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookSwitchRow
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.media.BlurredPreview
import nook.core.media.VaultCursor
import nook.core.media.VaultImage
import nook.core.media.VaultMedia
import nook.core.media.watch.LookEnd
import nook.core.media.watch.LookPhase
import nook.core.media.watch.PhotoFrame
import nook.core.protocol.watch.TogetherWire
import nook.feature.watch.R
import nook.feature.watch.TogetherIcons
import javax.inject.Inject

/** The screens' handle on [LookTogether] and the photos this phone may offer. */
@HiltViewModel
class LookViewModel @Inject constructor(
    internal val look: LookTogether,
    private val photos: LookPhotos,
    internal val media: VaultMedia,
) : ViewModel() {
    val ui: StateFlow<LookUi> get() = look.ui

    private val choicesState = MutableStateFlow<List<LookPhoto>>(emptyList())
    internal val choices: StateFlow<List<LookPhoto>> = choicesState.asStateFlow()
    private var next: VaultCursor? = VaultCursor.FIRST
    private var loading = false

    /** One more page of photos to choose from; nothing when every page is in (bounded by the vault's own pages). */
    internal fun loadMore() {
        val from = next ?: return
        if (loading) return
        loading = true
        viewModelScope.launch {
            val page = photos.choices(from)
            choicesState.value = (choicesState.value + page.photos).distinctBy { it.id }.take(MAX_LISTED)
            next = page.next.takeIf { choicesState.value.size < MAX_LISTED }
            loading = false
        }
    }

    internal val hasMore: Boolean get() = next != null

    /** Forgets the chooser's list (it held thumbnails). */
    internal fun closeChoices() {
        choicesState.value = emptyList()
        next = VaultCursor.FIRST
    }

    private companion object {
        /** The chooser lists at most this many photos, newest first. */
        const val MAX_LISTED = 600
    }
}

/**
 * Opens the photo chooser for looking together (ADR-118); returns the action for a menu entry. Only ordinary photos
 * already in the chat on this phone are listed (never view-once, protected or disappearing ones), blurred as in the
 * vault; at most 30 are chosen.
 */
@Composable
fun rememberLookStarter(viewModel: LookViewModel): () -> Unit {
    var open by remember { mutableStateOf(false) }
    if (open) {
        LookChooser(viewModel) {
            open = false
            viewModel.closeChoices()
        }
    }
    return {
        viewModel.loadMore()
        open = true
    }
}

/**
 * The chat's part of looking together: the partner's invitation, a notice, and the shared viewer itself (a full-screen
 * window over the chat that inherits the secure flag). Nothing when there is nothing to show.
 */
@Composable
fun LookBanner(viewModel: LookViewModel, modifier: Modifier = Modifier) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val look = viewModel.look
    ui.notice?.let { notice ->
        NookConfirmDialog(
            title = stringResource(R.string.look_entry),
            body = stringResource(
                when (notice) {
                    LookNotice.PartnerAway -> R.string.look_notice_away
                    LookNotice.NeedsUpdate -> R.string.look_notice_update
                    LookNotice.NothingToShow -> R.string.look_notice_nothing
                },
            ),
            confirmText = stringResource(R.string.look_ok),
            dismissText = stringResource(R.string.look_close),
            onConfirm = look::clearNotice,
            onDismiss = look::clearNotice,
        )
    }
    when (val phase = ui.phase) {
        is LookPhase.Invited -> Invitation(phase.photos.size, look::join, look::notNow, modifier)
        is LookPhase.Ended -> Ended(phase.why, look::dismiss, modifier)
        else -> Unit
    }
    if (ui.viewing) LookViewer(viewModel, ui)
}

@Composable
private fun Invitation(count: Int, onJoin: () -> Unit, onNotNow: () -> Unit, modifier: Modifier) {
    Card(modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
        ) {
            NookIcon(TogetherIcons.Photos, tint = Nook.colors.partner)
            Text(stringResource(R.string.look_invited_title), style = Nook.type.title, color = Nook.colors.textPrimary)
        }
        Text(
            pluralStringResource(R.plurals.look_invited_body, count, count),
            style = Nook.type.body,
            color = Nook.colors.textPrimary
        )
        Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
            NookCompactButton(stringResource(R.string.look_join), onClick = onJoin)
            NookQuietButton(stringResource(R.string.look_not_now), onClick = onNotNow)
        }
    }
}

@Composable
private fun Ended(why: LookEnd, onClose: () -> Unit, modifier: Modifier) {
    Card(modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
        ) {
            NookIcon(TogetherIcons.Photos, tint = Nook.colors.textSecondary)
            Text(
                stringResource(
                    when (why) {
                        LookEnd.PartnerLeft -> R.string.look_ended_partner
                        LookEnd.Declined -> R.string.look_ended_declined
                        else -> R.string.look_ended_other
                    },
                ),
                style = Nook.type.body,
                color = Nook.colors.textPrimary,
                modifier = Modifier.weight(1f),
            )
            NookIconButton(NookIcons.Close, stringResource(R.string.look_close), onClick = onClose)
        }
    }
}

@Composable
private fun Card(modifier: Modifier, content: @Composable () -> Unit) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs)
            .background(Nook.colors.surfaceRaised, Nook.shapes.card)
            .padding(Nook.spacing.md)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) { content() }
}

/**
 * The shared viewer (UX_SPEC.md 3.5.2): the leader's swipe, zoom and pan are mirrored on the partner's phone. On the
 * partner's phone "Follow" can be turned off to look on one's own (a swipe or pinch there does it too), and on again
 * to return to the leader's photo. Pages animate unless reduce motion is on. Photos are decrypted into memory only
 * while shown (VaultImage); one not on this phone shows a calm placeholder.
 */
@Composable
private fun LookViewer(viewModel: LookViewModel, ui: LookUi) {
    val look = viewModel.look
    val count = ui.slots.size.coerceAtLeast(1)
    val pager = rememberPagerState(initialPage = ui.shown.index.coerceIn(0, count - 1)) { count }
    val shown by rememberUpdatedState(ui.shown)
    val reduceMotion = Nook.motion.reduceMotion
    var dragged by remember { mutableStateOf(false) }
    LaunchedEffect(pager) {
        pager.interactionSource.interactions.collect { if (it is DragInteraction.Start) dragged = true }
    }
    // A swipe by this person moves the shared frame (the leader) or starts looking on one's own (the partner).
    LaunchedEffect(pager) {
        snapshotFlow { pager.settledPage }.collect { page ->
            if (dragged && page != shown.index) look.moved(PhotoFrame(page))
            dragged = false
        }
    }
    // The leader's photo, followed.
    LaunchedEffect(ui.shown.index) {
        val target = ui.shown.index.coerceIn(0, count - 1)
        if (pager.currentPage != target) {
            if (reduceMotion) pager.scrollToPage(target) else pager.animateScrollToPage(target)
        }
    }
    NookDialog(
        onDismissRequest = look::leave,
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.Inherit),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Nook.colors.background),
        ) {
            HorizontalPager(state = pager, modifier = Modifier.fillMaxSize()) { page ->
                val slot = ui.slots.getOrNull(page)
                val frame = if (page == ui.shown.index) ui.shown else PhotoFrame(page)
                Page(viewModel, slot, frame) { look.moved(it) }
            }
            TopBar(ui, pager.currentPage, count, look)
            CoverAndLockInWindow()
        }
    }
}

@Composable
private fun TopBar(ui: LookUi, page: Int, count: Int, look: LookTogether) {
    Column(
        Modifier
            .fillMaxWidth()
            .safeDrawingPadding()
            .padding(Nook.spacing.sm)
            .background(Nook.colors.surfaceRaised, Nook.shapes.card)
            .padding(horizontal = Nook.spacing.sm),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            NookIconButton(NookIcons.Close, stringResource(R.string.look_close), onClick = look::leave)
            Text(
                stringResource(R.string.look_position, page + 1, count),
                style = Nook.type.body,
                color = Nook.colors.textPrimary,
            )
            Spacer(Modifier.weight(1f))
            val caption = when {
                ui.phase is LookPhase.Offering -> R.string.look_waiting
                ui.leading -> R.string.look_leading
                else -> null
            }
            caption?.let {
                Text(stringResource(it), style = Nook.type.caption, color = Nook.colors.textSecondary)
            }
        }
        if (!ui.leading) {
            NookSwitchRow(
                title = stringResource(R.string.look_follow),
                checked = ui.following,
                onCheckedChange = look::follow,
                supporting = if (ui.following) null else stringResource(R.string.look_own),
            )
        }
    }
}

/**
 * One photo with the shown frame applied: zoom 1x to 5x and a pan bounded to the picture's own edges, both as
 * fractions so two screens of different sizes show the same part. At 1x a one-finger drag is left to the pager. O(1)
 * per pointer event.
 */
@Composable
private fun Page(viewModel: LookViewModel, slot: LookSlot?, frame: PhotoFrame, onMoved: (PhotoFrame) -> Unit) {
    var size by remember { mutableStateOf(IntSize.Zero) }
    val current by rememberUpdatedState(frame)
    val scale = frame.zoomPermille / PERMILLE
    Box(
        Modifier
            .fillMaxSize()
            .onSizeChanged { size = it }
            .pointerInput(slot) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val fingers = event.changes.count { it.pressed }
                        val now = current
                        if (fingers > 1 || now.zoomPermille > TogetherWire.MIN_ZOOM) {
                            val pan = event.calculatePan()
                            onMoved(transformed(now, event.calculateZoom(), pan.x, pan.y, size))
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val photo = slot?.photo
        if (photo == null) {
            Text(stringResource(R.string.look_not_here), style = Nook.type.body, color = Nook.colors.textSecondary)
        } else {
            VaultImage(
                viewModel.media,
                photo.ref,
                stringResource(R.string.look_failed),
                Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        scaleX = scale
                        scaleY = scale
                        translationX = frame.panX / PAN * size.width * (scale - 1f) / 2f
                        translationY = frame.panY / PAN * size.height * (scale - 1f) / 2f
                    },
            )
        }
    }
}

/** [frame] after a pinch of [zoom] and a pan of ([dx], [dy]) pixels on a page of [size]. O(1). */
internal fun transformed(frame: PhotoFrame, zoom: Float, dx: Float, dy: Float, size: IntSize): PhotoFrame {
    val scale = (frame.zoomPermille / PERMILLE * zoom).coerceIn(1f, TogetherWire.MAX_ZOOM / PERMILLE)
    if (scale <= 1f) return frame.copy(zoomPermille = TogetherWire.MIN_ZOOM, panX = 0, panY = 0)
    val maxX = size.width * (scale - 1f) / 2f
    val maxY = size.height * (scale - 1f) / 2f
    val x = if (maxX > 0f) frame.panX / PAN * maxX + dx else 0f
    val y = if (maxY > 0f) frame.panY / PAN * maxY + dy else 0f
    return frame.copy(
        zoomPermille = (scale * PERMILLE).toInt(),
        panX = if (maxX > 0f) (x / maxX * PAN).toInt().coerceIn(-TogetherWire.MAX_PAN, TogetherWire.MAX_PAN) else 0,
        panY = if (maxY > 0f) (y / maxY * PAN).toInt().coerceIn(-TogetherWire.MAX_PAN, TogetherWire.MAX_PAN) else 0,
    )
}

/** The chooser: blurred tiles of ordinary photos, newest first; tap to choose up to 30, then "Look together". */
@Composable
private fun LookChooser(viewModel: LookViewModel, onClose: () -> Unit) {
    val choices by viewModel.choices.collectAsStateWithLifecycle()
    val chosen = remember { mutableStateListOf<String>() }
    NookDialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false, securePolicy = SecureFlagPolicy.Inherit),
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .background(Nook.colors.background)
                .safeDrawingPadding()
                .padding(Nook.spacing.md),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                NookIconButton(NookIcons.Close, stringResource(R.string.look_cancel), onClick = onClose)
                Text(
                    stringResource(R.string.look_choose_title),
                    style = Nook.type.title,
                    color = Nook.colors.textPrimary,
                )
            }
            Text(
                stringResource(R.string.look_choose_body),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
            )
            if (choices.isEmpty()) {
                Text(
                    stringResource(R.string.look_choose_empty),
                    style = Nook.type.body,
                    color = Nook.colors.textSecondary,
                )
            }
            LazyVerticalGrid(
                columns = GridCells.Adaptive(TILE.dp),
                modifier = Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
                verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
            ) {
                items(choices, key = { it.id }) { photo ->
                    Tile(photo, photo.id in chosen) {
                        if (photo.id in chosen) {
                            chosen.remove(photo.id)
                        } else if (chosen.size < TogetherWire.MAX_PHOTOS) {
                            chosen.add(photo.id)
                        }
                    }
                }
            }
            if (viewModel.hasMore && choices.isNotEmpty()) {
                NookQuietButton(stringResource(R.string.look_choose_more), onClick = viewModel::loadMore)
            }
            Text(
                pluralStringResource(R.plurals.look_choose_count, chosen.size, chosen.size),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
            )
            NookPrimaryButton(
                text = stringResource(R.string.look_start),
                enabled = chosen.isNotEmpty(),
                onClick = {
                    viewModel.look.offer(chosen.toList())
                    onClose()
                },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        CoverAndLockInWindow()
    }
}

@Composable
private fun Tile(photo: LookPhoto, selected: Boolean, onToggle: () -> Unit) {
    val label = stringResource(if (selected) R.string.look_photo_selected else R.string.look_photo)
    Box(
        Modifier
            .aspectRatio(1f)
            .clickable(role = Role.Checkbox, onClick = onToggle)
            .semantics { contentDescription = label }
            .then(if (selected) Modifier.border(SELECTED_BORDER.dp, Nook.colors.us, Nook.shapes.card) else Modifier),
    ) {
        BlurredPreview(photo.thumbnail, "", Modifier.fillMaxSize())
        if (selected) {
            NookIcon(
                NookIcons.CheckCircle,
                tint = Nook.colors.us,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(Nook.spacing.xs),
            )
        }
    }
}

private const val PERMILLE = 1_000f
private const val PAN = 10_000f
private const val TILE = 96
private const val SELECTED_BORDER = 3
