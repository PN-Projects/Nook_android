package nook.feature.intimacy.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookSectionHeader
import nook.core.designsystem.component.NookTextField
import nook.core.designsystem.theme.Nook
import nook.feature.intimacy.BoundaryStatus
import nook.feature.intimacy.NoteView
import nook.feature.intimacy.OpenView
import nook.feature.intimacy.OurDeck
import nook.feature.intimacy.Phase
import nook.feature.intimacy.R
import nook.feature.intimacy.store.Answer
import nook.feature.intimacy.wire.ActivityKind
import nook.feature.intimacy.wire.HeatLevel
import nook.feature.intimacy.wire.IntimacyWire
import nook.feature.intimacy.wire.NoteKind
import nook.feature.intimacy.wire.Plan
import nook.feature.intimacy.wire.ReplyAnswer

/** Question cards (ADR-109 item 8): proposed, joined by both, paused or stopped by either. */
@Composable
internal fun CardsPage(
    viewModel: JustUsViewModel,
    view: OpenView,
    ours: JustUsCardsViewModel = hiltViewModel(),
) {
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val deck by viewModel.deck.collectAsStateWithLifecycle()
    val ourCards by ours.cards.collectAsStateWithLifecycle()
    val activity = view.activity
    val kind = activity.session?.kind
    val live = activity.phase !is Phase.Idle && activity.phase !is Phase.Ended
    Column(verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
        // ADR-121: one activity at a time; a private call is joined from its own page, with its own choices.
        if (live && kind == ActivityKind.Call) {
            Quiet(stringResource(R.string.justus_cards_call_on))
            return@Column
        }
        when (val phase = activity.phase) {
            Phase.Idle, is Phase.Ended -> {
                if (phase is Phase.Ended) Quiet(stringResource(R.string.justus_ended))
                var level by rememberSaveable { mutableStateOf(view.agreed) }
                NookSectionHeader(stringResource(R.string.justus_cards_level))
                HeatChoice(selected = level, upTo = view.agreed) { level = it }
                NookPrimaryButton(
                    stringResource(R.string.justus_cards_start),
                    { viewModel.propose(level) },
                    enabled = !busy,
                )
            }
            is Phase.Proposed -> if (phase.byMe) {
                Quiet(stringResource(R.string.justus_cards_waiting))
            } else {
                // The level the cards will use, shown before joining: the session's, capped at the agreed level.
                val offered = activity.session?.level?.takeIf { it.ordinal < view.agreed.ordinal } ?: view.agreed
                val ours = kind == ActivityKind.OurCards
                val invite = if (ours) R.string.justus_our_cards_invite else R.string.justus_cards_invite
                Quiet(stringResource(invite, heatName(offered)))
                Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                    NookQuietButton(
                        stringResource(R.string.justus_cards_decline),
                        { viewModel.consent(Consent.Decline) },
                    )
                    NookPrimaryButton(
                        stringResource(R.string.justus_cards_join),
                        { viewModel.consent(Consent.Join) },
                        enabled = !busy,
                    )
                }
            }
            is Phase.Paused -> PausedCard(phase)
            Phase.Running -> {
                val session = activity.session
                val card = when {
                    session == null -> null
                    session.kind == ActivityKind.OurCards ->
                        OurDeck.cardAt(session, activity.position, view.agreed, ourCards)?.text
                    deck != null -> viewModel.cardFor(session, activity.position, view.agreed)?.text
                    else -> null
                }
                Panel {
                    Text(
                        card ?: stringResource(R.string.justus_cards_none),
                        style = Nook.type.title,
                        color = Nook.colors.textPrimary,
                    )
                }
                NookPrimaryButton(stringResource(R.string.justus_cards_next), viewModel::next, enabled = !busy)
            }
        }
    }
}

/** The calm pause state on both phones: nothing of the activity shows while either has paused. */
@Composable
internal fun PausedCard(phase: Phase.Paused) {
    Panel {
        Text(stringResource(R.string.justus_paused_title), style = Nook.type.title, color = Nook.colors.textPrimary)
        Text(
            stringResource(if (phase.byMe) R.string.justus_paused_me else R.string.justus_paused_partner),
            style = Nook.type.body,
            color = Nook.colors.textSecondary,
        )
    }
}

/** Comfort: this person's heat level and the level both agreed on (the gentler of the two). */
@Composable
internal fun ComfortPage(viewModel: JustUsViewModel, view: OpenView) {
    Column(verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
        Quiet(stringResource(R.string.justus_comfort_body))
        HeatChoice(selected = view.heat, upTo = HeatLevel.Spicy, onSelect = viewModel::setHeat)
        Quiet(stringResource(R.string.justus_agreed, heatName(view.agreed)))
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun HeatChoice(selected: HeatLevel, upTo: HeatLevel, onSelect: (HeatLevel) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        HeatLevel.entries.filter { it.ordinal <= upTo.ordinal }.forEach { level ->
            Chip(heatName(level), selected = level == selected) { onSelect(level) }
        }
    }
}

@Composable
internal fun heatName(level: HeatLevel): String = stringResource(
    when (level) {
        HeatLevel.Romantic -> R.string.justus_heat_romantic
        HeatLevel.Flirty -> R.string.justus_heat_flirty
        HeatLevel.Sensual -> R.string.justus_heat_sensual
        HeatLevel.Spicy -> R.string.justus_heat_spicy
    },
)

/** Sparks, notes and invitations (ADR-109 item 7). A partner's note opens on a tap, by choice. */
@Composable
internal fun NotesPage(viewModel: JustUsViewModel, view: OpenView) {
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val sparks = stringArrayResource(R.array.justus_sparks)
    val field = rememberTextFieldState()
    var plan by rememberSaveable { mutableStateOf<Plan?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
        NookPrimaryButton(
            stringResource(R.string.justus_spark_send),
            onClick = { viewModel.sendSpark(SparkPick.next(sparks.size)) },
            enabled = !busy,
        )
        NookTextField(
            state = field,
            label = stringResource(R.string.justus_note_field),
            maxLength = IntimacyWire.MAX_TEXT_CHARS,
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Default,
        )
        PlanChoice(plan) { plan = if (plan == it) null else it }
        val text = field.text.toString().trim()
        val chosen = plan
        if (chosen == null) {
            NookCompactButton(
                stringResource(R.string.justus_note_send),
                onClick = { viewModel.sendText(text) { field.clearText() } },
                enabled = !busy && IntimacyWire.validText(text),
            )
        } else {
            NookCompactButton(
                stringResource(R.string.justus_invitation_send),
                onClick = {
                    viewModel.sendInvitation(chosen, text) {
                        field.clearText()
                        plan = null
                    }
                },
                enabled = !busy && (text.isEmpty() || IntimacyWire.validText(text)),
            )
        }
        if (view.notes.isEmpty()) Quiet(stringResource(R.string.justus_notes_empty))
        view.notes.forEach { note -> NoteRow(viewModel, note, sparks) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PlanChoice(selected: Plan?, onSelect: (Plan) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        Plan.entries.forEach { plan -> Chip(planName(plan), selected = plan == selected) { onSelect(plan) } }
    }
}

@Composable
private fun planName(plan: Plan): String = stringResource(
    when (plan) {
        Plan.Tonight -> R.string.justus_plan_tonight
        Plan.Tomorrow -> R.string.justus_plan_tomorrow
        Plan.Weekend -> R.string.justus_plan_weekend
    },
)

@Composable
private fun replyName(answer: ReplyAnswer): String = stringResource(
    when (answer) {
        ReplyAnswer.Yes -> R.string.justus_reply_yes
        ReplyAnswer.NotTonight -> R.string.justus_reply_not_tonight
        ReplyAnswer.AnotherTime -> R.string.justus_reply_another
    },
)

@Composable
private fun NoteRow(viewModel: JustUsViewModel, note: NoteView, sparks: Array<String>) {
    val who = stringResource(if (note.mine) R.string.justus_from_you else R.string.justus_from_partner)
    Panel(
        modifier = if (note.opened) {
            Modifier
        } else {
            Modifier.clickable(role = Role.Button) { viewModel.openNote(note.id) }
        },
    ) {
        Text(who, style = Nook.type.caption, color = Nook.colors.textSecondary)
        when {
            !note.opened -> Text(
                stringResource(R.string.justus_note_tap),
                style = Nook.type.body,
                color = Nook.colors.us,
            )
            note.kind == NoteKind.Spark -> Text(
                sparks.getOrNull(note.line - 1) ?: stringResource(R.string.justus_spark_label),
                style = Nook.type.body,
                color = Nook.colors.textPrimary,
            )
            else -> {
                note.plan?.let {
                    Text(
                        stringResource(R.string.justus_invitation_label, planName(it)),
                        style = Nook.type.label,
                        color = Nook.colors.us,
                    )
                }
                if (note.text.isNotEmpty()) Text(note.text, style = Nook.type.body, color = Nook.colors.textPrimary)
            }
        }
        if (note.kind == NoteKind.Invitation && note.opened) Replies(viewModel, note)
    }
}

@Composable
private fun Replies(viewModel: JustUsViewModel, note: NoteView) {
    note.myReply?.let {
        Small(stringResource(R.string.justus_reply_mine, replyName(it)))
    }
    note.partnerReply?.let {
        Small(stringResource(R.string.justus_reply_partner, replyName(it)))
    }
    if (!note.mine) {
        Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
            ReplyAnswer.entries.forEach { answer ->
                NookCompactButton(replyName(answer), onClick = { viewModel.reply(note.id, answer) })
            }
        }
    }
}

/** The boundaries map (ADR-109 item 6): answers stay here; only the mutual set is ever shown. */
@Composable
internal fun BoundariesPage(viewModel: JustUsViewModel, view: OpenView) {
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val topics = stringArrayResource(R.array.justus_topics)
    Column(verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
        Quiet(stringResource(R.string.justus_boundaries_body))
        when (val status = view.boundaries) {
            is BoundaryStatus.Ready -> Panel {
                Text(stringResource(R.string.justus_boundaries_mutual), style = Nook.type.label, color = Nook.colors.us)
                if (status.mutual.isEmpty()) Quiet(stringResource(R.string.justus_boundaries_none))
                status.mutual.forEach { id ->
                    Text(topics.getOrElse(id - 1) { "" }, style = Nook.type.body, color = Nook.colors.textPrimary)
                }
            }
            BoundaryStatus.Waiting -> Quiet(stringResource(R.string.justus_boundaries_waiting))
            BoundaryStatus.CouldNotVerify -> Quiet(stringResource(R.string.justus_boundaries_unverified))
            BoundaryStatus.NotShared -> Unit
        }
        view.answers.forEachIndexed { index, answer ->
            TopicRow(topics.getOrElse(index) { "" }, answer) { viewModel.setAnswer(index, it) }
        }
        NookPrimaryButton(
            stringResource(R.string.justus_boundaries_share),
            viewModel::shareBoundaries,
            enabled = !busy && view.answers.any { it != Answer.Unset },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TopicRow(topic: String, answer: Answer, onAnswer: (Answer) -> Unit) {
    Column(Modifier.fillMaxWidth().padding(vertical = Nook.spacing.xxs)) {
        Text(topic, style = Nook.type.body, color = Nook.colors.textPrimary)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
            Chip(stringResource(R.string.justus_answer_yes), answer == Answer.Yes) { onAnswer(Answer.Yes) }
            Chip(stringResource(R.string.justus_answer_maybe), answer == Answer.Maybe) { onAnswer(Answer.Maybe) }
            Chip(stringResource(R.string.justus_answer_no), answer == Answer.No) { onAnswer(Answer.No) }
        }
    }
}

/** A selectable pill, at least 48 dp tall, announced as a radio choice. */
@Composable
internal fun Chip(text: String, selected: Boolean, onClick: () -> Unit) {
    val container = if (selected) Nook.colors.us else Nook.colors.surface
    val content: Color = if (selected) Nook.colors.onAccent else Nook.colors.textPrimary
    Row(
        Modifier
            .sizeIn(minHeight = Nook.spacing.minTouchTarget, minWidth = Nook.spacing.minTouchTarget)
            .clip(Nook.shapes.pill)
            .background(container)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = Nook.spacing.md),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text, style = Nook.type.label, color = content)
    }
}

@Composable
internal fun Panel(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(Nook.shapes.card)
            .background(Nook.colors.surface)
            .padding(Nook.spacing.md),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        content()
    }
}

@Composable
internal fun Small(text: String) {
    Text(text, style = Nook.type.caption, color = Nook.colors.textSecondary)
}

@Composable
internal fun Quiet(text: String) {
    Text(text, style = Nook.type.body, color = Nook.colors.textSecondary)
}

/** Sparks rotate through the bundled lines; which one is not secret. */
private object SparkPick {
    private var last = 0

    fun next(size: Int): Int {
        last = last % size + 1
        return last
    }
}
