package nook.feature.chat.voice

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.delay
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.media.VoiceRecorder
import nook.feature.chat.R
import java.io.File

/**
 * Where a recording goes: a new private temporary file (null while locked), a file that will not be sent (shredded
 * at once), and a finished one to send. Provided by the chat's media view model.
 */
class VoiceSink(
    val newFile: () -> File?,
    val discard: (File) -> Unit,
    val send: (File) -> Unit,
)

/**
 * The composer's voice recording (ADR-091): the [VoiceGesture] state machine plus the side effects it drives, the
 * platform recorder and the temporary file. A recording that is not sent is shredded on every path: cancelled,
 * too short, the screen left, the app locked or covered (security review M7).
 */
@Stable
class VoiceComposer internal constructor(
    private val context: Context,
    private val gesture: VoiceGesture,
    private val sink: () -> VoiceSink,
    private val askPermission: () -> Unit,
    private val beforeRecording: () -> Unit,
) {
    private val recorder = VoiceRecorder(context)
    private var file: File? = null

    var state: VoiceGesture.State by mutableStateOf(VoiceGesture.State.Idle)
        private set

    /** "Hold to record" shows after a tap too short to be a note. */
    var hint: Boolean by mutableStateOf(false)
        internal set

    val recording: Boolean get() = state is VoiceGesture.State.Holding || state is VoiceGesture.State.Locked

    val elapsedMillis: Long get() = gesture.elapsed(SystemClock.elapsedRealtime())

    /** The finger went down on the microphone: true when recording started. */
    fun press(): Boolean = begin { gesture.press(it) }

    /** Hands-free from the start: the attach menu's Voice note, or TalkBack's activate action. */
    fun startLocked(): Boolean = begin { gesture.startLocked(it) }

    fun drag(dx: Float, dy: Float) = settle(gesture.drag(dx, dy))

    fun release() = settle(gesture.release(SystemClock.elapsedRealtime()))

    fun send() = settle(gesture.send(SystemClock.elapsedRealtime()))

    fun cancel() = settle(gesture.cancel())

    private fun begin(start: (Long) -> VoiceGesture.State): Boolean {
        if (recording) return false
        if (!granted()) {
            askPermission()
            return false
        }
        val target = sink().newFile() ?: return false
        beforeRecording()
        if (!recorder.start(target)) {
            sink().discard(target)
            return false
        }
        file = target
        hint = false
        state = start(SystemClock.elapsedRealtime())
        return true
    }

    private fun settle(next: VoiceGesture.State) {
        state = next
        val done = next as? VoiceGesture.State.Done ?: return
        val recorded = file
        file = null
        if (done.result == VoiceGesture.Result.Send) {
            // Nothing captured (stopped at once): the empty file is shredded, never offered.
            val usable = recorder.stop()
            recorded?.let { if (usable) sink().send(it) else sink().discard(it) }
        } else {
            recorder.cancel()
            recorded?.let(sink().discard)
            hint = done.result == VoiceGesture.Result.TooShort
        }
        state = gesture.reset()
    }

    private fun granted(): Boolean {
        val answer = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
        return answer == PackageManager.PERMISSION_GRANTED
    }
}

/**
 * The composer's recorder. It cancels (and shreds) whatever is being recorded when the screen pauses, when the
 * composable leaves, and when [contentShown] goes false (lock, cover).
 */
@Composable
fun rememberVoiceComposer(sink: VoiceSink, contentShown: Boolean, beforeRecording: () -> Unit): VoiceComposer {
    val context = LocalContext.current
    val density = LocalDensity.current
    val currentSink by rememberUpdatedState(sink)
    val currentBefore by rememberUpdatedState(beforeRecording)
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val composer = remember(context, density) {
        VoiceComposer(
            context = context,
            gesture = with(density) { VoiceGesture(cancelPx = CANCEL_DISTANCE.toPx(), lockPx = LOCK_DISTANCE.toPx()) },
            sink = { currentSink },
            askPermission = { ask.launch(Manifest.permission.RECORD_AUDIO) },
            beforeRecording = { currentBefore() },
        )
    }
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner, composer) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) composer.cancel()
        }
        owner.lifecycle.addObserver(observer)
        onDispose {
            owner.lifecycle.removeObserver(observer)
            composer.cancel()
        }
    }
    LaunchedEffect(contentShown) { if (!contentShown) composer.cancel() }
    LaunchedEffect(composer.hint) {
        if (composer.hint) {
            delay(HINT_MILLIS)
            composer.hint = false
        }
    }
    return composer
}

/**
 * The microphone: hold to record, slide left to cancel, slide up to lock, release to send. TalkBack's activate
 * action starts a hands-free recording instead, since a screen reader cannot hold.
 */
@Composable
fun HoldToRecordMic(composer: VoiceComposer, modifier: Modifier = Modifier) {
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val haptics = LocalHapticFeedback.current
    val holding = composer.state is VoiceGesture.State.Holding
    val description = stringResource(R.string.voice_mic)
    val handsFree = stringResource(R.string.voice_hands_free)
    val scale = if (holding && !reduceMotion()) HELD_SCALE else 1f
    Box(
        modifier
            .size(Nook.spacing.minTouchTarget)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(CircleShape)
            .background(if (holding) Nook.colors.us else Nook.colors.surface)
            .semantics {
                contentDescription = description
                role = Role.Button
                onClick(label = handsFree) { composer.startLocked() }
            }
            .pointerInput(composer, rtl) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    if (!composer.press()) return@awaitEachGesture
                    haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                    down.consume()
                    var lifted = false
                    while (composer.state is VoiceGesture.State.Holding) {
                        val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                        change.consume()
                        if (!change.pressed) {
                            lifted = true
                            composer.release()
                        } else {
                            val dx = change.position.x - down.position.x
                            composer.drag(if (rtl) -dx else dx, change.position.y - down.position.y)
                        }
                    }
                    // The pointer went away without lifting (the system took the gesture): nothing is sent.
                    if (!lifted && composer.state is VoiceGesture.State.Holding) composer.cancel()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        NookIcon(NookIcons.Mic, tint = if (holding) Nook.colors.background else Nook.colors.textPrimary)
    }
}

/**
 * What replaces the text field while recording: a pulsing dot (steady with reduce motion) and the elapsed time;
 * while held, "Slide to cancel" that follows the finger and the lock hint; once locked, Cancel and Send.
 */
@Composable
fun RecordingStrip(composer: VoiceComposer, modifier: Modifier = Modifier) {
    var now by remember { mutableLongStateOf(composer.elapsedMillis) }
    LaunchedEffect(composer) {
        while (true) {
            now = composer.elapsedMillis
            delay(TICK_MILLIS)
        }
    }
    val state = composer.state
    Row(
        modifier.heightIn(min = Nook.spacing.minTouchTarget).padding(start = Nook.spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        PulsingDot()
        Text(voiceTime(now), style = Nook.type.body, color = Nook.colors.textPrimary)
        when (state) {
            is VoiceGesture.State.Holding -> {
                val shift = with(LocalDensity.current) { (state.dragX * HINT_FOLLOW).toDp() }
                Text(
                    stringResource(R.string.voice_slide_cancel),
                    style = Nook.type.label,
                    color = Nook.colors.textSecondary,
                    maxLines = 1,
                    modifier = Modifier
                        .weight(1f)
                        .offset { IntOffset(shift.roundToPx(), 0) },
                )
                NookIcon(NookIcons.Lock, tint = Nook.colors.textSecondary, size = LOCK_ICON)
            }
            is VoiceGesture.State.Locked -> {
                Box(Modifier.weight(1f))
                NookCompactButton(text = stringResource(R.string.voice_cancel), onClick = composer::cancel)
                NookIconButton(
                    icon = NookIcons.Send,
                    label = stringResource(R.string.voice_send),
                    onClick = composer::send,
                    tint = Nook.colors.background,
                    container = Nook.colors.us,
                )
            }
            else -> Box(Modifier.weight(1f))
        }
    }
}

/** The recording light: pulses, or holds steady when motion is reduced. TalkBack reads it as "Recording". */
@Composable
private fun PulsingDot() {
    val description = stringResource(R.string.media_recording)
    val steady = reduceMotion()
    val alpha = if (steady) {
        1f
    } else {
        val pulse = rememberInfiniteTransition(label = "recording")
        val value by pulse.animateFloat(
            initialValue = 1f,
            targetValue = DIM_ALPHA,
            animationSpec = infiniteRepeatable(tween(PULSE_MILLIS), RepeatMode.Reverse),
            label = "recording-dot",
        )
        value
    }
    Box(
        Modifier
            .size(DOT)
            .alpha(alpha)
            .background(Nook.colors.danger, CircleShape)
            .semantics { contentDescription = description },
    )
}

/**
 * What the composer shows around the microphone (FR-MEDIA-5, FR-MEDIA-19, ADR-091 item 2): the protection chip
 * whenever a new message can be written or recorded (not while editing), and, for as long as a note records, the
 * send preview's "verified and encrypted" line and, when protected, its best-effort caption, since a held note
 * skips that preview. O(1).
 */
internal data class VoiceDisclosure(val protectChip: Boolean, val verified: Boolean, val bestEffort: Boolean)

internal fun voiceDisclosure(editing: Boolean, recording: Boolean, protect: Boolean): VoiceDisclosure =
    VoiceDisclosure(protectChip = !editing, verified = recording, bestEffort = recording && protect)

/** The send preview's lines for a held note, above the recording strip (FR-MEDIA-5, FR-MEDIA-19). */
@Composable
fun RecordingDisclosure(partnerName: String, bestEffort: Boolean, modifier: Modifier = Modifier) {
    Column(
        modifier.padding(horizontal = Nook.spacing.sm, vertical = Nook.spacing.xxs),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
    ) {
        Text(
            if (partnerName.isEmpty()) {
                stringResource(R.string.media_verified_plain)
            } else {
                stringResource(R.string.media_verified, partnerName)
            },
            style = Nook.type.caption,
            color = Nook.colors.success,
        )
        if (bestEffort) {
            Text(
                stringResource(R.string.media_protect_best_effort),
                style = Nook.type.caption,
                color = Nook.colors.textSecondary,
            )
        }
    }
}

/** The hint after a tap too short to record. */
@Composable
fun HoldToRecordHint(modifier: Modifier = Modifier) {
    Text(
        stringResource(R.string.voice_hold_hint),
        style = Nook.type.caption,
        color = Nook.colors.textSecondary,
        modifier = modifier.padding(horizontal = Nook.spacing.sm, vertical = Nook.spacing.xxs),
    )
}

private val CANCEL_DISTANCE = 120.dp
private val LOCK_DISTANCE = 80.dp
private val DOT = 10.dp
private val LOCK_ICON = 18.dp
private const val HELD_SCALE = 1.3f
private const val HINT_FOLLOW = 0.5f
private const val DIM_ALPHA = 0.3f
private const val PULSE_MILLIS = 600
private const val TICK_MILLIS = 200L
private const val HINT_MILLIS = 2_500L
