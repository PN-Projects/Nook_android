package nook.feature.together

import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.component.NookTextField
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.protocol.together.CheckInKind
import nook.core.protocol.together.TogetherCodec

/**
 * Check-ins and "call me when you're free" in the Together panel (UX_SPEC.md section 3.3, ADR-093): "Check in" opens a
 * small chooser (an optional one-line note, then one tap on a kind sends it), and "Call me when free" sets a request
 * that lasts 12 hours, with "Take back" while it lasts. Both are explicit one-tap sends; nothing here is ambient state.
 */
@Composable
internal fun CheckInSender(
    calling: CallRequest?,
    now: Long,
    onCheckIn: (CheckInKind, String) -> Unit,
    onCallMe: () -> Unit,
    onClearCallMe: () -> Unit,
) {
    var choosing by rememberSaveable { mutableStateOf(false) }
    val asked = calling?.active(now) == true
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        NookCompactButton(
            stringResource(if (choosing) R.string.together_check_in_close else R.string.together_check_in),
            onClick = { choosing = !choosing },
            modifier = Modifier.weight(1f),
        )
        NookCompactButton(
            stringResource(if (asked) R.string.together_call_me_clear else R.string.together_call_me),
            onClick = if (asked) onClearCallMe else onCallMe,
            modifier = Modifier.weight(1f),
        )
    }
    if (asked) {
        Text(
            stringResource(R.string.together_call_me_set),
            style = Nook.type.caption,
            color = Nook.colors.textSecondary,
        )
    }
    if (choosing) {
        CheckInChooser { kind, note ->
            choosing = false
            onCheckIn(kind, note)
        }
    }
}

/** The optional note (one line, at most 80 characters) and the five kinds; a tap on a kind sends. */
@Composable
private fun CheckInChooser(onSend: (CheckInKind, String) -> Unit) {
    val note = rememberTextFieldState()
    Column(verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        NookTextField(
            state = note,
            label = stringResource(R.string.together_check_in_note),
            maxLength = TogetherCodec.MAX_NOTE_CHARS,
            modifier = Modifier.fillMaxWidth(),
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Done,
        )
        CheckInKind.entries.chunked(KINDS_PER_ROW).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                row.forEach { kind ->
                    NookCompactButton(
                        stringResource(kind.label()),
                        onClick = {
                            onSend(kind, note.text.toString())
                            note.clearText()
                        },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
        }
    }
}

/** The partner's check-in: what, the note if any, and when; dismissable. */
@Composable
internal fun CheckInCard(card: TogetherCard.CheckIn, now: Long, onDismiss: () -> Unit) {
    CardRow(card.kind.icon(), onDismiss) {
        Text(stringResource(card.kind.arrived()), style = Nook.type.body, color = Nook.colors.textPrimary)
        if (card.note.isNotEmpty()) Text(card.note, style = Nook.type.body, color = Nook.colors.textPrimary)
        Text(ago(card.atMillis, now), style = Nook.type.caption, color = Nook.colors.textSecondary)
    }
}

/**
 * The partner asks to be called when this person is free: Call (through the app's call entry, when it gives one) and
 * Dismiss. The card goes by itself when a call connects or after 12 hours.
 */
@Composable
internal fun CallMeCard(card: TogetherCard.CallMe, now: Long, onCall: (() -> Unit)?, onDismiss: () -> Unit) {
    CardRow(NookIcons.Phone, onDismiss) {
        Text(stringResource(R.string.together_card_call_me), style = Nook.type.body, color = Nook.colors.textPrimary)
        Text(ago(card.atMillis, now), style = Nook.type.caption, color = Nook.colors.textSecondary)
        if (onCall != null) NookCompactButton(stringResource(R.string.together_call_now), onClick = onCall)
    }
}

@Composable
private fun CardRow(icon: ImageVector, onDismiss: () -> Unit, content: @Composable () -> Unit) {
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
        NookIcon(icon, tint = Nook.colors.partner)
        Column(
            Modifier.weight(1f).padding(vertical = Nook.spacing.xs),
            verticalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
        ) { content() }
        NookIconButton(NookIcons.Close, stringResource(R.string.together_dismiss), onClick = onDismiss)
    }
}

/** "5 minutes ago", in the phone's language. */
internal fun ago(atMillis: Long, now: Long): String =
    DateUtils.getRelativeTimeSpanString(atMillis, now, DateUtils.MINUTE_IN_MILLIS).toString()

internal fun CheckInKind.label(): Int = when (this) {
    CheckInKind.Arrived -> R.string.together_check_in_arrived
    CheckInKind.Home -> R.string.together_check_in_home
    CheckInKind.GoingToBed -> R.string.together_check_in_bed
    CheckInKind.Awake -> R.string.together_check_in_awake
    CheckInKind.LeavingNow -> R.string.together_check_in_leaving
}

private fun CheckInKind.arrived(): Int = when (this) {
    CheckInKind.Arrived -> R.string.together_card_check_in_arrived
    CheckInKind.Home -> R.string.together_card_check_in_home
    CheckInKind.GoingToBed -> R.string.together_card_check_in_bed
    CheckInKind.Awake -> R.string.together_card_check_in_awake
    CheckInKind.LeavingNow -> R.string.together_card_check_in_leaving
}

private fun CheckInKind.icon(): ImageVector = when (this) {
    CheckInKind.Arrived -> NookIcons.CheckCircle
    CheckInKind.Home -> NookIcons.Home
    CheckInKind.GoingToBed -> NookIcons.Clock
    CheckInKind.Awake -> NookIcons.Smile
    CheckInKind.LeavingNow -> NookIcons.Forward
}

private const val KINDS_PER_ROW = 3
