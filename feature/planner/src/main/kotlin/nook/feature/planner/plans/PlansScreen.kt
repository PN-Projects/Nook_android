package nook.feature.planner.plans

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookTopBar
import nook.core.designsystem.theme.Nook
import nook.feature.planner.R
import nook.feature.planner.countdown.rememberReduceMotion
import nook.feature.planner.dates.DateAction
import nook.feature.planner.dates.DatesViewModel
import nook.feature.planner.story.StoryViewModel

/** The two parts of Plans. */
internal enum class PlansTab(val label: Int) { Dates(R.string.plans_tab_dates), Story(R.string.plans_tab_story) }

/**
 * Plans (UX_SPEC.md 3.15, ADR-110): the date planner and Our story, as two tabs under one top bar, the way a
 * messenger groups related lists. A date or a moment opens in place of the list; Back closes it first. Starting a due
 * date hands [onAction] to the app, which opens the matching call or Watch together (features never import each other).
 */
@Composable
fun PlansScreen(
    dates: DatesViewModel,
    story: StoryViewModel,
    onBack: () -> Unit,
    onAction: (DateAction) -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(PlansTab.Dates) }
    // Null: the list. "": a new one. Otherwise the identifier of the open date or moment.
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    var editing by rememberSaveable { mutableStateOf(false) }
    val datesUi by dates.state.collectAsStateWithLifecycle()
    val storyUi by story.state.collectAsStateWithLifecycle()
    val current = open
    if (current != null) {
        BackHandler {
            if (editing && current.isNotEmpty()) editing = false else open = null
        }
        val close = {
            editing = false
            open = null
        }
        when (tab) {
            PlansTab.Dates -> DatePage(dates, datesUi, current, editing, onEdit = { editing = true }, close, onAction)
            PlansTab.Story -> MomentPage(story, storyUi, current, close)
        }
        return
    }
    val canAdd = if (tab == PlansTab.Dates) datesUi.canAdd else storyUi.canAdd
    Column(Modifier.fillMaxSize().background(Nook.colors.background)) {
        NookTopBar(
            title = stringResource(R.string.plans_title),
            onBack = onBack,
            backLabel = stringResource(R.string.plans_back),
            actions = {
                if (canAdd) {
                    NookCompactButton(
                        text = stringResource(R.string.plans_new),
                        onClick = {
                            editing = true
                            open = ""
                        },
                        modifier = Modifier.padding(end = Nook.spacing.xs),
                    )
                }
            },
        )
        Tabs(tab, onSelect = { tab = it })
        val reduceMotion = rememberReduceMotion()
        val millis = if (reduceMotion) 0 else Nook.motion.mediumMillis
        AnimatedContent(
            targetState = tab,
            transitionSpec = { fadeIn(tween(millis)) togetherWith fadeOut(tween(millis)) },
            label = "plansTab",
        ) { shown ->
            when (shown) {
                PlansTab.Dates -> DatesPane(
                    dates,
                    datesUi,
                    onOpen = { open = it.text },
                    onNew = {
                        editing = true
                        open = ""
                    },
                    onAction = onAction,
                )
                PlansTab.Story -> StoryPane(
                    story,
                    storyUi,
                    onOpen = { open = it.text },
                    onNew = { open = "" },
                )
            }
        }
    }
}

/** Two tabs as pills, a selectable group TalkBack reads as tabs; each at least 48 dp high. */
@Composable
private fun Tabs(selected: PlansTab, onSelect: (PlansTab) -> Unit) {
    val label = stringResource(R.string.plans_tabs)
    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Row(
            Modifier
                .widthIn(max = PAGE_MAX_WIDTH)
                .fillMaxWidth()
                .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs)
                .clip(Nook.shapes.pill)
                .background(Nook.colors.surface)
                .selectableGroup()
                .semantics { contentDescription = label },
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
        ) {
            PlansTab.entries.forEach { tab ->
                val chosen = tab == selected
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = Nook.spacing.minTouchTarget)
                        .clip(Nook.shapes.pill)
                        .background(if (chosen) Nook.colors.surfaceRaised else Nook.colors.surface)
                        .selectable(selected = chosen, role = Role.Tab, onClick = { onSelect(tab) }),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        stringResource(tab.label),
                        style = Nook.type.label,
                        color = if (chosen) Nook.colors.textPrimary else Nook.colors.textSecondary,
                    )
                }
            }
        }
    }
}

internal val PAGE_MAX_WIDTH = 560.dp
