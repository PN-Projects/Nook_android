package nook.feature.vault

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.designsystem.component.BannerTone
import nook.core.designsystem.component.NookBanner
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookDropdownMenu
import nook.core.designsystem.component.NookEmptyState
import nook.core.designsystem.component.NookErrorState
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.component.NookSkeletonGrid
import nook.core.designsystem.component.NookSwitchRow
import nook.core.designsystem.component.NookTopBar
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.media.BlurredPreview
import nook.core.media.LockFreshness
import nook.core.media.VaultEntry
import nook.core.media.VaultKind
import nook.core.media.freshEnough

/**
 * The vault (UX_SPEC.md 3.7): every photo, video, voice note and file kept on this phone, blurred until opened
 * (FR-MEDIA-3). Long press selects for a crypto-shredding delete; the viewer offers delete and export.
 */
@Composable
fun VaultScreen(
    viewModel: VaultViewModel,
    freshness: LockFreshness,
    onBack: () -> Unit,
    makeSticker: MakeSticker? = null,
) {
    val filter by viewModel.filter.collectAsStateWithLifecycle()
    val grid by viewModel.grid.collectAsStateWithLifecycle()
    val selected by viewModel.selected.collectAsStateWithLifecycle()
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    val exportAllowed by viewModel.exportAllowed.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf<VaultEntry?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val promptTitle = stringResource(R.string.vault_reauth_title)
    val openChecked: (VaultEntry) -> Unit = { entry ->
        scope.launch { if (freshEnough(freshness, context, promptTitle)) open = entry }
    }
    BackHandler(enabled = selected.isNotEmpty()) { viewModel.clearSelection() }
    VaultContent(
        state = VaultUiState(filter, grid, selected, problem, exportAllowed),
        actions = VaultActions(
            onBack = onBack,
            onFilter = viewModel::setFilter,
            onOpen = { if (selected.isEmpty()) openChecked(it) else viewModel.toggleSelected(it) },
            onMore = viewModel::loadMore,
            onExportAllowed = viewModel::setExportAllowed,
            selection = VaultSelectionActions(
                onSelect = viewModel::toggleSelected,
                onClear = viewModel::clearSelection,
                onDelete = { confirmDelete = true },
            ),
            problem = VaultProblemActions(onRetry = viewModel::retry, onDismiss = viewModel::dismissProblem),
        ),
    )
    if (confirmDelete) {
        NookConfirmDialog(
            title = pluralStringResource(R.plurals.vault_delete_title, selected.size, selected.size),
            body = stringResource(R.string.vault_delete_body),
            confirmText = stringResource(R.string.vault_delete),
            dismissText = stringResource(R.string.vault_cancel),
            onConfirm = {
                confirmDelete = false
                viewModel.deleteSelected()
            },
            onDismiss = { confirmDelete = false },
            danger = true,
        )
    }
    open?.let { entry -> VaultViewer(entry, viewModel, makeSticker, onClose = { open = null }) }
}

/** Everything the vault page shows, in one immutable value (UX_SPEC.md 3.7). */
@Immutable
class VaultUiState(
    val filter: VaultFilter,
    val grid: VaultGrid,
    val selected: Set<String>,
    val problem: ErrorCode?,
    val exportAllowed: Boolean,
)

/** What the vault page can ask for. */
@Immutable
class VaultActions(
    val onBack: () -> Unit,
    val onFilter: (VaultFilter) -> Unit,
    val onOpen: (VaultEntry) -> Unit,
    val onMore: () -> Unit,
    val onExportAllowed: (Boolean) -> Unit,
    val selection: VaultSelectionActions,
    val problem: VaultProblemActions,
)

/** Long press to select, then clear the selection or delete what is selected. */
@Immutable
class VaultSelectionActions(val onSelect: (VaultEntry) -> Unit, val onClear: () -> Unit, val onDelete: () -> Unit)

/** "Try again" after a failed load, and Close on a problem banner. */
@Immutable
class VaultProblemActions(val onRetry: () -> Unit, val onDismiss: () -> Unit)

/** Which body the grid area shows (ADR-122): placeholders, the grid, the empty state, or the error state. */
internal enum class VaultBody { Loading, Grid, Empty, Error }

/** O(1): what to show for [grid] with [problem] pending. A failed first load is an error, never "nothing here". */
internal fun vaultBody(grid: VaultGrid, problem: ErrorCode?): VaultBody = when {
    grid.entries.isNotEmpty() -> VaultBody.Grid
    grid.loading -> VaultBody.Loading
    problem != null -> VaultBody.Error
    else -> VaultBody.Empty
}

/**
 * The vault page without its view model (ADR-122), so it renders in tests: the header (back, title, options), the
 * filters, a problem banner, the selection bar, then loading placeholders, the grid, the empty state or the error
 * state.
 */
@Composable
fun VaultContent(state: VaultUiState, actions: VaultActions) {
    Column(
        Modifier
            .fillMaxSize()
            .background(Nook.colors.background)
            .safeDrawingPadding(),
    ) {
        Header(state.exportAllowed, actions)
        Column(
            Modifier
                .weight(1f)
                .padding(horizontal = Nook.spacing.md),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
        ) {
            Filters(state.filter, actions.onFilter)
            val body = vaultBody(state.grid, state.problem)
            // The error state below already says what happened when nothing loaded.
            if (body != VaultBody.Error) state.problem?.let { Problem(it, actions.problem.onDismiss) }
            if (state.selected.isNotEmpty()) {
                SelectionBar(state.selected.size, actions.selection.onClear, actions.selection.onDelete)
            }
            when (body) {
                VaultBody.Loading -> NookSkeletonGrid(Modifier.weight(1f), columns = SKELETON_COLUMNS)
                VaultBody.Empty -> NookEmptyState(
                    headline = stringResource(R.string.vault_empty_title),
                    caption = stringResource(R.string.vault_empty),
                    modifier = Modifier.weight(1f),
                )
                VaultBody.Error -> NookErrorState(
                    headline = stringResource(R.string.vault_error_title),
                    caption = stringResource(problemText(state.problem)),
                    action = stringResource(R.string.vault_retry),
                    onAction = actions.problem.onRetry,
                    modifier = Modifier.weight(1f),
                )
                VaultBody.Grid -> Grid(state.grid, state.selected, actions, Modifier.weight(1f))
            }
        }
    }
}

/** The vault's header (ADR-122): the common top bar, with the options menu (Allow export) as its action. */
@Composable
private fun Header(exportAllowed: Boolean, actions: VaultActions) {
    var menu by remember { mutableStateOf(false) }
    NookTopBar(
        title = stringResource(R.string.vault_title),
        onBack = actions.onBack,
        backLabel = stringResource(R.string.vault_back),
    ) {
        Box {
            NookIconButton(NookIcons.More, stringResource(R.string.vault_options), onClick = { menu = true })
            NookDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                Column(
                    Modifier
                        .widthIn(max = MENU_MAX_WIDTH)
                        .padding(vertical = Nook.spacing.xxs),
                ) {
                    NookSwitchRow(
                        title = stringResource(R.string.vault_allow_export),
                        supporting = stringResource(R.string.vault_allow_export_note),
                        checked = exportAllowed,
                        onCheckedChange = actions.onExportAllowed,
                    )
                }
            }
        }
    }
}

@Composable
private fun Filters(filter: VaultFilter, onChange: (VaultFilter) -> Unit) {
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        VaultKind.entries.forEach { kind ->
            Chip(stringResource(kindLabel(kind)), filter.kind == kind) { onChange(filter.copy(kind = kind)) }
        }
    }
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        Chip(stringResource(R.string.vault_both), filter.mine == null) { onChange(filter.copy(mine = null)) }
        Chip(stringResource(R.string.vault_sent), filter.mine == true) { onChange(filter.copy(mine = true)) }
        Chip(stringResource(R.string.vault_received), filter.mine == false) { onChange(filter.copy(mine = false)) }
    }
}

@Composable
private fun Chip(label: String, on: Boolean, onClick: () -> Unit) {
    FilterChip(selected = on, onClick = onClick, label = { Text(label, style = Nook.type.label) })
}

private fun problemText(code: ErrorCode?): Int =
    if (code == ErrorCode.STORAGE_LOCKED) R.string.vault_locked else R.string.vault_problem

/** A problem as a banner (ADR-122): the colour is the icon and edge only, so the words keep AA contrast. */
@Composable
private fun Problem(code: ErrorCode, onDismiss: () -> Unit) {
    NookBanner(
        text = stringResource(problemText(code)),
        tone = BannerTone.Warning,
        action = stringResource(R.string.vault_close),
        onAction = onDismiss,
    )
}

@Composable
private fun SelectionBar(count: Int, onClear: () -> Unit, onDelete: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        Text(
            pluralStringResource(R.plurals.vault_selected, count, count),
            style = Nook.type.body,
            color = Nook.colors.textPrimary,
            modifier = Modifier
                .weight(1f)
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
        NookCompactButton(text = stringResource(R.string.vault_cancel), onClick = onClear)
        NookCompactButton(text = stringResource(R.string.vault_delete), onClick = onDelete)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Grid(grid: VaultGrid, selected: Set<String>, actions: VaultActions, modifier: Modifier) {
    val state = rememberLazyGridState()
    // The next page loads as the last loaded row comes near the screen.
    LaunchedEffect(state, grid.entries.size) {
        snapshotFlow { state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
            .collect { last -> if (last >= grid.entries.size - PREFETCH) actions.onMore() }
    }
    val selectLabel = stringResource(R.string.vault_select)
    LazyVerticalGrid(
        columns = GridCells.Adaptive(TILE),
        state = state,
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        items(grid.entries, key = { it.ref.attachmentId }) { entry ->
            val picked = entry.ref.attachmentId in selected
            val label = entry.displayName.ifEmpty { stringResource(kindLabel(entry.kind)) }
            Box(
                Modifier
                    .aspectRatio(1f)
                    .clip(Nook.shapes.input)
                    .border(if (picked) SELECTED_BORDER else 0.dp, Nook.colors.us, Nook.shapes.input)
                    .combinedClickable(
                        role = Role.Button,
                        onLongClickLabel = selectLabel,
                        onClick = { actions.onOpen(entry) },
                        onLongClick = { actions.selection.onSelect(entry) },
                    )
                    .semantics { this.selected = picked },
            ) {
                BlurredPreview(entry.thumbnail, label, Modifier.fillMaxSize())
            }
        }
    }
}

internal fun kindLabel(kind: VaultKind): Int = when (kind) {
    VaultKind.Photos -> R.string.vault_photos
    VaultKind.Videos -> R.string.vault_videos
    VaultKind.Voice -> R.string.vault_voice
    VaultKind.Files -> R.string.vault_files
}

private val TILE = 104.dp
private val SELECTED_BORDER = 3.dp
private val MENU_MAX_WIDTH = 320.dp
private const val PREFETCH = 12
private const val SKELETON_COLUMNS = 3
