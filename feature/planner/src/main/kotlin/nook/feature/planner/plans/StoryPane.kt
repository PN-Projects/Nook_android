package nook.feature.planner.plans

import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.NookBanner
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookEmptyState
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.theme.Nook
import nook.core.media.BlurredPreview
import nook.core.media.VaultEntry
import nook.core.protocol.chat.MessageId
import nook.core.shared.Entry
import nook.feature.planner.R
import nook.feature.planner.countdown.currentLocale
import nook.feature.planner.countdown.rememberReduceMotion
import nook.feature.planner.story.Milestone
import nook.feature.planner.story.StorySuggestion
import nook.feature.planner.story.StoryUi
import nook.feature.planner.story.StoryViewModel

/**
 * Our story (UX_SPEC.md 3.15, FR-LD-18): suggestions to accept on top, then the timeline newest first along a thread
 * in the couple's colour, a page at a time ("Show earlier moments").
 */
@Composable
internal fun StoryPane(viewModel: StoryViewModel, ui: StoryUi, onOpen: (MessageId) -> Unit, onNew: () -> Unit) {
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    val reduceMotion = rememberReduceMotion()
    val millis = Nook.motion.mediumMillis
    Column(Modifier.fillMaxSize()) {
        problem?.let { code ->
            NookBanner(
                text = plansProblem(code),
                modifier = Modifier.padding(horizontal = Nook.spacing.md),
                action = stringResource(R.string.plans_dismiss),
                onAction = viewModel::dismissProblem,
            )
        }
        if (ui.loaded && ui.shown.isEmpty() && ui.suggestions.isEmpty()) {
            NookEmptyState(
                headline = stringResource(R.string.story_empty_headline),
                caption = stringResource(R.string.story_empty_caption),
                motifDescription = stringResource(R.string.dates_empty_motif),
                action = stringResource(R.string.story_empty_action).takeIf { ui.canAdd },
                onAction = onNew.takeIf { ui.canAdd },
            )
            return@Column
        }
        LazyColumn(
            Modifier.fillMaxSize().navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (ui.suggestions.isNotEmpty()) {
                item(key = "suggestions") { Suggestions(viewModel, ui.suggestions) }
            }
            items(ui.shown, key = { it.id.text }) { entry ->
                val motion = if (reduceMotion) {
                    Modifier.animateItem(fadeInSpec = null, placementSpec = null, fadeOutSpec = null)
                } else {
                    Modifier.animateItem(
                        fadeInSpec = tween(millis),
                        placementSpec = tween(millis),
                        fadeOutSpec = tween(millis),
                    )
                }
                MomentRow(viewModel, entry, motion.widthIn(max = PAGE_MAX_WIDTH)) { onOpen(entry.id) }
            }
            if (ui.more) {
                item(key = "more") {
                    NookQuietButton(
                        text = stringResource(R.string.story_more),
                        onClick = viewModel::loadMore,
                        modifier = Modifier.padding(Nook.spacing.md),
                    )
                }
            }
            item(key = "footer") {
                Text(
                    text = stringResource(R.string.story_footer),
                    style = Nook.type.caption,
                    color = Nook.colors.textSecondary,
                    modifier = Modifier.widthIn(max = PAGE_MAX_WIDTH).padding(Nook.spacing.lg),
                )
            }
        }
    }
}

/** Suggested milestones, each with Add and Not now; never added without a tap (ADR-110 item 7). */
@Composable
private fun Suggestions(viewModel: StoryViewModel, suggestions: List<StorySuggestion>) {
    val locale = currentLocale()
    NookGroup(
        modifier = Modifier.widthIn(max = PAGE_MAX_WIDTH).padding(horizontal = Nook.spacing.md),
        header = stringResource(R.string.story_suggest_header),
        footer = stringResource(R.string.story_suggest_hint),
    ) {
        suggestions.forEach { suggestion ->
            val title = suggestionTitle(suggestion.source)
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = Nook.type.body, color = Nook.colors.textPrimary)
                    Text(
                        formatDay(suggestion.day, locale),
                        style = Nook.type.caption,
                        color = Nook.colors.textSecondary,
                    )
                }
                NookCompactButton(
                    text = stringResource(R.string.story_suggest_not_now),
                    onClick = { viewModel.dismiss(suggestion) },
                )
                NookCompactButton(
                    text = stringResource(R.string.story_suggest_add),
                    onClick = { viewModel.accept(suggestion, title) },
                )
            }
        }
    }
}

/** One moment on the thread: a dot, its day, title, note and (blurred) photo. TalkBack reads it as one button. */
@Composable
private fun MomentRow(viewModel: StoryViewModel, entry: Entry<Milestone>, modifier: Modifier, onOpen: () -> Unit) {
    val locale = currentLocale()
    val moment = entry.value
    val day = formatDay(moment.day, locale)
    val description = stringResource(R.string.story_row_description, moment.title, day)
    Row(
        modifier
            .fillMaxWidth()
            .height(IntrinsicSize.Min)
            .clickable(role = Role.Button, onClick = onOpen)
            .heightIn(min = Nook.spacing.minTouchTarget)
            .padding(horizontal = Nook.spacing.md)
            .clearAndSetSemantics {
                contentDescription = description
                role = Role.Button
            },
    ) {
        Box(Modifier.width(THREAD_WIDTH).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
            Box(Modifier.width(THREAD_LINE).fillMaxHeight().background(Nook.colors.hairline))
            Box(
                Modifier
                    .padding(top = Nook.spacing.md)
                    .size(DOT)
                    .clip(CircleShape)
                    .background(Nook.colors.us),
            )
        }
        Column(
            Modifier.weight(1f).padding(vertical = Nook.spacing.xs),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
        ) {
            Text(day, style = Nook.type.caption, color = Nook.colors.us)
            Text(
                moment.title,
                style = Nook.type.body,
                color = Nook.colors.textPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            moment.note?.let {
                Text(
                    it,
                    style = Nook.type.caption,
                    color = Nook.colors.textSecondary,
                    maxLines = NOTE_LINES,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            moment.photo?.let { MomentPhoto(viewModel, it) }
            Spacer(Modifier.size(Nook.spacing.xs))
        }
    }
}

/** A referenced vault photo, blurred, read from this phone's own vault; a quiet line when it is not kept here. */
@Composable
internal fun MomentPhoto(viewModel: StoryViewModel, id: MessageId) {
    val entry by produceState<VaultEntry?>(null, id) { value = viewModel.photo(id) }
    val shown = entry
    if (shown == null) {
        Text(stringResource(R.string.story_photo_missing), style = Nook.type.caption, color = Nook.colors.textSecondary)
    } else {
        BlurredPreview(shown.thumbnail, stringResource(R.string.story_photo_label), Modifier.size(PHOTO))
    }
}

private val THREAD_WIDTH = 24.dp
private val THREAD_LINE = 2.dp
private val DOT = 10.dp
private val PHOTO = 96.dp
private const val NOTE_LINES = 3
