package nook.feature.planner.lists

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import nook.core.common.error.ErrorCode
import nook.core.designsystem.component.NookBanner
import nook.core.designsystem.component.NookChevron
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookEmptyState
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookTextField
import nook.core.designsystem.component.NookTopBar
import nook.core.designsystem.theme.Nook
import nook.core.protocol.chat.MessageId
import nook.feature.planner.R

/**
 * Shared lists (UX_SPEC.md 3.12, FR-LD-9, ADR-094): every list with how much of it is done; New opens a panel to
 * name one or start from a template; a tap opens the list. Both partners see and change the same lists. The panel
 * and a list open in place of the overview, and Back returns to it.
 */
@Composable
fun ListsScreen(viewModel: ListsViewModel, onBack: () -> Unit) {
    val ui by viewModel.state.collectAsStateWithLifecycle()
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    // Null: the overview. NEW: the new-list panel. Otherwise the identifier of the open list.
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    val close = {
        viewModel.dismissProblem()
        open = null
    }
    val current = open
    when {
        current == NEW -> {
            BackHandler {
                viewModel.abandonNewList()
                close()
            }
            NewListPanel(
                viewModel = viewModel,
                canAdd = ui.snapshot.canAddList,
                problem = problem,
                onCreated = { open = it.text },
                onClose = {
                    viewModel.abandonNewList()
                    close()
                },
            )
        }
        current != null -> {
            val list = MessageId.parse(current)?.let(ui.snapshot::list)
            if (list == null) {
                // Not in the snapshot: just created (the next snapshot brings it), or deleted here or on the partner's
                // phone while open. Back to the overview unless it shows up within a moment.
                Box(Modifier.fillMaxSize().background(Nook.colors.background))
                LaunchedEffect(current) {
                    delay(MISSING_GRACE_MILLIS)
                    close()
                }
                return
            }
            BackHandler(onBack = close)
            ListDetail(
                list = list,
                canAdd = ui.snapshot.canAddEntry(list),
                viewModel = viewModel,
                problem = problem,
                onBack = close,
            )
        }
        else -> Overview(ui, problem, viewModel, onBack = onBack, onOpen = { open = it })
    }
}

@Composable
private fun Overview(
    ui: ListsUi,
    problem: ErrorCode?,
    viewModel: ListsViewModel,
    onBack: () -> Unit,
    onOpen: (String) -> Unit,
) {
    val lists = ui.snapshot.lists
    Column(Modifier.fillMaxSize().background(Nook.colors.background)) {
        NookTopBar(
            title = stringResource(R.string.lists_title),
            onBack = onBack,
            backLabel = stringResource(R.string.lists_back),
            actions = {
                if (ui.snapshot.canAddList && lists.isNotEmpty()) {
                    NookCompactButton(
                        text = stringResource(R.string.lists_new),
                        onClick = { onOpen(NEW) },
                        modifier = Modifier.padding(end = Nook.spacing.xs),
                    )
                }
            },
        )
        ProblemBanner(problem, viewModel::dismissProblem)
        if (ui.loaded && lists.isEmpty()) {
            NookEmptyState(
                headline = stringResource(R.string.lists_empty_headline),
                caption = stringResource(R.string.lists_empty_caption),
                motifDescription = stringResource(R.string.lists_empty_motif),
                action = stringResource(R.string.lists_empty_action),
                onAction = { onOpen(NEW) },
            )
            return@Column
        }
        LazyColumn(
            Modifier.fillMaxSize().navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            items(lists, key = { it.id.text }) { list ->
                NookListRow(
                    title = list.name,
                    supporting = progressText(list),
                    onClick = { onOpen(list.id.text) },
                    trailing = { NookChevron() },
                    modifier = Modifier.widthIn(max = PAGE_MAX_WIDTH).padding(horizontal = Nook.spacing.xs),
                )
            }
            item(key = "footer") {
                Text(
                    text = stringResource(R.string.lists_footer),
                    style = Nook.type.caption,
                    color = Nook.colors.textSecondary,
                    modifier = Modifier.widthIn(max = PAGE_MAX_WIDTH).padding(Nook.spacing.lg),
                )
            }
        }
    }
}

/** "3 of 12 done", or "No items yet". */
@Composable
internal fun progressText(list: SharedListView): String = if (list.entries.isEmpty()) {
    stringResource(R.string.lists_progress_empty)
} else {
    pluralStringResource(R.plurals.lists_progress, list.entries.size, list.done, list.entries.size)
}

/**
 * Naming a new list, or starting one from a template (COUPLE_FEATURES.md D1). Templates are bundled strings: their
 * items are read here, in this phone's language, and copied into the new list.
 */
@Composable
private fun NewListPanel(
    viewModel: ListsViewModel,
    canAdd: Boolean,
    problem: ErrorCode?,
    onCreated: (MessageId) -> Unit,
    onClose: () -> Unit,
) {
    val name = rememberTextFieldState()
    var invalid by rememberSaveable { mutableStateOf<ListTextProblem?>(null) }
    val create = {
        val problemNow = ListText.nameProblem(name.text.toString().trim())
        invalid = problemNow
        if (problemNow == null && canAdd) viewModel.createList(name.text.toString(), emptyList(), onCreated)
    }
    Column(Modifier.fillMaxSize().background(Nook.colors.background).imePadding()) {
        NookTopBar(
            title = stringResource(R.string.lists_new_title),
            onBack = onClose,
            backLabel = stringResource(R.string.lists_back),
        )
        ProblemBanner(problem, viewModel::dismissProblem)
        if (!canAdd) ProblemBanner(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, onDismiss = null)
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = Nook.spacing.md),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = PAGE_MAX_WIDTH).fillMaxWidth()) {
                NookTextField(
                    state = name,
                    label = stringResource(R.string.lists_new_name),
                    maxLength = ListText.MAX_NAME_CHARS * 2,
                    keyboardType = KeyboardType.Text,
                    imeAction = ImeAction.Done,
                    onImeAction = create,
                    modifier = Modifier.fillMaxWidth(),
                )
                invalid?.let { TextProblem(it) }
                NookPrimaryButton(
                    text = stringResource(R.string.lists_new_create),
                    onClick = create,
                    enabled = canAdd,
                    modifier = Modifier.fillMaxWidth().padding(vertical = Nook.spacing.md),
                )
                NookGroup(
                    header = stringResource(R.string.lists_new_templates),
                    footer = stringResource(R.string.lists_new_templates_footer),
                ) {
                    ListTemplate.entries.forEach { template ->
                        val title = stringResource(template.title)
                        val items = stringArrayResource(template.items)
                        val start = { viewModel.createList(title, items.toList(), onCreated) }
                        NookListRow(
                            title = title,
                            supporting = stringResource(template.hint),
                            onClick = start.takeIf { canAdd },
                            trailing = { NookChevron() },
                        )
                    }
                }
            }
        }
    }
}

/** Why typed text was not accepted, under its field. */
@Composable
internal fun TextProblem(problem: ListTextProblem) {
    Text(
        text = stringResource(
            if (problem == ListTextProblem.Empty) R.string.lists_problem_empty else R.string.lists_problem_text,
        ),
        style = Nook.type.caption,
        color = Nook.colors.danger,
        modifier = Modifier.padding(top = Nook.spacing.xxs),
    )
}

/** The last failed write as calm copy, with OK to dismiss it ([onDismiss] null: no button). */
@Composable
internal fun ProblemBanner(code: ErrorCode?, onDismiss: (() -> Unit)?) {
    code ?: return
    NookBanner(
        text = problemText(code),
        modifier = Modifier.padding(horizontal = Nook.spacing.md),
        action = onDismiss?.let { stringResource(R.string.lists_problem_dismiss) },
        onAction = onDismiss,
    )
}

@Composable
private fun problemText(code: ErrorCode): String = stringResource(
    when (code) {
        ErrorCode.PROTOCOL_INVALID_FIELD -> R.string.lists_problem_text
        ErrorCode.PLATFORM_RESOURCE_EXHAUSTED -> R.string.lists_problem_full
        ErrorCode.STORAGE_NOT_FOUND -> R.string.lists_problem_gone
        ErrorCode.STORAGE_LOCKED -> R.string.lists_problem_locked
        else -> R.string.lists_problem_other
    },
)

private const val NEW = "new"
private const val MISSING_GRACE_MILLIS = 1_500L
internal val PAGE_MAX_WIDTH = 560.dp
