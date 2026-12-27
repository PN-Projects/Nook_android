package nook.feature.call.byhand

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookSecretTextField
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.secure.SensitiveClipboard
import nook.core.designsystem.theme.Nook
import nook.core.protocol.signaling.ManualCode
import nook.core.rtc.CallView
import nook.core.rtc.PeerState
import nook.core.signaling.manual.ManualOutbound
import nook.feature.call.ByHandView
import nook.feature.call.R

/**
 * "Can't reach the meeting point" (ADR-116, UX_SPEC.md section 3.4): shown when no rendezvous broker is connected for
 * 20 seconds, or a call ended because none could be reached, with the one action that still works.
 */
@Composable
fun MeetingPointCard(onConnectByHand: () -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(Nook.shapes.card)
            .background(Nook.colors.surface)
            .border(1.dp, Nook.colors.hairline, Nook.shapes.card)
            .padding(Nook.spacing.md)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Text(
            stringResource(R.string.byhand_meeting_point_title),
            style = Nook.type.title,
            color = Nook.colors.textPrimary,
        )
        Spacer(Modifier.height(Nook.spacing.xs))
        Text(
            stringResource(R.string.byhand_meeting_point_body),
            style = Nook.type.body,
            color = Nook.colors.textSecondary,
        )
        Spacer(Modifier.height(Nook.spacing.sm))
        NookPrimaryButton(text = stringResource(R.string.byhand_connect), onClick = onConnectByHand)
    }
}

/** Whether the call screen shows the code exchange instead of the call (ADR-116): by hand and not connected yet. */
internal fun CallView.showsByHand(): Boolean =
    byHand && (state == PeerState.Preparing || state == PeerState.Signaling || state == PeerState.Connecting)

/**
 * The call screen while a call by hand is being set up (ADR-116): which phone goes first, this phone's code as cycling
 * QR parts with Copy and Share, and the partner's code read with Nook's own scanner or pasted. The code is a sealed,
 * signed envelope, so showing or sharing it reveals nothing; the paste field is the design system's secret field.
 */
@Composable
fun ByHandPanel(view: CallView, viewModel: ByHandViewModel = hiltViewModel()) {
    val byHand by viewModel.byHand.collectAsStateWithLifecycle()
    val problem by viewModel.codeProblem.collectAsStateWithLifecycle()
    val context = LocalContext.current
    var scanning by remember { mutableStateOf(false) }
    var cameraDenied by remember { mutableStateOf(false) }
    var cameraFailed by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        cameraDenied = !granted
        if (granted) {
            viewModel.startScan()
            scanning = true
        }
    }
    val scan = {
        cameraFailed = false
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            viewModel.startScan()
            scanning = true
        } else {
            permission.launch(Manifest.permission.CAMERA)
        }
    }
    if (scanning) {
        ScannerScreen(
            viewModel,
            onClose = { scanning = false },
            onFailed = {
                scanning = false
                cameraFailed = true
            },
        )
        return
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(Nook.colors.background)
            .safeDrawingPadding()
            .verticalScroll(rememberScrollState())
            .padding(Nook.spacing.md),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
    ) {
        Text(stringResource(R.string.byhand_title), style = Nook.type.headline, color = Nook.colors.textPrimary)
        val current = byHand
        if (current == null) {
            Status(stringResource(R.string.byhand_preparing))
        } else {
            Steps(current, view, onScan = scan, onPaste = viewModel::readPasted)
        }
        problem?.let { Status(stringResource(it.text()), danger = it != CodeProblem.StillChecking) }
        if (cameraDenied) Status(stringResource(R.string.byhand_camera_denied), danger = true)
        if (cameraFailed) Status(stringResource(R.string.byhand_camera_failed), danger = true)
        Spacer(Modifier.height(Nook.spacing.sm))
        NookQuietButton(text = stringResource(R.string.byhand_cancel), onClick = viewModel::cancel)
    }
}

@Composable
private fun Steps(current: ByHandView, view: CallView, onScan: () -> Unit, onPaste: (CharSequence) -> Unit) {
    Text(
        stringResource(if (current.offerer) R.string.byhand_intro_first else R.string.byhand_intro_second),
        style = Nook.type.body,
        color = Nook.colors.textSecondary,
        textAlign = TextAlign.Center,
    )
    val connecting = view.state == PeerState.Connecting && current.offerer && current.partnerCodeRead
    when {
        connecting -> Status(stringResource(R.string.byhand_connecting))
        current.offerer -> {
            OwnCode(current.code)
            if (current.code is ManualOutbound.Ready) {
                Step(stringResource(R.string.byhand_step_read_then))
                ReadCode(onScan, onPaste)
            }
        }
        !current.partnerCodeRead -> {
            Step(stringResource(R.string.byhand_step_read))
            ReadCode(onScan, onPaste)
        }
        else -> {
            OwnCode(current.code)
            if (current.code is ManualOutbound.Ready) Status(stringResource(R.string.byhand_waiting_partner))
        }
    }
}

/** This phone's code: being made, failed, or ready to show, copy and share. */
@Composable
private fun OwnCode(code: ManualOutbound) {
    when (code) {
        ManualOutbound.Waiting, ManualOutbound.Gathering -> Status(stringResource(R.string.byhand_preparing))
        is ManualOutbound.Failed -> Status(stringResource(R.string.byhand_failed), danger = true)
        is ManualOutbound.Ready -> {
            val context = LocalContext.current
            var copied by remember(code) { mutableStateOf(false) }
            Step(stringResource(R.string.byhand_step_show))
            CyclingCodeQr(
                parts = code.qr,
                description = stringResource(R.string.byhand_qr_description),
                pausedLabel = stringResource(R.string.byhand_qr_paused),
                modifier = Modifier.fillMaxWidth(),
            )
            Text(
                stringResource(R.string.byhand_fresh_hint),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
                textAlign = TextAlign.Center,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
                NookQuietButton(
                    text = stringResource(R.string.byhand_copy),
                    onClick = {
                        SensitiveClipboard.copy(context, code.text)
                        copied = true
                    },
                )
                NookQuietButton(
                    text = stringResource(R.string.byhand_share),
                    onClick = {
                        // Plain text only, no URI grants, as for invitations (ADR-046 item 4).
                        val send = Intent(Intent.ACTION_SEND)
                            .setType("text/plain")
                            .putExtra(Intent.EXTRA_TEXT, code.text)
                        context.startActivity(Intent.createChooser(send, null))
                    },
                )
            }
            if (copied) Status(stringResource(R.string.byhand_copied))
        }
    }
}

/** Reading the partner's code: Nook's own scanner, or the text pasted. */
@Composable
private fun ReadCode(onScan: () -> Unit, onPaste: (CharSequence) -> Unit) {
    var pasting by remember { mutableStateOf(false) }
    // In memory only, never saved state: a code is short-lived.
    val field = remember { TextFieldState() }
    Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
        NookPrimaryButton(text = stringResource(R.string.byhand_scan), onClick = onScan)
        NookQuietButton(text = stringResource(R.string.byhand_paste), onClick = { pasting = true })
    }
    if (pasting) {
        NookSecretTextField(
            state = field,
            label = stringResource(R.string.byhand_paste_field),
            maxLength = ManualCode.MAX_INPUT_LENGTH,
            modifier = Modifier.fillMaxWidth(),
        )
        NookPrimaryButton(
            text = stringResource(R.string.byhand_paste_use),
            onClick = { onPaste(field.text) },
            enabled = field.text.isNotBlank(),
        )
    }
}

/** The scanner over the whole screen, with how many parts were read and a way out. */
@Composable
private fun ScannerScreen(viewModel: ByHandViewModel, onClose: () -> Unit, onFailed: () -> Unit) {
    val progress by viewModel.scanProgress.collectAsStateWithLifecycle()
    Box(Modifier.fillMaxSize().background(Nook.colors.background)) {
        CodeScanner(
            onText = { text -> if (viewModel.scanned(text)) onClose() },
            onFailed = onFailed,
            modifier = Modifier.fillMaxSize(),
        )
        Column(
            Modifier
                .fillMaxWidth()
                .safeDrawingPadding()
                .padding(Nook.spacing.md)
                .clip(Nook.shapes.card)
                .background(Nook.colors.scrim)
                .padding(Nook.spacing.md)
                .semantics { liveRegion = LiveRegionMode.Polite },
        ) {
            Text(stringResource(R.string.byhand_scan_title), style = Nook.type.title, color = Nook.colors.onMedia)
            progress?.let {
                Text(
                    pluralStringResource(R.plurals.byhand_scan_progress, it.total, it.have, it.total),
                    style = Nook.type.body,
                    color = Nook.colors.onMedia,
                )
            }
        }
        NookIconButton(
            icon = NookIcons.Close,
            label = stringResource(R.string.byhand_scan_close),
            onClick = onClose,
            tint = Nook.colors.onMedia,
            container = Nook.colors.scrim,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .safeDrawingPadding()
                .padding(Nook.spacing.lg),
        )
    }
}

@Composable
private fun Step(text: String) {
    Text(text, style = Nook.type.title, color = Nook.colors.textPrimary, textAlign = TextAlign.Center)
}

@Composable
private fun Status(text: String, danger: Boolean = false) {
    Text(
        text,
        style = Nook.type.body,
        color = if (danger) Nook.colors.danger else Nook.colors.textSecondary,
        textAlign = TextAlign.Center,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

private fun CodeProblem.text(): Int = when (this) {
    CodeProblem.TooOld -> R.string.byhand_problem_too_old
    CodeProblem.AlreadyUsed -> R.string.byhand_problem_used
    CodeProblem.NotFromPartner -> R.string.byhand_problem_not_partner
    CodeProblem.Damaged -> R.string.byhand_problem_damaged
    CodeProblem.WrongStep -> R.string.byhand_problem_wrong_step
    CodeProblem.Unsafe -> R.string.byhand_problem_unsafe
    CodeProblem.Unavailable -> R.string.byhand_problem_unavailable
    CodeProblem.StillChecking -> R.string.byhand_problem_checking
}
