package nook.feature.stickers

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookDropdownMenu
import nook.core.designsystem.component.NookTextField
import nook.core.designsystem.secure.ProtectFromCapture
import nook.core.designsystem.theme.Nook
import nook.core.media.reauthenticate
import nook.core.stickers.StickerHash
import nook.core.stickers.builtin.BuiltInState
import nook.core.stickers.ui.StickerImage
import nook.core.storage.db.PackOrigin
import nook.core.storage.db.StickerRow

/**
 * The sticker tray (FR-STK-5, UX_SPEC.md "Sticker tray"): Recent, Favorites, then each pack, local tag search, and
 * a Locked chip that asks for biometrics before locked packs show (FR-STK-9). It is a panel inside the host screen's
 * window, never a window of its own, so that screen's capture protection covers it. Leaving the app relocks.
 *
 * [onSend] gets a tapped sticker; a sensitive one is revealed by the first tap and sent by the second.
 */
@Composable
fun StickerTray(
    viewModel: StickerTrayViewModel,
    onSend: (StickerHash) -> Unit,
    onCreate: () -> Unit,
    onManage: () -> Unit,
    onSaveToPack: (StickerHash) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tab by viewModel.tab.collectAsStateWithLifecycle()
    val packs by viewModel.packs.collectAsStateWithLifecycle()
    val stickers by viewModel.stickers.collectAsStateWithLifecycle()
    val unlocked by viewModel.unlocked.collectAsStateWithLifecycle()
    val builtIn by viewModel.builtIn.collectAsStateWithLifecycle()
    // A revealed sensitive sticker or an unlocked pack may be on screen: capture stays blocked while the tray is
    // open, whatever the phone's screenshot setting (ADR-059; security review M6A H1).
    ProtectFromCapture()
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.relock() }
    // Closing the tray (every send closes it) locks the locked packs again (security review M6A M1).
    DisposableEffect(viewModel) { onDispose { viewModel.relock() } }
    Column(
        modifier
            .fillMaxWidth()
            .height(TRAY_HEIGHT)
            .background(Nook.colors.surface, Nook.shapes.card)
            .padding(Nook.spacing.xs),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
        ) {
            SearchField(viewModel, Modifier.weight(1f))
            NookCompactButton(stringResource(R.string.stickers_create), onCreate)
            NookCompactButton(stringResource(R.string.stickers_manage), onManage)
            NookCompactButton(stringResource(R.string.stickers_close), onClose)
        }
        Tabs(tab, packs.map { it.id to it.name + if (it.locked) " \uD83D\uDD12" else "" }, unlocked, viewModel)
        (builtIn as? BuiltInState.Installing)?.let {
            Text(
                stringResource(R.string.stickers_preparing, it.done, it.total),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
            )
        }
        val packId = (tab as? TrayTab.Pack)?.id
        val editable = packs.firstOrNull { it.id == packId }?.origin?.let { it != PackOrigin.BuiltIn } == true
        Grid(stickers, viewModel, onSend, onSaveToPack, packId.takeIf { editable })
    }
}

@Composable
private fun SearchField(viewModel: StickerTrayViewModel, modifier: Modifier) {
    val state = rememberTextFieldState()
    LaunchedEffect(state) { snapshotFlow { state.text.toString() }.collect(viewModel::search) }
    NookTextField(
        state = state,
        label = stringResource(R.string.stickers_search),
        maxLength = MAX_QUERY,
        modifier = modifier
    )
}

@Composable
private fun Tabs(tab: TrayTab, packs: List<Pair<String, String>>, unlocked: Boolean, viewModel: StickerTrayViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val title = stringResource(R.string.stickers_unlock_title)
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs)
    ) {
        Chip(stringResource(R.string.stickers_recents), tab == TrayTab.Recents) { viewModel.select(TrayTab.Recents) }
        Chip(
            stringResource(R.string.stickers_favorites),
            tab == TrayTab.Favorites
        ) { viewModel.select(TrayTab.Favorites) }
        packs.forEach { (id, name) -> Chip(name, tab == TrayTab.Pack(id)) { viewModel.select(TrayTab.Pack(id)) } }
        // The chip says nothing about whether any locked pack exists (STICKERS.md section 5 rule 3).
        Chip(stringResource(R.string.stickers_locked), unlocked) {
            if (unlocked) {
                viewModel.relock()
            } else {
                scope.launch { if (reauthenticate(context, title)) viewModel.unlock() }
            }
        }
    }
}

@Composable
private fun Chip(label: String, selected: Boolean, onClick: () -> Unit) {
    FilterChip(selected = selected, onClick = onClick, label = { Text(label, style = Nook.type.label, maxLines = 1) })
}

@Composable
private fun Grid(
    stickers: List<StickerRow>,
    viewModel: StickerTrayViewModel,
    onSend: (StickerHash) -> Unit,
    onSaveToPack: (StickerHash) -> Unit,
    editablePack: String?,
) {
    if (stickers.isEmpty()) {
        Box(Modifier.fillMaxWidth().padding(Nook.spacing.md), contentAlignment = Alignment.Center) {
            Text(stringResource(R.string.stickers_empty), style = Nook.type.body, color = Nook.colors.textSecondary)
        }
        return
    }
    LazyVerticalGrid(columns = GridCells.Adaptive(CELL), modifier = Modifier.fillMaxWidth()) {
        items(stickers, key = { StickerHash(it.hash).hex }) { row ->
            Cell(row, viewModel, onSend, onSaveToPack, editablePack)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Cell(
    row: StickerRow,
    viewModel: StickerTrayViewModel,
    onSend: (StickerHash) -> Unit,
    onSaveToPack: (StickerHash) -> Unit,
    editablePack: String?,
) {
    val hash = remember(row) { StickerHash(row.hash) }
    var revealed by remember(row) { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val description = stringResource(if (row.sensitive) R.string.stickers_sensitive else R.string.stickers_send_one)
    Box(
        Modifier
            .padding(Nook.spacing.xxs)
            .combinedClickable(
                enabled = row.hasFile,
                onLongClick = { menu = true },
                onClick = {
                    if (row.sensitive && !revealed) revealed = true else onSend(hash)
                },
            ),
    ) {
        StickerImage(
            hash = hash,
            cache = viewModel.cache,
            budget = viewModel.cache.trayBudget,
            animated = row.animated,
            size = CELL_IMAGE,
            sensitive = row.sensitive,
            revealed = revealed,
            description = description,
        )
        NookDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            val favorite = if (row.favorite) R.string.stickers_unfavorite else R.string.stickers_favorite
            Item(favorite) { viewModel.setFavorite(hash, !row.favorite).also { menu = false } }
            Item(R.string.stickers_add_to_pack) { onSaveToPack(hash).also { menu = false } }
            if (editablePack != null) {
                Item(
                    R.string.stickers_remove_from_pack
                ) { viewModel.removeFromPack(editablePack, hash).also { menu = false } }
            }
        }
    }
}

@Composable
private fun Item(label: Int, onClick: () -> Unit) {
    DropdownMenuItem(text = { Text(stringResource(label), style = Nook.type.body) }, onClick = onClick)
}

private val TRAY_HEIGHT = 340.dp
private val CELL = 80.dp
private val CELL_IMAGE = 72.dp
private const val MAX_QUERY = 32
