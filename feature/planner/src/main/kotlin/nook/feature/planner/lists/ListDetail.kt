package nook.feature.planner.lists

import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import nook.core.common.error.ErrorCode
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookDropdownMenu
import nook.core.designsystem.component.NookEmptyState
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookTextField
import nook.core.designsystem.component.NookTopBar
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.feature.planner.R
import nook.feature.planner.countdown.rememberReduceMotion

/** Callbacks of one list's items, so rows do not hold the view model. */
private class EntryActions(
    val toggle: (ListEntry) -> Unit,
    val edit: (ListEntry) -> Unit,
    val move: (ListEntry, Int) -> Unit,
    val remove: (ListEntry) -> Unit,
)

/**
 * One list (UX_SPEC.md 3.12, ADR-094): its items in order with a check each, an options menu per item (change,
 * move up, move down, remove; also on a long press, and as TalkBack actions), and the field to add an item pinned at
 * the bottom, where the keyboard's Done adds it and keeps the keyboard open for the next. Changing an item reuses
 * that field. The top bar's menu renames or deletes the list.
 */
@Composable
internal fun ListDetail(
    list: SharedListView,
    canAdd: Boolean,
    viewModel: ListsViewModel,
    problem: ErrorCode?,
    onBack: () -> Unit,
) {
    var renaming by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    // The item being changed in the bottom field, by identifier; null: the field adds a new item.
    var editing by rememberSaveable { mutableStateOf<String?>(null) }
    val field = rememberTextFieldState()
    // An item the partner removed while it was being changed: the field goes back to adding.
    val editedEntry = editing?.let { id -> list.entries.firstOrNull { it.id.text == id } }
    val actions = EntryActions(
        toggle = { viewModel.setChecked(it.id, !it.checked) },
        edit = {
            editing = it.id.text
            field.setTextAndPlaceCursorAtEnd(it.text)
        },
        move = { entry, step -> viewModel.move(list.id, entry.id, step) },
        remove = { viewModel.removeEntry(it.id) },
    )
    Column(Modifier.fillMaxSize().background(Nook.colors.background).imePadding()) {
        NookTopBar(
            title = list.name,
            subtitle = progressText(list),
            onBack = onBack,
            backLabel = stringResource(R.string.lists_back),
            actions = { ListMenu(onRename = { renaming = true }, onDelete = { confirmDelete = true }) },
        )
        ProblemBanner(problem, viewModel::dismissProblem)
        if (renaming) {
            RenameRow(list, viewModel, onDone = { renaming = false })
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
            if (list.entries.isEmpty()) {
                NookEmptyState(
                    headline = stringResource(R.string.lists_list_empty_headline),
                    caption = stringResource(R.string.lists_list_empty_caption),
                    motifDescription = stringResource(R.string.lists_empty_motif),
                )
            } else {
                Entries(list, actions)
            }
        }
        BottomField(
            field = field,
            editing = editedEntry,
            canAdd = canAdd,
            onSubmit = { text ->
                val entry = editedEntry
                if (entry != null) {
                    viewModel.editEntry(entry.id, text) {
                        editing = null
                        field.clearText()
                    }
                } else {
                    viewModel.addEntry(list.id, text) { field.clearText() }
                }
            },
            onCancelEdit = {
                editing = null
                field.clearText()
            },
        )
    }
    if (confirmDelete) {
        NookConfirmDialog(
            title = stringResource(R.string.lists_delete_title),
            body = stringResource(R.string.lists_delete_body),
            confirmText = stringResource(R.string.lists_delete_confirm),
            dismissText = stringResource(R.string.lists_delete_cancel),
            onConfirm = {
                confirmDelete = false
                viewModel.deleteList(list.id, onDone = onBack)
            },
            onDismiss = { confirmDelete = false },
            danger = true,
        )
    }
}

@Composable
private fun ListMenu(onRename: () -> Unit, onDelete: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        NookIconButton(
            icon = NookIcons.More,
            label = stringResource(R.string.lists_options),
            onClick = { open = true },
        )
        NookDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            MenuItem(R.string.lists_rename) {
                open = false
                onRename()
            }
            MenuItem(R.string.lists_delete, danger = true) {
                open = false
                onDelete()
            }
        }
    }
}

@Composable
private fun MenuItem(label: Int, danger: Boolean = false, onClick: () -> Unit) {
    DropdownMenuItem(
        text = {
            Text(
                stringResource(label),
                style = Nook.type.body,
                color = if (danger) Nook.colors.danger else Nook.colors.textPrimary,
            )
        },
        onClick = onClick,
        modifier = Modifier.heightIn(min = Nook.spacing.minTouchTarget),
    )
}

@Composable
private fun RenameRow(list: SharedListView, viewModel: ListsViewModel, onDone: () -> Unit) {
    val name = rememberTextFieldState(list.name)
    var invalid by remember { mutableStateOf<ListTextProblem?>(null) }
    val save = {
        val problemNow = ListText.nameProblem(name.text.toString().trim())
        invalid = problemNow
        if (problemNow == null) viewModel.renameList(list.id, name.text.toString(), onDone)
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs)) {
        NookTextField(
            state = name,
            label = stringResource(R.string.lists_new_name),
            maxLength = ListText.MAX_NAME_CHARS * 2,
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Done,
            onImeAction = save,
            modifier = Modifier.fillMaxWidth(),
        )
        invalid?.let { TextProblem(it) }
        Row(
            Modifier.fillMaxWidth().padding(top = Nook.spacing.xs),
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs, Alignment.End),
        ) {
            NookQuietButton(text = stringResource(R.string.lists_rename_cancel), onClick = onDone)
            NookCompactButton(text = stringResource(R.string.lists_rename_save), onClick = save)
        }
    }
}

@Composable
private fun Entries(list: SharedListView, actions: EntryActions) {
    val reduceMotion = rememberReduceMotion()
    val millis = Nook.motion.mediumMillis
    LazyColumn(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
        itemsIndexed(list.entries, key = { _, entry -> entry.id.text }) { index, entry ->
            val motion = if (reduceMotion) {
                Modifier.animateItem(fadeInSpec = null, placementSpec = null, fadeOutSpec = null)
            } else {
                Modifier.animateItem(
                    fadeInSpec = tween(millis),
                    placementSpec = tween(millis),
                    fadeOutSpec = tween(millis),
                )
            }
            EntryRow(
                entry = entry,
                first = index == 0,
                last = index == list.entries.lastIndex,
                actions = actions,
                modifier = motion.widthIn(max = PAGE_MAX_WIDTH),
            )
        }
        if (list.truncated) {
            item(key = "truncated") {
                Text(
                    pluralStringResource(R.plurals.lists_truncated, list.entries.size, list.entries.size),
                    style = Nook.type.caption,
                    color = Nook.colors.textSecondary,
                    modifier = Modifier.widthIn(max = PAGE_MAX_WIDTH).padding(Nook.spacing.md),
                )
            }
        }
    }
}

/**
 * One item: a tap toggles its check (TalkBack: a checkbox with its text), a long press or the options button opens
 * its menu, and the menu's actions are also TalkBack custom actions, so moving needs no drag.
 */
@Composable
private fun EntryRow(entry: ListEntry, first: Boolean, last: Boolean, actions: EntryActions, modifier: Modifier) {
    var menu by remember { mutableStateOf(false) }
    val state = stringResource(if (entry.checked) R.string.lists_item_checked else R.string.lists_item_unchecked)
    val upLabel = stringResource(R.string.lists_item_up)
    val downLabel = stringResource(R.string.lists_item_down)
    val editLabel = stringResource(R.string.lists_item_edit)
    val removeLabel = stringResource(R.string.lists_item_delete)
    Row(
        modifier.fillMaxWidth().padding(horizontal = Nook.spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier
                .weight(1f)
                .heightIn(min = ROW_MIN_HEIGHT)
                .clip(Nook.shapes.input)
                .combinedClickable(
                    role = Role.Checkbox,
                    onClick = { actions.toggle(entry) },
                    onLongClick = { menu = true },
                )
                .semantics(mergeDescendants = true) {
                    role = Role.Checkbox
                    toggleableState = ToggleableState(entry.checked)
                    stateDescription = state
                    customActions = buildList {
                        add(CustomAccessibilityAction(editLabel) { actions.edit(entry).let { true } })
                        if (!first) add(CustomAccessibilityAction(upLabel) { actions.move(entry, -1).let { true } })
                        if (!last) add(CustomAccessibilityAction(downLabel) { actions.move(entry, 1).let { true } })
                        add(CustomAccessibilityAction(removeLabel) { actions.remove(entry).let { true } })
                    }
                }
                .padding(horizontal = Nook.spacing.sm, vertical = Nook.spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
        ) {
            CheckMark(entry.checked)
            Text(
                entry.text,
                style = Nook.type.body,
                color = if (entry.checked) Nook.colors.textSecondary else Nook.colors.textPrimary,
                textDecoration = if (entry.checked) TextDecoration.LineThrough else null,
                modifier = Modifier.weight(1f),
            )
        }
        Box {
            NookIconButton(
                icon = NookIcons.More,
                label = stringResource(R.string.lists_item_options),
                onClick = { menu = true },
                tint = Nook.colors.textSecondary,
            )
            NookDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                val pick = { action: () -> Unit ->
                    menu = false
                    action()
                }
                MenuItem(R.string.lists_item_edit) { pick { actions.edit(entry) } }
                if (!first) MenuItem(R.string.lists_item_up) { pick { actions.move(entry, -1) } }
                if (!last) MenuItem(R.string.lists_item_down) { pick { actions.move(entry, 1) } }
                MenuItem(R.string.lists_item_delete, danger = true) { pick { actions.remove(entry) } }
            }
        }
    }
}

/** The check box drawn with tokens: an outlined rounded square, filled with a check when done. */
@Composable
private fun CheckMark(checked: Boolean) {
    val shape = Nook.shapes.input
    Box(
        Modifier
            .size(CHECK_SIZE)
            .clip(shape)
            .then(
                if (checked) {
                    Modifier.background(Nook.colors.us)
                } else {
                    Modifier.border(CHECK_BORDER, Nook.colors.textSecondary, shape)
                },
            ),
        contentAlignment = Alignment.Center,
    ) {
        if (checked) NookIcon(NookIcons.Check, tint = Nook.colors.onAccent, size = CHECK_ICON)
    }
}

/**
 * The field pinned at the bottom: adds an item (Done on the keyboard, or the add button), or, while [editing] is
 * set, saves that item's new text. Typed text is checked with [ListText] before anything is written.
 */
@Composable
private fun BottomField(
    field: TextFieldState,
    editing: ListEntry?,
    canAdd: Boolean,
    onSubmit: (String) -> Unit,
    onCancelEdit: () -> Unit,
) {
    var invalid by remember { mutableStateOf<ListTextProblem?>(null) }
    val enabled = editing != null || canAdd
    val submit = {
        val text = field.text.toString().trim()
        val problemNow = ListText.itemProblem(text)
        // An empty field on Done is not a mistake worth a message: nothing happens.
        invalid = problemNow?.takeIf { it != ListTextProblem.Empty }
        if (problemNow == null && enabled) onSubmit(text)
    }
    Column(
        Modifier
            .fillMaxWidth()
            .background(Nook.colors.surface)
            .navigationBarsPadding()
            .padding(horizontal = Nook.spacing.sm, vertical = Nook.spacing.xs),
    ) {
        if (!enabled) {
            Text(
                stringResource(R.string.lists_full),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
                modifier = Modifier.padding(bottom = Nook.spacing.xxs),
            )
        }
        invalid?.let { TextProblem(it) }
        Row(verticalAlignment = Alignment.CenterVertically) {
            NookTextField(
                state = field,
                label = stringResource(if (editing != null) R.string.lists_edit_label else R.string.lists_add_label),
                maxLength = ListText.MAX_ITEM_CHARS * 2,
                keyboardType = KeyboardType.Text,
                imeAction = ImeAction.Done,
                onImeAction = submit,
                modifier = Modifier.weight(1f),
            )
            if (editing != null) {
                NookIconButton(
                    icon = NookIcons.Close,
                    label = stringResource(R.string.lists_edit_cancel),
                    onClick = onCancelEdit,
                )
            }
            NookIconButton(
                icon = if (editing != null) NookIcons.Check else NookIcons.Send,
                label = stringResource(if (editing != null) R.string.lists_edit_save else R.string.lists_add),
                onClick = submit,
                enabled = enabled,
                tint = Nook.colors.us,
            )
        }
    }
}

private val ROW_MIN_HEIGHT = 56.dp
private val CHECK_SIZE = 24.dp
private val CHECK_ICON = 18.dp
private val CHECK_BORDER = 2.dp
