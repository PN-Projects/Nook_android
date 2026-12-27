package nook.feature.intimacy.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.component.NookSectionHeader
import nook.core.designsystem.component.NookSwitchRow
import nook.core.designsystem.secure.ProtectFromCapture
import nook.core.designsystem.theme.Nook
import nook.feature.intimacy.OpenView
import nook.feature.intimacy.Phase
import nook.feature.intimacy.R
import nook.feature.intimacy.SpaceState
import nook.feature.intimacy.call.CallChoice
import nook.feature.intimacy.wire.ActivityKind

/**
 * "A private call" inside Just us (INTIMACY_MODE.md section 3.6, ADR-121 item 1): the mutual consent check (a proposal
 * the partner joins, saying who will see what), the person's own choices (camera starts off unless they choose, lights
 * low), lighting tips, and the waiting and paused states. The call itself starts on both phones only once both joined.
 */
@Composable
internal fun CallPage(view: OpenView, viewModel: JustUsCallViewModel = hiltViewModel()) {
    val busy by viewModel.busy.collectAsStateWithLifecycle()
    val choice by viewModel.choice.collectAsStateWithLifecycle()
    val problem by viewModel.problem.collectAsStateWithLifecycle()
    val activity = view.activity
    val call = activity.session?.kind == ActivityKind.Call
    Column(verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm)) {
        if (problem != null) Problem(problem)
        Quiet(stringResource(R.string.justus_call_body))
        val phase = activity.phase
        when {
            !call && (phase is Phase.Proposed || phase == Phase.Running || phase is Phase.Paused) ->
                Quiet(stringResource(R.string.justus_call_busy))
            phase is Phase.Proposed && phase.byMe -> Quiet(stringResource(R.string.justus_call_waiting))
            phase is Phase.Proposed -> {
                Quiet(stringResource(R.string.justus_call_invite))
                Choices(choice, viewModel::choose)
                Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                    NookQuietButton(
                        stringResource(R.string.justus_cards_decline),
                        { viewModel.consent(Consent.Decline) },
                    )
                    NookPrimaryButton(
                        stringResource(R.string.justus_call_join),
                        { viewModel.consent(Consent.Join) },
                        enabled = !busy,
                    )
                }
            }
            phase == Phase.Running -> Quiet(stringResource(R.string.justus_call_on))
            phase is Phase.Paused -> PausedCard(phase)
            else -> {
                if (phase is Phase.Ended && call) Quiet(stringResource(R.string.justus_call_ended))
                Choices(choice, viewModel::choose)
                NookPrimaryButton(
                    stringResource(R.string.justus_call_start),
                    { viewModel.propose(view.agreed) },
                    enabled = !busy,
                )
            }
        }
        LightingTips()
    }
}

@Composable
private fun Choices(choice: CallChoice, onChoose: (CallChoice) -> Unit) {
    NookSwitchRow(
        title = stringResource(R.string.justus_call_camera),
        supporting = stringResource(R.string.justus_call_camera_hint),
        checked = choice.cameraOn,
        onCheckedChange = { onChoose(choice.copy(cameraOn = it)) },
    )
    NookSwitchRow(
        title = stringResource(R.string.justus_call_lights_low),
        supporting = stringResource(R.string.justus_call_lights_low_hint),
        checked = choice.lightsLow,
        onCheckedChange = { onChoose(choice.copy(lightsLow = it)) },
    )
}

@Composable
private fun LightingTips() {
    Panel {
        NookSectionHeader(stringResource(R.string.justus_call_tips_title))
        Small(stringResource(R.string.justus_call_tips))
    }
}

/**
 * The consent bar over an Intimacy call (ADR-121 item 1), placed by the app above the call screen. It shows only while
 * the section is open and its activity is an Intimacy call: Pause (or Resume, for the person who paused), Stop, lights
 * low and "End and lock", on both phones. Pause turns both cameras off at once; Stop ends the call. It holds the secure
 * flag like every part of the section, and dims the screen while lights low is on (reduce motion: nothing animates).
 */
@Composable
fun JustUsCallBar(modifier: Modifier = Modifier, viewModel: JustUsCallViewModel = hiltViewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val view = (state as? SpaceState.Open)?.view ?: return
    val activity = view.activity
    if (activity.session?.kind != ActivityKind.Call) return
    val phase = activity.phase
    if (phase !is Phase.Proposed && phase != Phase.Running && phase !is Phase.Paused) return
    // First: the bar is part of the section, always secure (ADR-059).
    ProtectFromCapture()
    val choice by viewModel.choice.collectAsStateWithLifecycle()
    if (choice.lightsLow) DimScreen()
    var confirmEnd by rememberSaveable { mutableStateOf(false) }
    Column(
        modifier
            .safeDrawingPadding()
            .padding(Nook.spacing.sm)
            .clip(Nook.shapes.card)
            .background(Nook.colors.surface)
            .padding(Nook.spacing.sm),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val status = when {
            phase is Phase.Paused && phase.byMe -> R.string.justus_call_paused_me
            phase is Phase.Paused -> R.string.justus_call_paused_partner
            phase is Phase.Proposed -> R.string.justus_call_waiting
            else -> R.string.justus_call_bar
        }
        Text(
            stringResource(status),
            style = Nook.type.label,
            color = Nook.colors.textPrimary,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            when {
                phase is Phase.Paused && phase.byMe ->
                    NookCompactButton(stringResource(R.string.justus_resume), { viewModel.consent(Consent.Resume) })
                phase == Phase.Running || phase is Phase.Paused ->
                    NookCompactButton(stringResource(R.string.justus_pause), { viewModel.consent(Consent.Pause) })
                else -> Unit
            }
            NookCompactButton(stringResource(R.string.justus_stop), { viewModel.consent(Consent.Stop) })
            val lights = if (choice.lightsLow) R.string.justus_call_lights_up else R.string.justus_call_lights_down
            NookCompactButton(
                stringResource(lights),
                { viewModel.choose(choice.copy(lightsLow = !choice.lightsLow)) },
            )
            NookCompactButton(stringResource(R.string.justus_call_end_lock), { confirmEnd = true })
        }
        if (confirmEnd) {
            Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
                NookQuietButton(stringResource(R.string.justus_cancel), { confirmEnd = false })
                NookPrimaryButton(stringResource(R.string.justus_call_end_lock_confirm), {
                    confirmEnd = false
                    viewModel.endAndLock()
                })
            }
        }
    }
}

/** Lowers this window's brightness while composed ("lights low"), and gives the person's own setting back after. */
@Composable
private fun DimScreen() {
    val context = LocalContext.current
    DisposableEffect(context) {
        val window = context.activity()?.window
        val before = window?.attributes?.screenBrightness
        if (window != null) window.attributes = window.attributes.apply { screenBrightness = LOW_BRIGHTNESS }
        onDispose {
            if (window != null && before != null) {
                window.attributes = window.attributes.apply { screenBrightness = before }
            }
        }
    }
}

private tailrec fun Context.activity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.activity()
    else -> null
}

private const val LOW_BRIGHTNESS = 0.3f
