package nook.feature.stickers

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import nook.core.designsystem.component.NookDangerButton
import nook.core.designsystem.component.NookDropdownMenu
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookTextField
import nook.core.designsystem.secure.ProtectFromCapture
import nook.core.designsystem.theme.Nook
import nook.core.media.reauthenticate
import nook.core.stickers.StickerHash
import nook.core.stickers.StickerLibrary
import nook.core.stickers.StickerLimits
import nook.core.stickers.ui.StickerImage
import nook.core.storage.db.PackOrigin
import nook.core.storage.db.PackRow

/**
 * The pack manager (FR-STK-6) as a full screen. Packs are reordered with Move up and Move down (an accessible
 * equivalent of dragging, ADR-070); stickers inside a pack are multi-selected for move, copy, remove and delete.
 * Capture is blocked while it is open: covers and stickers may be private.
 */
@Composable
fun PackManager(viewModel: PackManagerViewModel, onBack: () -> Unit) {
    ProtectFromCapture()
    val packs by viewModel.packs.collectAsStateWithLifecycle()
    val open by viewModel.open.collectAsStateWithLifecycle()
    val deleted by viewModel.deleted.collectAsStateWithLifecycle()
    val failed by viewModel.failed.collectAsStateWithLifecycle()
    val usage by viewModel.usage.collectAsStateWithLifecycle()
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { viewModel.relock() }
    DisposableEffect(viewModel) { onDispose { viewModel.relock() } }
    Column(
        Modifier.fillMaxSize().background(Nook.colors.background).safeDrawingPadding().padding(Nook.spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            NookQuietButton(
                stringResource(R.string.stickers_back),
                { if (open != null) viewModel.openPack(null) else onBack() }
            )
            Text(
                stringResource(R.string.stickers_packs),
                style = Nook.type.title,
                color = Nook.colors.textPrimary,
                modifier = Modifier.weight(1f),
            )
        }
        usage?.let {
            val stickers = pluralStringResource(R.plurals.stickers_usage_stickers, it.stickers, it.stickers)
            Caption(stickers + " " + pluralStringResource(R.plurals.stickers_usage_packs, it.packs, it.packs))
        }
        deleted?.let { UndoBar(viewModel) }
        if (failed) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Caption(stringResource(R.string.stickers_failed)) }
                NookQuietButton(stringResource(R.string.stickers_close), viewModel::dismissFailure)
            }
        }
        val pack = packs.firstOrNull { it.id == open }
        if (pack == null) PackList(packs, viewModel) else PackDetail(pack, packs, viewModel)
    }
}

@Composable
private fun UndoBar(viewModel: PackManagerViewModel) {
    LaunchedEffect(Unit) {
        delay(StickerLibrary.UNDO_MILLIS)
        viewModel.forgetDeleted()
    }
    Row(
        Modifier.fillMaxWidth().background(Nook.colors.surfaceRaised, Nook.shapes.card).padding(Nook.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.stickers_pack_deleted),
            style = Nook.type.body,
            color = Nook.colors.textPrimary,
            modifier = Modifier.weight(1f),
        )
        NookQuietButton(stringResource(R.string.stickers_undo_delete), viewModel::undoDelete)
    }
}

@Composable
private fun PackList(packs: List<PackRow>, viewModel: PackManagerViewModel) {
    val name = rememberTextFieldState()
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        NookTextField(
            name,
            stringResource(R.string.stickers_pack_name),
            StickerLimits.MAX_PACK_NAME_CHARS,
            Modifier.weight(1f)
        )
        NookPrimaryButton(stringResource(R.string.stickers_new_pack), {
            val typed = name.text.toString().trim()
            if (typed.isNotEmpty()) viewModel.create(typed).also { name.setTextAndPlaceCursorAtEnd("") }
        })
    }
    LazyColumn(verticalArrangement = Arrangement.spacedBy(Nook.spacing.xxs)) {
        items(packs, key = { it.id }) { pack ->
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(Nook.colors.surface, Nook.shapes.card)
                    .clickable { viewModel.openPack(pack.id) }
                    .padding(Nook.spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
            ) {
                Cover(pack, viewModel)
                Column(Modifier.weight(1f)) {
                    Text(
                        pack.name + if (pack.locked) " \uD83D\uDD12" else "",
                        style = Nook.type.body,
                        color = Nook.colors.textPrimary
                    )
                    Caption(describe(pack))
                }
                NookQuietButton(stringResource(R.string.stickers_move_up), { viewModel.move(pack.id, -1) })
                NookQuietButton(stringResource(R.string.stickers_move_down), { viewModel.move(pack.id, 1) })
            }
        }
    }
}

@Composable
private fun describe(pack: PackRow): String {
    val kind = when {
        pack.animatedCount == 0 -> R.string.stickers_kind_static
        pack.animatedCount == pack.count -> R.string.stickers_kind_animated
        else -> R.string.stickers_kind_mixed
    }
    val parts = listOfNotNull(
        pluralStringResource(R.plurals.stickers_count, pack.count, pack.count),
        stringResource(kind),
        stringResource(R.string.stickers_origin_builtin).takeIf { pack.origin == PackOrigin.BuiltIn },
    )
    return parts.joinToString(" · ")
}

@Composable
private fun Cover(pack: PackRow, viewModel: PackManagerViewModel) {
    val cover = pack.coverHash
    if (cover == null || cover.size != StickerHash.SIZE) {
        Box(Modifier.size(COVER).background(Nook.colors.surfaceRaised, Nook.shapes.card))
        return
    }
    StickerImage(
        hash = remember(cover) { StickerHash(cover) },
        cache = viewModel.cache,
        budget = viewModel.cache.trayBudget,
        animated = false,
        size = COVER,
        // A locked pack's cover could be private, and a sensitive cover is: never shown as a picture in the list.
        sensitive = pack.locked || pack.coverSensitive == true,
        revealed = false,
    )
}

@Composable
private fun PackDetail(pack: PackRow, packs: List<PackRow>, viewModel: PackManagerViewModel) {
    val editable = pack.origin != PackOrigin.BuiltIn
    val members by viewModel.members.collectAsStateWithLifecycle()
    val selection by viewModel.selection.collectAsStateWithLifecycle()
    val others = packs.filter { it.id != pack.id && it.origin != PackOrigin.BuiltIn }
    val copySuffix = stringResource(R.string.stickers_copy_suffix, pack.name)
    if (editable) RenameRow(pack, viewModel)
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs)
    ) {
        if (editable) LockButton(pack, viewModel)
        NookQuietButton(
            stringResource(R.string.stickers_duplicate),
            { viewModel.duplicate(pack.id, copySuffix.take(StickerLimits.MAX_PACK_NAME_CHARS)) }
        )
        if (editable) PackMenu(stringResource(R.string.stickers_merge_into), others) { viewModel.merge(pack.id, it) }
        NookDangerButton(stringResource(R.string.stickers_delete_pack), { viewModel.delete(pack.id) })
    }
    if (selection.isNotEmpty()) SelectionActions(pack, editable, selection, others, viewModel)
    LazyVerticalGrid(columns = GridCells.Adaptive(CELL), modifier = Modifier.fillMaxWidth()) {
        items(members, key = { StickerHash(it.hash).hex }) { row ->
            val hash = remember(row) { StickerHash(row.hash) }
            val chosen = hash in selection
            Box(
                Modifier
                    .padding(Nook.spacing.xxs)
                    .border(if (chosen) 3.dp else 0.dp, Nook.colors.mine, Nook.shapes.card)
                    .clickable { viewModel.toggle(hash) },
            ) {
                StickerImage(
                    hash = hash,
                    cache = viewModel.cache,
                    budget = viewModel.cache.trayBudget,
                    animated = row.animated,
                    size = CELL_IMAGE,
                    sensitive = row.sensitive,
                    revealed = false,
                )
            }
        }
    }
}

@Composable
private fun RenameRow(pack: PackRow, viewModel: PackManagerViewModel) {
    val name = rememberTextFieldState(pack.name)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        NookTextField(
            name,
            stringResource(R.string.stickers_pack_name),
            StickerLimits.MAX_PACK_NAME_CHARS,
            Modifier.weight(1f)
        )
        NookQuietButton(
            stringResource(R.string.stickers_rename),
            { viewModel.rename(pack.id, name.text.toString().trim()) }
        )
    }
}

/** Locking is free; unlocking a pack asks for biometrics first (FR-STK-9). */
@Composable
private fun LockButton(pack: PackRow, viewModel: PackManagerViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val title = stringResource(R.string.stickers_unlock_title)
    if (pack.locked) {
        NookQuietButton(stringResource(R.string.stickers_unlock_pack), {
            scope.launch { if (reauthenticate(context, title)) viewModel.setLocked(pack.id, false) }
        })
    } else {
        NookQuietButton(stringResource(R.string.stickers_lock_pack), { viewModel.setLocked(pack.id, true) })
    }
}

@Composable
private fun SelectionActions(
    pack: PackRow,
    editable: Boolean,
    selection: Set<StickerHash>,
    others: List<PackRow>,
    viewModel: PackManagerViewModel,
) {
    Caption(pluralStringResource(R.plurals.stickers_selected, selection.size, selection.size))
    Row(
        Modifier.horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs)
    ) {
        val single = selection.singleOrNull()
        if (editable && single != null) {
            NookQuietButton(stringResource(R.string.stickers_set_cover), { viewModel.setCover(pack.id, single) })
            NookQuietButton(stringResource(R.string.stickers_move_up), { viewModel.moveSticker(pack.id, single, -1) })
            NookQuietButton(stringResource(R.string.stickers_move_down), { viewModel.moveSticker(pack.id, single, 1) })
        }
        PackMenu(stringResource(R.string.stickers_copy_to), others) { viewModel.copySelected(it) }
        if (editable) {
            PackMenu(stringResource(R.string.stickers_move_to), others) { viewModel.moveSelected(pack.id, it) }
            NookQuietButton(stringResource(R.string.stickers_remove_from_pack), { viewModel.removeSelected(pack.id) })
        }
        NookDangerButton(stringResource(R.string.stickers_delete_sticker), viewModel::deleteSelected)
    }
}

@Composable
private fun PackMenu(label: String, packs: List<PackRow>, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        NookQuietButton(label, { open = true }, enabled = packs.isNotEmpty())
        NookDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            packs.forEach { pack ->
                DropdownMenuItem(
                    text = { Text(pack.name, style = Nook.type.body) },
                    onClick = {
                        open = false
                        onPick(pack.id)
                    },
                )
            }
        }
    }
}

@Composable
private fun Caption(text: String) {
    Text(text, style = Nook.type.caption, color = Nook.colors.textSecondary)
}

private val COVER = 48.dp
private val CELL = 80.dp
private val CELL_IMAGE = 72.dp
