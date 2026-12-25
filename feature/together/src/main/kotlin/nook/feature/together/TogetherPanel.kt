package nook.feature.together

import android.provider.Settings
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.protocol.together.PulsePattern
import nook.core.protocol.together.TalkAnswer

/**
 * "Thinking of you" and "Can you talk?" in Our space (UX_SPEC.md section 3.3, ADR-087): the heart (tap to send a
 * pulse, hold to choose one), "Can you talk?", a quiet status line, the partner's "Free to talk" when they share it,
 * check-ins and "call me when you're free" (ADR-093), and the cards of what arrived, newest first. A pulse that
 * arrives while this is on screen makes the heart beat once (not with reduce motion) and is announced politely to
 * screen readers. [onCall] starts a call through the app's call entry (features never import feature:call); without
 * it a partner's call request shows no Call button.
 */
@Composable
fun TogetherPanel(viewModel: TogetherViewModel, modifier: Modifier = Modifier, onCall: (() -> Unit)? = null) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    var arrival by remember { mutableStateOf<LiveEffect?>(null) }
    var beats by remember { mutableIntStateOf(0) }
    LaunchedEffect(viewModel) {
        viewModel.live.collect { effect ->
            arrival = effect
            if (effect is LiveEffect.Pulse) beats++
        }
    }
    LaunchedEffect(arrival) {
        if (arrival == null) return@LaunchedEffect
        delay(ARRIVAL_SHOWN_MILLIS)
        arrival = null
    }
    val now by produceState(viewModel.now(), ui) {
        while (true) {
            value = viewModel.now()
            delay(CLOCK_TICK_MILLIS)
        }
    }
    if (!ui.ready) return
    Column(
        modifier
            .fillMaxWidth()
            .clip(Nook.shapes.card)
            .background(Nook.colors.surface)
            .padding(Nook.spacing.md),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
    ) {
        Sender(beats, onPulse = viewModel::pulse, onAsk = viewModel::ask)
        CheckInSender(
            ui.calling,
            now,
            onCheckIn = viewModel::checkIn,
            onCallMe = viewModel::callMeWhenFree,
            onClearCallMe = viewModel::clearCallMe,
        )
        Status(ui, notice, arrival, now)
        ui.cards.forEach { card ->
            val dismiss = { viewModel.dismiss(card.id) }
            when (card) {
                is TogetherCard.Ask -> AskCard(card, now) { answer -> viewModel.answer(card.id, answer) }
                is TogetherCard.CheckIn -> CheckInCard(card, now, dismiss)
                // Shown until its end by this phone's clock; the engine drops it at the next event after that.
                is TogetherCard.CallMe -> if (now < card.untilMillis) CallMeCard(card, now, onCall, dismiss)
                is TogetherCard.Pulse, is TogetherCard.Reply -> InfoCard(card, now, dismiss)
            }
        }
    }
}

/** The heart and "Can you talk?". Holding the heart opens the pattern row; choosing one sends it. */
@Composable
private fun Sender(beats: Int, onPulse: (PulsePattern) -> Unit, onAsk: () -> Unit) {
    var picking by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.md),
    ) {
        Heart(beats, onTap = { onPulse(PulsePattern.Tap) }, onHold = { picking = !picking })
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.together_title), style = Nook.type.body, color = Nook.colors.textPrimary)
            Text(stringResource(R.string.together_hint), style = Nook.type.caption, color = Nook.colors.textSecondary)
        }
        NookCompactButton(stringResource(R.string.together_ask), onClick = onAsk)
    }
    if (picking) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs)) {
            PulsePattern.entries.forEach { pattern ->
                NookCompactButton(
                    stringResource(pattern.label()),
                    onClick = {
                        picking = false
                        onPulse(pattern)
                    },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

/** A 64 dp heart; it beats once when [beats] grows, unless motion is reduced. */
@Composable
private fun Heart(beats: Int, onTap: () -> Unit, onHold: () -> Unit) {
    val reduce = reduceMotion()
    val scale = remember { Animatable(1f) }
    LaunchedEffect(beats) {
        if (beats == 0 || reduce) return@LaunchedEffect
        scale.snapTo(BEAT_FROM)
        scale.animateTo(BEAT_PEAK, tween(BEAT_RISE_MILLIS))
        scale.animateTo(1f, tween(BEAT_FALL_MILLIS))
    }
    val send = stringResource(R.string.together_send_pulse)
    val choose = stringResource(R.string.together_choose_pattern)
    Box(
        Modifier
            .size(HEART_SIZE)
            .clip(CircleShape)
            .background(Nook.colors.surfaceRaised)
            .combinedClickable(
                role = Role.Button,
                onClickLabel = send,
                onLongClickLabel = choose,
                onLongClick = onHold,
                onClick = onTap,
            )
            .semantics { contentDescription = send },
        contentAlignment = Alignment.Center,
    ) {
        NookIcon(
            NookIcons.Heart,
            tint = Nook.colors.partner,
            size = HEART_ICON,
            modifier = Modifier.graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
            },
        )
    }
}

/** One quiet line: what just arrived, the partner's free window, or the last tap's outcome. */
@Composable
private fun Status(ui: TogetherUi, notice: SendResult?, arrival: LiveEffect?, now: Long) {
    val free = ui.free
    val line = when {
        arrival != null -> stringResource(arrival.announcement())
        free != null && free.covers(now) -> stringResource(R.string.together_free_now)
        free != null && now < free.fromMillis -> stringResource(R.string.together_free_soon)
        notice == SendResult.Slow -> stringResource(R.string.together_slow)
        notice == SendResult.Full -> stringResource(R.string.together_full)
        notice == SendResult.Unavailable -> stringResource(R.string.together_unavailable)
        ui.partnerNeedsUpdate -> stringResource(R.string.together_partner_update)
        ui.waiting > 0 -> stringResource(R.string.together_waiting)
        ui.asking -> stringResource(R.string.together_asked)
        else -> return
    }
    Text(
        line,
        style = Nook.type.caption,
        color = if (free != null && free.covers(now)) Nook.colors.success else Nook.colors.textSecondary,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/** A pulse or an answer: what it was and when, with a dismiss button. */
@Composable
private fun InfoCard(card: TogetherCard, now: Long, onDismiss: () -> Unit) {
    val title = when (card) {
        is TogetherCard.Pulse -> pluralStringResource(R.plurals.together_card_pulse_many, card.count, card.count)
        is TogetherCard.Reply -> stringResource(card.answer.reply())
        else -> stringResource(R.string.together_card_ask)
    }
    val detail = when (card) {
        is TogetherCard.Pulse ->
            stringResource(R.string.together_card_detail, stringResource(card.pattern.label()), ago(card.atMillis, now))
        else -> ago(card.atMillis, now)
    }
    Row(
        Modifier
            .fillMaxWidth()
            .clip(Nook.shapes.card)
            .background(Nook.colors.surfaceRaised)
            .sizeIn(minHeight = Nook.spacing.minTouchTarget)
            .padding(start = Nook.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
    ) {
        NookIcon(if (card is TogetherCard.Pulse) NookIcons.Heart else NookIcons.Phone, tint = Nook.colors.partner)
        Column(Modifier.weight(1f).padding(vertical = Nook.spacing.xs)) {
            Text(title, style = Nook.type.body, color = Nook.colors.textPrimary)
            Text(detail, style = Nook.type.caption, color = Nook.colors.textSecondary)
        }
        NookIconButton(NookIcons.Close, stringResource(R.string.together_dismiss), onClick = onDismiss)
    }
}

/** The partner's question with the four preset answers; answering removes it. */
@Composable
private fun AskCard(card: TogetherCard.Ask, now: Long, onAnswer: (TalkAnswer) -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(Nook.shapes.card)
            .background(Nook.colors.surfaceRaised)
            .padding(Nook.spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        Text(stringResource(R.string.together_card_ask), style = Nook.type.body, color = Nook.colors.textPrimary)
        Text(ago(card.atMillis, now), style = Nook.type.caption, color = Nook.colors.textSecondary)
        TalkAnswer.entries.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                pair.forEach { answer ->
                    NookCompactButton(
                        stringResource(answer.label()),
                        onClick = { onAnswer(answer) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** The design system's reduce-motion flag, or the system's own "remove animations". */
@Composable
private fun reduceMotion(): Boolean {
    val context = LocalContext.current
    val system = remember(context) {
        Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
    return Nook.motion.reduceMotion || system
}

private fun PulsePattern.label(): Int = when (this) {
    PulsePattern.Tap -> R.string.together_pattern_tap
    PulsePattern.Heartbeat -> R.string.together_pattern_heartbeat
    PulsePattern.Kiss -> R.string.together_pattern_kiss
    PulsePattern.Knock -> R.string.together_pattern_knock
    PulsePattern.Hug -> R.string.together_pattern_hug
}

private fun TalkAnswer.label(): Int = when (this) {
    TalkAnswer.Now -> R.string.together_answer_now
    TalkAnswer.InTenMinutes -> R.string.together_answer_soon
    TalkAnswer.LaterTonight -> R.string.together_answer_later
    TalkAnswer.CantToday -> R.string.together_answer_cant
}

private fun TalkAnswer.reply(): Int = when (this) {
    TalkAnswer.Now -> R.string.together_reply_now
    TalkAnswer.InTenMinutes -> R.string.together_reply_soon
    TalkAnswer.LaterTonight -> R.string.together_reply_later
    TalkAnswer.CantToday -> R.string.together_reply_cant
}

private fun LiveEffect.announcement(): Int = when (this) {
    is LiveEffect.Pulse -> R.string.together_live_pulse
    LiveEffect.Asked -> R.string.together_live_asked
    is LiveEffect.Answered -> R.string.together_live_answered
    is LiveEffect.CheckedIn -> R.string.together_live_checked_in
    LiveEffect.CallMe -> R.string.together_live_call_me
}

private val HEART_SIZE = 64.dp
private val HEART_ICON = 30.dp
private const val BEAT_FROM = 0.85f
private const val BEAT_PEAK = 1.25f
private const val BEAT_RISE_MILLIS = 300
private const val BEAT_FALL_MILLIS = 900
private const val CLOCK_TICK_MILLIS = 30_000L
private const val ARRIVAL_SHOWN_MILLIS = 6_000L
