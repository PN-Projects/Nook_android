package nook.feature.vault

import android.content.Context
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.theme.Nook
import nook.core.media.BlurredPreview
import nook.core.media.VaultEntry
import nook.core.media.VaultKind

/**
 * Freshness of the app lock, from the app (features never import feature:lock): opening an item needs the person
 * to have authenticated within the window (UX_SPEC.md 3.7), otherwise they are asked again.
 */
class LockFreshness(val isFresh: (windowMillis: Long) -> Boolean, val onAuthenticated: () -> Unit)

/** The room's way into the vault. */
@Composable
fun VaultButton(onOpen: () -> Unit, modifier: Modifier = Modifier) {
    NookQuietButton(text = stringResource(R.string.vault_open), onClick = onOpen, modifier = modifier)
}

/**
 * The vault (UX_SPEC.md 3.7): every photo, video, voice note and file kept on this phone, blurred until opened
 * (FR-MEDIA-3). Long press selects for a crypto-shredding delete; the viewer offers delete and export.
 */
@Composable
fun VaultScreen(viewModel: VaultViewModel, freshness: LockFreshness, onBack: () -> Unit) {
    val filter by viewModel.filter.collectAsStateWithLifecycle()
    val grid by viewModel.grid.collectAsStateWithLifecycle()
    val selected by viewModel.selected.collectAsStateWithLifecycle()
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    var open by remember { mutableStateOf<VaultEntry?>(null) }
    var confirmDelete by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val promptTitle = stringResource(R.string.vault_reauth_title)
    val openChecked: (VaultEntry) -> Unit = { entry ->
        scope.launch { if (freshEnough(freshness, context, promptTitle)) open = entry }
    }
    BackHandler(enabled = selected.isNotEmpty()) { viewModel.clearSelection() }
    Column(
        Modifier
            .fillMaxSize()
            .background(Nook.colors.background)
            .safeDrawingPadding()
            .padding(horizontal = Nook.spacing.md),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        Header(viewModel, onBack)
        Filters(filter, viewModel::setFilter)
        problem?.let { Problem(it, viewModel::dismissProblem) }
        if (selected.isNotEmpty()) SelectionBar(selected.size, viewModel::clearSelection) { confirmDelete = true }
        Grid(
            grid = grid,
            selected = selected,
            onOpen = { if (selected.isEmpty()) openChecked(it) else viewModel.toggleSelected(it) },
            onSelect = viewModel::toggleSelected,
            onMore = viewModel::loadMore,
            modifier = Modifier.weight(1f),
        )
    }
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
    open?.let { entry -> VaultViewer(entry, viewModel, onClose = { open = null }) }
}

@Composable
private fun Header(viewModel: VaultViewModel, onBack: () -> Unit) {
    val exportAllowed by viewModel.exportAllowed.collectAsStateWithLifecycle()
    var menu by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        NookQuietButton(text = stringResource(R.string.vault_back), onClick = onBack)
        Text(
            stringResource(R.string.vault_title),
            style = Nook.type.headline,
            color = Nook.colors.textPrimary,
            modifier = Modifier
                .weight(1f)
                .semantics { heading() },
        )
        Box {
            NookQuietButton(text = stringResource(R.string.vault_options), onClick = { menu = true })
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                Column(
                    Modifier.padding(horizontal = Nook.spacing.sm),
                    verticalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(R.string.vault_allow_export),
                            style = Nook.type.body,
                            color = Nook.colors.textPrimary,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Switch(checked = exportAllowed, onCheckedChange = viewModel::setExportAllowed)
                    }
                    Text(
                        stringResource(R.string.vault_allow_export_note),
                        style = Nook.type.caption,
                        color = Nook.colors.textSecondary,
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
    Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        Chip(stringResource(R.string.vault_both), filter.mine == null) { onChange(filter.copy(mine = null)) }
        Chip(stringResource(R.string.vault_sent), filter.mine == true) { onChange(filter.copy(mine = true)) }
        Chip(stringResource(R.string.vault_received), filter.mine == false) { onChange(filter.copy(mine = false)) }
    }
}

@Composable
private fun Chip(label: String, on: Boolean, onClick: () -> Unit) {
    FilterChip(selected = on, onClick = onClick, label = { Text(label, style = Nook.type.caption) })
}

@Composable
private fun Problem(code: ErrorCode, onDismiss: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(if (code == ErrorCode.STORAGE_LOCKED) R.string.vault_locked else R.string.vault_problem),
            style = Nook.type.caption,
            color = Nook.colors.danger,
            modifier = Modifier.weight(1f),
        )
        NookQuietButton(text = stringResource(R.string.vault_close), onClick = onDismiss)
    }
}

@Composable
private fun SelectionBar(count: Int, onClear: () -> Unit, onDelete: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            pluralStringResource(R.plurals.vault_selected, count, count),
            style = Nook.type.body,
            color = Nook.colors.textPrimary,
            modifier = Modifier.weight(1f),
        )
        NookQuietButton(text = stringResource(R.string.vault_cancel), onClick = onClear)
        NookQuietButton(text = stringResource(R.string.vault_delete), onClick = onDelete)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Grid(
    grid: VaultGrid,
    selected: Set<String>,
    onOpen: (VaultEntry) -> Unit,
    onSelect: (VaultEntry) -> Unit,
    onMore: () -> Unit,
    modifier: Modifier,
) {
    if (grid.entries.isEmpty() && !grid.loading) {
        Text(stringResource(R.string.vault_empty), style = Nook.type.body, color = Nook.colors.textSecondary)
        return
    }
    val state = rememberLazyGridState()
    // The next page loads as the last loaded row comes near the screen.
    LaunchedEffect(state, grid.entries.size) {
        snapshotFlow { state.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }
            .collect { last -> if (last >= grid.entries.size - PREFETCH) onMore() }
    }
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
                    .border(if (picked) SELECTED_BORDER else 0.dp, Nook.colors.us, TILE_SHAPE)
                    .combinedClickable(onClick = { onOpen(entry) }, onLongClick = { onSelect(entry) })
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

/** Fails closed: without a fresh lock or a successful prompt, nothing is decrypted. */
private suspend fun freshEnough(freshness: LockFreshness, context: Context, title: String): Boolean {
    if (freshness.isFresh(FRESH_WINDOW_MILLIS)) return true
    return reauthenticate(context, title).also { if (it) freshness.onAuthenticated() }
}

/** UX_SPEC.md 3.7 "fresh": the lock or a re-authentication within the last five minutes (ADR-069). */
internal const val FRESH_WINDOW_MILLIS = 5 * 60 * 1000L
private val TILE = 104.dp
private val SELECTED_BORDER = 3.dp
private val TILE_SHAPE = RoundedCornerShape(12.dp)
private const val PREFETCH = 12
