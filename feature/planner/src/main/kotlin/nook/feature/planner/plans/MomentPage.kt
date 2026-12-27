package nook.feature.planner.plans

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import nook.core.common.result.Outcome
import nook.core.designsystem.component.NookBanner
import nook.core.designsystem.component.NookChevron
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookDangerButton
import nook.core.designsystem.component.NookDialog
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.component.NookMessageField
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookTextField
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.media.BlurredPreview
import nook.core.media.VaultCursor
import nook.core.media.VaultEntry
import nook.core.protocol.chat.MessageId
import nook.core.shared.Entry
import nook.feature.planner.R
import nook.feature.planner.countdown.currentLocale
import nook.feature.planner.dates.DateProblem
import nook.feature.planner.story.Milestone
import nook.feature.planner.story.MilestoneCheck
import nook.feature.planner.story.MilestoneSource
import nook.feature.planner.story.StoryLimits
import nook.feature.planner.story.StoryUi
import nook.feature.planner.story.StoryViewModel
import java.time.LocalDate

/**
 * A moment of Our story, new ([id] empty) or opened from the timeline: title, day, an optional note and an optional
 * vault photo by reference (never copied). The day picker and the photo picker inherit the secure flag (ADR-059).
 */
@Composable
internal fun MomentPage(viewModel: StoryViewModel, ui: StoryUi, id: String, onClose: () -> Unit) {
    val existing = ui.shown.firstOrNull { it.id.text == id }
    if (id.isNotEmpty() && existing == null) {
        // Removed by the partner, or beyond the loaded pages after a restore of state: back to the timeline.
        LaunchedEffect(ui.loaded) { if (ui.loaded) onClose() }
        return
    }
    MomentEditor(viewModel, existing, onClose)
}

@Composable
private fun MomentEditor(viewModel: StoryViewModel, existing: Entry<Milestone>?, onClose: () -> Unit) {
    val locale = currentLocale()
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    val moment = existing?.value
    val title = rememberTextFieldState(moment?.title.orEmpty())
    val note = rememberTextFieldState(moment?.note.orEmpty())
    var epochDay by rememberSaveable { mutableStateOf((moment?.day ?: viewModel.today()).toEpochDay()) }
    var photoText by rememberSaveable { mutableStateOf(moment?.photo?.text) }
    var invalid by rememberSaveable { mutableStateOf<DateProblem?>(null) }
    var pickingDay by rememberSaveable { mutableStateOf(false) }
    var pickingPhoto by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf(false) }
    val newIdText = rememberSaveable { if (existing == null) viewModel.newId().text else "" }
    Page(stringResource(if (existing == null) R.string.story_new_title else R.string.story_edit_title), onClose) {
        (invalid?.let { plansProblem(it) } ?: problem?.let { plansProblem(it) })?.let { NookBanner(text = it) }
        NookTextField(
            state = title,
            label = stringResource(R.string.story_field_title),
            maxLength = StoryLimits.MAX_TITLE_CHARS,
            modifier = Modifier.fillMaxWidth(),
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Next,
        )
        NookMessageField(
            state = note,
            label = stringResource(R.string.story_field_note),
            maxLength = StoryLimits.MAX_NOTE_CHARS,
            modifier = Modifier.fillMaxWidth(),
        )
        NookGroup(footer = stringResource(R.string.story_photo_hint)) {
            NookListRow(
                title = stringResource(R.string.story_day),
                supporting = formatDay(LocalDate.ofEpochDay(epochDay), locale),
                icon = NookIcons.Clock,
                onClick = { pickingDay = true },
                trailing = { NookChevron() },
            )
            PhotoRow(photoText != null, onAdd = { pickingPhoto = true }, onRemove = { photoText = null })
        }
        photoText?.let(MessageId::parse)?.let { MomentPhoto(viewModel, it) }
        NookPrimaryButton(
            text = stringResource(R.string.plans_save),
            modifier = Modifier.fillMaxWidth(),
            onClick = {
                val draft = MomentDraft(
                    title.text.toString(),
                    epochDay,
                    note.text.toString(),
                    photoText,
                    moment?.source ?: MilestoneSource.Person,
                )
                invalid = draft.save(viewModel, existing?.id ?: MessageId.parse(newIdText), existing == null, onClose)
            },
        )
        if (existing != null) {
            NookDangerButton(
                text = stringResource(R.string.plans_delete),
                onClick = { confirmDelete = true },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
    if (pickingDay) {
        DayPicker(
            LocalDate.ofEpochDay(epochDay),
            StoryLimits.MIN_YEAR..StoryLimits.MAX_YEAR,
            onPick = {
                epochDay = it.toEpochDay()
                pickingDay = false
            },
            onDismiss = { pickingDay = false },
        )
    }
    if (pickingPhoto) {
        PhotoPicker(
            viewModel,
            onPick = {
                photoText = it.text
                pickingPhoto = false
            },
            onDismiss = { pickingPhoto = false },
        )
    }
    if (confirmDelete && existing != null) {
        NookConfirmDialog(
            title = stringResource(R.string.story_delete_title),
            body = stringResource(R.string.story_delete_body),
            confirmText = stringResource(R.string.plans_delete),
            dismissText = stringResource(R.string.plans_keep),
            danger = true,
            onConfirm = {
                confirmDelete = false
                viewModel.delete(existing.id, onClose)
            },
            onDismiss = { confirmDelete = false },
        )
    }
}

@Composable
private fun PhotoRow(present: Boolean, onAdd: () -> Unit, onRemove: () -> Unit) {
    NookListRow(
        title = stringResource(if (present) R.string.story_photo_remove else R.string.story_photo_add),
        icon = NookIcons.Image,
        onClick = if (present) onRemove else onAdd,
    )
}

/** The editor's fields at Save. */
private class MomentDraft(
    val title: String,
    val epochDay: Long,
    val note: String,
    val photo: String?,
    val source: MilestoneSource,
) {
    /** Saves to [target] and returns null, or returns the problem with the input. */
    fun save(viewModel: StoryViewModel, target: MessageId?, isNew: Boolean, onDone: () -> Unit): DateProblem? {
        val checked = Milestone.of(title, LocalDate.ofEpochDay(epochDay), note, photo?.let(MessageId::parse), source)
        if (checked is MilestoneCheck.Invalid) return checked.problem
        if (checked is MilestoneCheck.Valid && target != null) viewModel.save(target, isNew, checked.milestone, onDone)
        return null
    }
}

/**
 * The vault's photos that may be shown outside the chat, blurred, a page at a time (at most [MAX_LOADED] held).
 * Picking one keeps only its identifier.
 */
@Composable
private fun PhotoPicker(viewModel: StoryViewModel, onPick: (MessageId) -> Unit, onDismiss: () -> Unit) {
    val photos = remember { mutableStateListOf<VaultEntry>() }
    var next by remember { mutableStateOf<VaultCursor?>(VaultCursor.FIRST) }
    var loading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val load: () -> Unit = {
        val from = next
        if (from != null && !loading && photos.size < MAX_LOADED) {
            loading = true
            scope.launch {
                when (val page = viewModel.photoPage(from)) {
                    is Outcome.Failure -> next = null
                    is Outcome.Success -> {
                        photos += page.value.first.filter { MessageId.parse(it.ref.attachmentId) != null }
                        next = page.value.second
                    }
                }
                loading = false
            }
        }
    }
    LaunchedEffect(Unit) { load() }
    NookDialog(onDismissRequest = onDismiss, properties = DialogProperties(securePolicy = SecureFlagPolicy.Inherit)) {
        Column(
            Modifier
                .background(Nook.colors.surfaceRaised, Nook.shapes.card)
                .padding(Nook.spacing.md),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(stringResource(R.string.story_photo_pick), style = Nook.type.title, color = Nook.colors.textPrimary)
            if (photos.isEmpty() && !loading) {
                Text(
                    stringResource(R.string.story_photo_none),
                    style = Nook.type.caption,
                    color = Nook.colors.textSecondary,
                )
            }
            val label = stringResource(R.string.story_photo_label)
            LazyVerticalGrid(
                columns = GridCells.Fixed(COLUMNS),
                modifier = Modifier.heightIn(max = GRID_MAX_HEIGHT),
                horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
                verticalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
            ) {
                items(photos, key = { it.ref.attachmentId }) { entry ->
                    BlurredPreview(
                        entry.thumbnail,
                        label,
                        Modifier
                            .aspectRatio(1f)
                            .clip(Nook.shapes.input)
                            .clickable(role = Role.Button) {
                                MessageId.parse(entry.ref.attachmentId)?.let(onPick)
                            },
                    )
                }
            }
            if (next != null && photos.size < MAX_LOADED) {
                NookQuietButton(text = stringResource(R.string.story_photo_more), onClick = load)
            }
            NookQuietButton(text = stringResource(R.string.plans_cancel), onClick = onDismiss)
        }
    }
}

private const val COLUMNS = 3
private const val MAX_LOADED = 240
private val GRID_MAX_HEIGHT = 360.dp
