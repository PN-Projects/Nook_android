package nook.feature.call

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.PowerManager
import android.text.format.DateFormat
import android.view.WindowManager
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.designsystem.theme.inkOn
import nook.feature.call.mode.CallMode
import nook.feature.call.mode.CallModePolicy
import nook.feature.call.mode.CallModeState
import nook.feature.call.mode.SleepTimerOption

/**
 * A Sleep call (ADR-096, COUPLE_FEATURES.md section F): a near-black screen with a dim night clock, the call's status,
 * the timer choices, Cover (one tap, FR-CALL-4) and large Speaker, Mute and End buttons (88 dp for Mute and End,
 * never smaller than 48 dp).
 *
 * - The screen is kept on, as in every call ([CallModePolicy.keepsScreenOn]): a screen timeout stops the activity,
 *   the app lock then locks storage and ADR-061 ends the call (security review H-1). Sleep never weakens that.
 * - While it shows, the window's brightness is turned right down, and put back when it leaves.
 * - On the earpiece, a proximity wake lock turns the screen off against a cheek or a pillow; never on the speaker.
 *   That is the only way the screen goes dark during a Sleep call (not yet checked on a device that it does not stop
 *   the activity).
 * - Nothing on it moves (only the clock's digits change once a minute), so reduce motion has nothing to remove.
 *   Live reactions do not float here (a flash on a dark screen at night is not wanted); they are live-only anyway.
 */
@Composable
internal fun SleepCallScreen(viewModel: CallViewModel) {
    val view by viewModel.view.collectAsStateWithLifecycle()
    val mode by viewModel.mode.collectAsStateWithLifecycle()
    if (CallModePolicy.keepsScreenOn(CallMode.Sleep)) KeepScreenOn()
    DimWindow()
    ProximityScreenOff(enabled = !view.speakerphone)
    Column(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .safeDrawingPadding()
            .padding(Nook.spacing.lg),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(R.string.call_sleep_title), style = Nook.type.label, color = dim())
        Spacer(Modifier.weight(1f))
        NightClock()
        val status = statusText(view)
        if (status.isNotEmpty()) {
            Spacer(Modifier.height(Nook.spacing.sm))
            Text(
                status,
                style = Nook.type.body,
                color = dim(),
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (view.covered) {
            // A cover carried over from an earlier call is never silent here (FR-CALL-4).
            Spacer(Modifier.height(Nook.spacing.sm))
            Text(
                stringResource(R.string.call_covered),
                style = Nook.type.body,
                color = dim(),
                textAlign = TextAlign.Center,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        Spacer(Modifier.weight(1f))
        SleepTimerChoices(mode, viewModel)
        Spacer(Modifier.height(Nook.spacing.md))
        Text(
            stringResource(R.string.call_sleep_hint),
            style = Nook.type.caption,
            color = dim(),
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(Nook.spacing.md))
        CoverChip(view.covered, viewModel::toggleCover)
        Spacer(Modifier.height(Nook.spacing.md))
        SleepControls(view.speakerphone, view.local.microphoneOn, viewModel)
    }
}

@Composable
private fun dim(): Color = Nook.colors.onMedia.copy(alpha = DIM_ALPHA)

/** Hours and minutes on the phone's own 12 or 24 hour clock, updated on each minute. */
@Composable
private fun NightClock() {
    val context = LocalContext.current
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) {
        while (true) {
            now = System.currentTimeMillis()
            delay(MINUTE_MILLIS - now % MINUTE_MILLIS)
        }
    }
    val text = remember(now, context) { DateFormat.getTimeFormat(context).format(now) }
    Text(text, color = dim(), fontSize = CLOCK_SIZE, style = Nook.type.title)
}

@Composable
private fun SleepTimerChoices(mode: CallModeState, viewModel: CallViewModel) {
    val selected = (mode as? CallModeState.Running)?.sleepTimer ?: SleepTimerOption.Off
    var left by remember { mutableStateOf(viewModel.sleepRemaining()) }
    LaunchedEffect(mode) {
        while (true) {
            left = viewModel.sleepRemaining()
            delay(TIMER_TICK_MILLIS)
        }
    }
    Text(stringResource(R.string.call_sleep_timer), style = Nook.type.label, color = dim())
    Spacer(Modifier.height(Nook.spacing.xs))
    Row(
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
        modifier = Modifier.horizontalScroll(rememberScrollState()),
    ) {
        SleepTimerOption.entries.forEach { option ->
            TimerChip(option, selected = option == selected) { viewModel.setSleepTimer(option) }
        }
    }
    left?.let { millis ->
        val (hours, minutes) = remainingParts(millis)
        val amount = if (hours > 0) {
            stringResource(R.string.call_sleep_left_hours, hours, minutes)
        } else {
            stringResource(R.string.call_sleep_left_minutes, minutes)
        }
        Spacer(Modifier.height(Nook.spacing.xs))
        Text(
            stringResource(R.string.call_sleep_ends_in, amount),
            style = Nook.type.caption,
            color = dim(),
        )
    }
}

@Composable
private fun TimerChip(option: SleepTimerOption, selected: Boolean, onClick: () -> Unit) {
    val label = when (option) {
        SleepTimerOption.Off -> R.string.call_sleep_timer_off
        SleepTimerOption.Minutes30 -> R.string.call_sleep_timer_30
        SleepTimerOption.Hour1 -> R.string.call_sleep_timer_60
        SleepTimerOption.Hours2 -> R.string.call_sleep_timer_120
        SleepTimerOption.UntilMorning -> R.string.call_sleep_timer_morning
    }
    val ink = Nook.colors.onMedia.copy(alpha = DIM_ALPHA)
    Text(
        text = stringResource(label),
        style = Nook.type.label,
        color = if (selected) inkOn(ink) else ink,
        modifier = Modifier
            .sizeIn(minHeight = Nook.spacing.minTouchTarget)
            .clip(Nook.shapes.pill)
            .background(if (selected) ink else Nook.colors.scrim)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.sm),
    )
}

/** Cover and Uncover, one tap away and never hidden (FR-CALL-4, UX_SPEC.md 3.4), at least 48 dp tall. */
@Composable
private fun CoverChip(covered: Boolean, onClick: () -> Unit) {
    val ink = Nook.colors.onMedia.copy(alpha = DIM_ALPHA)
    Text(
        text = stringResource(if (covered) R.string.call_uncover else R.string.call_cover),
        style = Nook.type.label,
        color = if (covered) inkOn(ink) else ink,
        modifier = Modifier
            .sizeIn(minHeight = Nook.spacing.minTouchTarget, minWidth = Nook.spacing.minTouchTarget)
            .clip(Nook.shapes.pill)
            .background(if (covered) ink else Nook.colors.scrim)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = Nook.spacing.lg, vertical = Nook.spacing.sm),
    )
}

@Composable
private fun SleepControls(speaker: Boolean, microphoneOn: Boolean, viewModel: CallViewModel) {
    val ink = Nook.colors.onMedia.copy(alpha = DIM_ALPHA)
    Row(
        horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        NookIconButton(
            icon = if (speaker) NookIcons.Speaker else NookIcons.SpeakerOff,
            label = stringResource(if (speaker) R.string.call_earpiece else R.string.call_speaker),
            onClick = viewModel::toggleSpeaker,
            tint = ink,
            container = Nook.colors.scrim,
            size = SIDE_SIZE,
        )
        NookIconButton(
            icon = if (microphoneOn) NookIcons.Mic else NookIcons.MicOff,
            label = stringResource(if (microphoneOn) R.string.call_mute else R.string.call_unmute),
            onClick = viewModel::toggleMicrophone,
            tint = if (microphoneOn) ink else inkOn(ink),
            container = if (microphoneOn) Nook.colors.scrim else ink,
            size = BIG_SIZE,
            iconSize = BIG_ICON,
        )
        NookIconButton(
            icon = NookIcons.CallEnd,
            label = stringResource(R.string.call_end),
            onClick = viewModel::hangup,
            tint = inkOn(Nook.colors.danger),
            container = Nook.colors.danger.copy(alpha = END_ALPHA),
            size = BIG_SIZE,
            iconSize = BIG_ICON,
        )
    }
}

/** Whole hours and minutes left, rounded up so the last minute reads "1 min" until the end. O(1). */
internal fun remainingParts(millis: Long): Pair<Long, Long> {
    val minutes = (millis.coerceAtLeast(0) / MINUTE_MILLIS + if (millis % MINUTE_MILLIS > 0) 1 else 0)
        .coerceAtLeast(1)
    return minutes / MINUTES_PER_HOUR to minutes % MINUTES_PER_HOUR
}

/** Turns the window's brightness right down while composed, and back to what it was afterwards. */
@Composable
private fun DimWindow() {
    val activity = LocalContext.current.findActivity()
    DisposableEffect(activity) {
        val window = activity?.window
        val before = window?.attributes?.screenBrightness
        window?.let { it.attributes = it.attributes.apply { screenBrightness = SLEEP_BRIGHTNESS } }
        onDispose {
            window?.let {
                it.attributes = it.attributes.apply {
                    screenBrightness = before ?: WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
            }
        }
    }
}

/**
 * Holds a proximity wake lock while [enabled] (the earpiece): the screen goes off when the phone is against a cheek
 * or a pillow. Not reference counted; released on leave with "wait for no proximity", and bounded by a timeout at the
 * call limit as a backstop. Phones without the sensor get nothing.
 */
@Composable
private fun ProximityScreenOff(enabled: Boolean) {
    val context = LocalContext.current
    DisposableEffect(context, enabled) {
        val power = context.getSystemService(PowerManager::class.java)
        val lock = power
            ?.takeIf { enabled && it.isWakeLockLevelSupported(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK) }
            ?.newWakeLock(PowerManager.PROXIMITY_SCREEN_OFF_WAKE_LOCK, PROXIMITY_TAG)
            ?.apply {
                setReferenceCounted(false)
                runCatching { acquire(MAX_PROXIMITY_MILLIS) }
            }
        onDispose {
            lock?.let { held ->
                runCatching { if (held.isHeld) held.release(PowerManager.RELEASE_FLAG_WAIT_FOR_NO_PROXIMITY) }
            }
        }
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

private const val DIM_ALPHA = 0.55f
private const val END_ALPHA = 0.8f
private const val SLEEP_BRIGHTNESS = 0.02f
private const val MINUTE_MILLIS = 60_000L
private const val MINUTES_PER_HOUR = 60L
private const val TIMER_TICK_MILLIS = 15_000L

/** Neutral: lock names appear in system battery statistics. */
private const val PROXIMITY_TAG = "nook:call"

/** The call limit (12 hours, ADR-062) plus a minute. */
private const val MAX_PROXIMITY_MILLIS = 12 * 60 * 60 * 1_000L + 60_000L
private val BIG_SIZE = 88.dp
private val BIG_ICON = 36.dp
private val SIDE_SIZE = 64.dp
private val CLOCK_SIZE = 64.sp
