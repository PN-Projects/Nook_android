package nook.feature.pairing.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookDangerButton
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookSecretTextField
import nook.core.designsystem.secure.ProtectFromCapture
import nook.core.designsystem.theme.Nook
import nook.core.protocol.pairing.InvitationCodec
import nook.feature.pairing.ConnectionNotice
import nook.feature.pairing.PairingFailure
import nook.feature.pairing.PairingPhase
import nook.feature.pairing.PairingProblem
import nook.feature.pairing.PairingUiState
import nook.feature.pairing.PairingViewModel
import nook.feature.pairing.R

/** The pairing flow (UX_SPEC.md 3.2): home, invite, join, waiting, safety words, and the result. */
@Composable
fun PairingRoute(viewModel: PairingViewModel = hiltViewModel()) {
    val phase by viewModel.phase.collectAsStateWithLifecycle()
    val ui by viewModel.state.collectAsStateWithLifecycle()
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    when (val current = phase) {
        // The lock gate covers this; nothing private is composed.
        PairingPhase.Locked -> Unit
        PairingPhase.Idle -> IdlePage(ui, viewModel)
        is PairingPhase.Inviting -> InvitePage(current, notice, viewModel)
        is PairingPhase.Joining -> JoiningPage(current, notice, viewModel)
        is PairingPhase.Comparing -> ComparePage(current, ui, notice, viewModel)
        PairingPhase.Verified -> VerifiedPage(onContinue = viewModel::dismiss)
        is PairingPhase.Failed -> FailedPage(current.failure, current.interference, onStartAgain = viewModel::dismiss)
    }
    if (ui.confirmReplace) {
        NookConfirmDialog(
            title = stringResource(R.string.pair_replace_title),
            body = stringResource(R.string.pair_replace_body),
            confirmText = stringResource(R.string.pair_replace_confirm),
            dismissText = stringResource(R.string.pair_replace_keep),
            onConfirm = viewModel::replaceAndJoin,
            onDismiss = viewModel::keepPartner,
            danger = true,
        )
    }
}

@Composable
private fun IdlePage(ui: PairingUiState, viewModel: PairingViewModel) {
    var joining by remember { mutableStateOf(false) }
    if (joining) {
        BackHandler {
            joining = false
            viewModel.clearProblem()
        }
        JoinPage(ui, viewModel, onBack = {
            joining = false
            viewModel.clearProblem()
        })
        return
    }
    Page {
        Title(stringResource(R.string.pair_home_title))
        Body(stringResource(R.string.pair_home_body))
        Spacer(Modifier.height(Nook.spacing.xl))
        NookPrimaryButton(
            text = stringResource(R.string.pair_home_invite),
            onClick = viewModel::invite,
            enabled = !ui.busy,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Nook.spacing.sm))
        NookQuietButton(
            text = stringResource(R.string.pair_home_join),
            onClick = {
                viewModel.clearProblem()
                joining = true
            },
            enabled = !ui.busy,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Nook.spacing.md))
        Caption(stringResource(R.string.pair_home_restore_hint))
        Problem(ui.problem)
    }
}

@Composable
private fun JoinPage(ui: PairingUiState, viewModel: PairingViewModel, onBack: () -> Unit) {
    val context = LocalContext.current
    // In memory only: never rememberTextFieldState (saveable), because the text carries the pairing secret.
    val field = remember { TextFieldState() }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) viewModel.importImage(context.contentResolver, uri)
    }
    LaunchedEffect(ui.importedCode) {
        val imported = ui.importedCode ?: return@LaunchedEffect
        viewModel.importedCodeTaken()
        field.setTextAndPlaceCursorAtEnd(imported.take(InvitationCodec.MAX_INPUT_LENGTH))
        viewModel.join(field.text.toString())
    }
    Page {
        Title(stringResource(R.string.pair_join_title))
        Body(stringResource(R.string.pair_join_body))
        Spacer(Modifier.height(Nook.spacing.lg))
        // The design system's secret field (re-review L10, ADR-050): masked, never shown, no Copy or Cut, password
        // keyboard, and never offered to autofill. Bounded: the parser refuses longer input anyway (ADR-044 item 2).
        NookSecretTextField(
            state = field,
            label = stringResource(R.string.pair_join_field),
            maxLength = InvitationCodec.MAX_INPUT_LENGTH,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Nook.spacing.lg))
        NookPrimaryButton(
            text = stringResource(R.string.pair_join_continue),
            onClick = { viewModel.join(field.text.toString()) },
            enabled = !ui.busy && field.text.isNotBlank(),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Nook.spacing.sm))
        NookQuietButton(
            text = stringResource(R.string.pair_join_pick_image),
            onClick = {
                picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            },
            enabled = !ui.busy,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Nook.spacing.sm))
        NookQuietButton(
            text = stringResource(R.string.pair_back),
            onClick = onBack,
            modifier = Modifier.fillMaxWidth(),
        )
        Problem(ui.problem)
    }
}

@Composable
private fun InvitePage(phase: PairingPhase.Inviting, notice: ConnectionNotice, viewModel: PairingViewModel) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    val remaining = rememberRemaining(phase.expiresAtMillis, viewModel::nowMillis)
    val shareText = stringResource(R.string.pair_invite_share_text, phase.code)
    // The invitation is a single-use secret: never capturable, whatever the screenshot setting (ADR-059).
    ProtectFromCapture()
    Page {
        if (phase.restore) {
            // ADR-072 item 2: the source sees what it gives away before anything moves.
            Title(stringResource(R.string.pair_restore_invite_title))
            Body(stringResource(R.string.pair_restore_invite_body, durationText(remaining)))
            Caption(stringResource(R.string.pair_restore_warning))
        } else {
            Title(stringResource(R.string.pair_invite_title))
            Body(stringResource(R.string.pair_invite_body, durationText(remaining)))
        }
        Notice(notice)
        Spacer(Modifier.height(Nook.spacing.lg))
        QrImage(
            text = phase.code,
            contentDescription = stringResource(R.string.pair_invite_qr_description),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(Nook.spacing.xs))
        Caption(stringResource(R.string.pair_invite_qr_hint))
        Spacer(Modifier.height(Nook.spacing.lg))
        Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
            NookPrimaryButton(
                text = stringResource(R.string.pair_invite_share),
                onClick = {
                    // Plain text only, no URI grants (ADR-046 item 4).
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, shareText)
                    context.startActivity(Intent.createChooser(send, null))
                },
                modifier = Modifier.weight(1f),
            )
            NookQuietButton(
                text = stringResource(R.string.pair_invite_copy),
                onClick = {
                    viewModel.copyInvitation(phase.code)
                    copied = true
                },
                modifier = Modifier.weight(1f),
            )
        }
        if (copied) Caption(stringResource(R.string.pair_invite_copied), live = true)
        Spacer(Modifier.height(Nook.spacing.lg))
        if (phase.partnerConnecting) {
            StatusLine(stringResource(R.string.pair_invite_connecting))
        } else {
            Caption(stringResource(R.string.pair_invite_keep_open))
        }
        Spacer(Modifier.height(Nook.spacing.lg))
        NookQuietButton(
            text = stringResource(R.string.pair_cancel),
            onClick = viewModel::cancel,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun JoiningPage(phase: PairingPhase.Joining, notice: ConnectionNotice, viewModel: PairingViewModel) {
    val remaining = rememberRemaining(phase.expiresAtMillis, viewModel::nowMillis)
    Page {
        CircularProgressIndicator(color = Nook.colors.textSecondary, modifier = Modifier.size(PROGRESS_SIZE))
        Spacer(Modifier.height(Nook.spacing.lg))
        Title(
            stringResource(if (phase.restore) R.string.pair_restore_joining_title else R.string.pair_joining_title),
        )
        Body(stringResource(R.string.pair_joining_body, durationText(remaining)))
        Notice(notice)
        Spacer(Modifier.height(Nook.spacing.xl))
        NookQuietButton(
            text = stringResource(R.string.pair_cancel),
            onClick = viewModel::cancel,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun ComparePage(
    phase: PairingPhase.Comparing,
    ui: PairingUiState,
    notice: ConnectionNotice,
    viewModel: PairingViewModel,
) {
    val remaining = rememberRemaining(phase.deadlineMillis, viewModel::nowMillis)
    val spoken = stringResource(R.string.pair_compare_words_description, phase.words.joinToString(" "))
    Page {
        Title(stringResource(R.string.pair_compare_title))
        Body(stringResource(R.string.pair_compare_body))
        Caption(stringResource(R.string.pair_compare_no_words_hint))
        if (phase.restore) {
            // HISTORY_AND_RESTORE.md section 3 step 3: the SAS is mandatory; a live video call is strongly advised.
            Caption(stringResource(R.string.pair_restore_video))
            if (phase.restoreSource) Caption(stringResource(R.string.pair_restore_warning))
        }
        Spacer(Modifier.height(Nook.spacing.xl))
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .fillMaxWidth()
                .background(Nook.colors.surface, Nook.shapes.card)
                .padding(vertical = Nook.spacing.lg)
                // One announcement for the four words, read in order.
                .clearAndSetSemantics { contentDescription = spoken },
        ) {
            phase.words.forEach { word ->
                Text(text = word, style = Nook.type.display, color = Nook.colors.textPrimary)
            }
        }
        Spacer(Modifier.height(Nook.spacing.lg))
        when {
            phase.ownConfirmed -> StatusLine(stringResource(R.string.pair_compare_waiting_partner))
            phase.partnerConfirmed -> StatusLine(stringResource(R.string.pair_compare_partner_done))
            else -> Unit
        }
        Caption(stringResource(R.string.pair_compare_deadline, durationText(remaining)))
        Notice(notice)
        Spacer(Modifier.height(Nook.spacing.lg))
        if (phase.ownConfirmed) {
            // The verified token is already out, so "It does not match" would be a promise Nook cannot keep: the
            // partner may have finished. Cancel, with honest copy, instead (ADR-047 item 3).
            Caption(stringResource(R.string.pair_compare_after_confirm))
            Spacer(Modifier.height(Nook.spacing.sm))
            NookQuietButton(
                text = stringResource(R.string.pair_cancel),
                onClick = viewModel::cancel,
                enabled = !ui.busy,
                modifier = Modifier.fillMaxWidth(),
            )
        } else {
            NookPrimaryButton(
                text = stringResource(R.string.pair_compare_match),
                onClick = viewModel::confirmMatch,
                enabled = !ui.busy,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(Nook.spacing.sm))
            NookDangerButton(
                text = stringResource(R.string.pair_compare_no_match),
                onClick = viewModel::rejectMatch,
                enabled = !ui.busy,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun VerifiedPage(onContinue: () -> Unit) {
    Page {
        Title(stringResource(R.string.pair_verified_title))
        Body(stringResource(R.string.pair_verified_body))
        Spacer(Modifier.height(Nook.spacing.xl))
        NookPrimaryButton(
            text = stringResource(R.string.pair_continue),
            onClick = onContinue,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun FailedPage(failure: PairingFailure, interference: Boolean, onStartAgain: () -> Unit) {
    val security = interference || failure in SECURITY_FAILURES
    Page {
        Title(stringResource(if (security) R.string.pair_failed_security_title else R.string.pair_failed_title))
        Body(stringResource(failureText(failure)))
        if (interference) {
            Spacer(Modifier.height(Nook.spacing.sm))
            Body(stringResource(R.string.pair_failed_interference))
        }
        Spacer(Modifier.height(Nook.spacing.xl))
        NookPrimaryButton(
            text = stringResource(R.string.pair_start_again),
            onClick = onStartAgain,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private fun failureText(failure: PairingFailure): Int = when (failure) {
    PairingFailure.WordsDidNotMatch -> R.string.pair_failed_words
    PairingFailure.PartnerSaidNoMatch -> R.string.pair_failed_partner_words
    PairingFailure.PartnerCancelled -> R.string.pair_failed_partner_cancelled
    PairingFailure.StoppedBeforeComparing -> R.string.pair_failed_stopped
    PairingFailure.SecurityCheckFailed -> R.string.pair_failed_security
    PairingFailure.InvitationExpired -> R.string.pair_failed_expired
    PairingFailure.VerificationTimedOut -> R.string.pair_failed_timeout
    PairingFailure.Storage -> R.string.pair_failed_storage
}

private fun problemText(problem: PairingProblem): Int = when (problem) {
    PairingProblem.Invalid -> R.string.pair_problem_invalid
    PairingProblem.Expired -> R.string.pair_problem_expired
    PairingProblem.Used -> R.string.pair_problem_used
    PairingProblem.OwnInvitation -> R.string.pair_problem_own
    PairingProblem.NewerVersion -> R.string.pair_problem_newer
    PairingProblem.Revoked -> R.string.pair_problem_revoked
    PairingProblem.AlreadyPaired -> R.string.pair_problem_already
    PairingProblem.ImageUnreadable -> R.string.pair_problem_image
    PairingProblem.NoCodeInImage -> R.string.pair_problem_no_code
    PairingProblem.Unexpected -> R.string.pair_problem_unexpected
}

// ---- building blocks -------------------------------------------------------------------------------------------

@Composable
private fun Page(content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Nook.colors.background)
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = Nook.spacing.lg, vertical = Nook.spacing.xl),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Column(
            modifier = Modifier.widthIn(max = PAGE_MAX_WIDTH),
            horizontalAlignment = Alignment.CenterHorizontally,
            content = content,
        )
    }
}

@Composable
private fun Title(text: String) {
    Text(
        text = text,
        style = Nook.type.headline,
        color = Nook.colors.textPrimary,
        textAlign = TextAlign.Center,
        modifier = Modifier.semantics { heading() },
    )
    Spacer(Modifier.height(Nook.spacing.sm))
}

@Composable
private fun Body(text: String) {
    Text(text = text, style = Nook.type.body, color = Nook.colors.textSecondary, textAlign = TextAlign.Center)
}

@Composable
private fun Caption(text: String, live: Boolean = false) {
    Text(
        text = text,
        style = Nook.type.caption,
        color = Nook.colors.textSecondary,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .padding(top = Nook.spacing.xs)
            .then(if (live) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier),
    )
}

@Composable
private fun StatusLine(text: String) {
    Text(
        text = text,
        style = Nook.type.label,
        color = Nook.colors.textPrimary,
        textAlign = TextAlign.Center,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/** The connection notice (ADR-051): announced politely, never blocking, gone as soon as the cause is. */
@Composable
private fun Notice(notice: ConnectionNotice) {
    val text = when (notice) {
        ConnectionNotice.None -> return
        ConnectionNotice.Offline -> R.string.pair_notice_offline
        ConnectionNotice.HelpersUnreachable -> R.string.pair_notice_helpers
    }
    Spacer(Modifier.height(Nook.spacing.md))
    Text(
        text = stringResource(text),
        style = Nook.type.body,
        color = Nook.colors.textPrimary,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .background(Nook.colors.surfaceRaised, Nook.shapes.card)
            .padding(Nook.spacing.md)
            .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun Problem(problem: PairingProblem?) {
    if (problem == null) return
    Spacer(Modifier.height(Nook.spacing.lg))
    Text(
        text = stringResource(problemText(problem)),
        style = Nook.type.body,
        color = Nook.colors.textPrimary,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .background(Nook.colors.surfaceRaised, Nook.shapes.card)
            .padding(Nook.spacing.md)
            .semantics { liveRegion = LiveRegionMode.Polite },
    )
}

/** Milliseconds left until [deadline], refreshed every second; never negative. */
@Composable
private fun rememberRemaining(deadline: Long, now: () -> Long): Long {
    val remaining by produceState(initialValue = (deadline - now()).coerceAtLeast(0), deadline) {
        while (true) {
            value = (deadline - now()).coerceAtLeast(0)
            delay(TICK_MILLIS)
        }
    }
    return remaining
}

/** Whole minutes, rounded up, so the text changes once a minute and screen readers are not flooded. */
@Composable
private fun durationText(millis: Long): String {
    val minutes = ((millis + MINUTE_MILLIS - 1) / MINUTE_MILLIS).toInt()
    return if (millis < MINUTE_MILLIS) {
        stringResource(R.string.pair_under_a_minute)
    } else {
        pluralStringResource(R.plurals.pair_minutes, minutes, minutes)
    }
}

private val SECURITY_FAILURES = setOf(
    PairingFailure.WordsDidNotMatch,
    PairingFailure.PartnerSaidNoMatch,
    PairingFailure.SecurityCheckFailed,
)

private val PAGE_MAX_WIDTH = 480.dp
private val PROGRESS_SIZE = 40.dp
private const val TICK_MILLIS = 1_000L
private const val MINUTE_MILLIS = 60_000L
