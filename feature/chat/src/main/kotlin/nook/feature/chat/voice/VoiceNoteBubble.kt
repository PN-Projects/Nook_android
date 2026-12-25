package nook.feature.chat.voice

import android.provider.Settings
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.media.VaultRef
import nook.core.media.voice.PeakEnvelope
import nook.feature.chat.R

/**
 * What the bubbles need for voice notes, provided once by the conversation: the one player, and [gate], which asks
 * for a fresh lock before a protected note plays (UX_SPEC.md 3.7, the same rule as the viewer). Null outside the
 * conversation, where a voice note keeps its plain "tap to open" tile.
 */
class VoiceNotes(val viewModel: VoiceNoteViewModel, val gate: suspend (protected: Boolean) -> Boolean)

val LocalVoiceNotes = staticCompositionLocalOf<VoiceNotes?> { null }

/**
 * The inline voice note player (ADR-091): play or pause, the waveform that fills as it plays (tap or drag on it to
 * seek), the elapsed or total time, and the speed chip (1x, 1.5x, 2x) while this note is loaded.
 */
@Composable
fun VoiceNoteBubble(
    id: String,
    ref: VaultRef,
    protected: Boolean,
    knownDurationMillis: Long,
    voice: VoiceNotes,
    modifier: Modifier = Modifier,
) {
    val playback by voice.viewModel.playback.collectAsStateWithLifecycle()
    var bars by remember(ref.attachmentId) { mutableStateOf(voice.viewModel.cachedWaveform(ref)) }
    LaunchedEffect(ref.attachmentId) {
        if (bars == null) bars = voice.viewModel.waveform(ref)
    }
    val scope = rememberCoroutineScope()
    val active = playback.id == id
    val playing = playback.isPlaying(id)
    val total = when {
        active && playback.durationMillis > 0 -> playback.durationMillis
        knownDurationMillis > 0 -> knownDurationMillis
        else -> bars?.durationMillis ?: 0
    }
    val onToggle = {
        if (playing) {
            voice.viewModel.toggle(id, ref)
        } else {
            scope.launch { if (voice.gate(protected)) voice.viewModel.toggle(id, ref) }
        }
        Unit
    }
    val onSeek = { fraction: Float ->
        if (seekOpens(active, playback.phase)) {
            scope.launch { if (voice.gate(protected)) voice.viewModel.seek(id, ref, fraction) }
        } else {
            voice.viewModel.seek(id, ref, fraction)
        }
        Unit
    }
    Row(
        modifier.sizeIn(minWidth = MIN_WIDTH),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        PlayButton(active && playback.phase == VoicePhase.Loading, playing, onToggle)
        Column(Modifier.weight(1f)) {
            val heights =
                remember(bars) { PeakEnvelope.display(bars?.peaks() ?: FloatArray(PeakEnvelope.DEFAULT_BARS)) }
            Waveform(heights, playback.progressOf(id), total, onSeek)
            Row(verticalAlignment = Alignment.CenterVertically) {
                val shown = if (active && playback.phase != VoicePhase.Idle) playback.positionMillis else total
                val failed = active && playback.phase == VoicePhase.Failed
                Text(
                    if (failed) stringResource(R.string.voice_failed) else voiceTime(shown),
                    style = Nook.type.caption,
                    color = Nook.colors.textSecondary,
                    modifier = Modifier.weight(1f),
                )
                if (active && playback.phase in SPEED_PHASES) SpeedChip(playback.speed, voice.viewModel::cycleSpeed)
            }
        }
    }
}

@Composable
private fun PlayButton(loading: Boolean, playing: Boolean, onToggle: () -> Unit) {
    if (loading) {
        Box(Modifier.size(Nook.spacing.minTouchTarget), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = Nook.colors.us, strokeWidth = 2.dp, modifier = Modifier.size(24.dp))
        }
    } else {
        NookIconButton(
            icon = if (playing) NookIcons.Pause else NookIcons.Play,
            label = stringResource(if (playing) R.string.voice_pause else R.string.voice_play),
            onClick = onToggle,
            tint = Nook.colors.background,
            container = Nook.colors.us,
        )
    }
}

/**
 * The bars, filled up to [progress] (or to the finger while dragging). 48 dp tall so the whole strip is a touch
 * target; TalkBack reads it as a slider it can move. Mirrored in right-to-left layouts.
 */
@Composable
private fun Waveform(heights: FloatArray, progress: Float, totalMillis: Long, onSeek: (Float) -> Unit) {
    var scrub by remember { mutableStateOf<Float?>(null) }
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val played = Nook.colors.us
    val unplayed = Nook.colors.textSecondary.copy(alpha = UNPLAYED_ALPHA)
    val shown = scrub ?: progress
    val description = stringResource(R.string.voice_waveform, voiceTime(totalMillis))
    Canvas(
        Modifier
            .fillMaxWidth()
            .height(Nook.spacing.minTouchTarget)
            .semantics {
                contentDescription = description
                progressBarRangeInfo = ProgressBarRangeInfo(shown, 0f..1f)
                setProgress { target ->
                    onSeek(target.coerceIn(0f, 1f))
                    true
                }
            }
            .pointerInput(rtl) {
                detectTapGestures { offset -> onSeek(fractionAt(offset.x, size.width.toFloat(), rtl)) }
            }
            .pointerInput(rtl) {
                detectHorizontalDragGestures(
                    onDragStart = { offset -> scrub = fractionAt(offset.x, size.width.toFloat(), rtl) },
                    onDragEnd = {
                        scrub?.let(onSeek)
                        scrub = null
                    },
                    onDragCancel = { scrub = null },
                ) { change, _ ->
                    change.consume()
                    scrub = fractionAt(change.position.x, size.width.toFloat(), rtl)
                }
            },
    ) {
        drawBars(heights, shown, rtl, played, unplayed)
    }
}

private fun DrawScope.drawBars(
    heights: FloatArray,
    progress: Float,
    rtl: Boolean,
    played: Color,
    unplayed: Color,
) {
    val count = heights.size
    if (count == 0) return
    val step = size.width / count
    val barWidth = step * BAR_SHARE
    val maxHeight = size.height * HEIGHT_SHARE
    val radius = CornerRadius(barWidth / 2, barWidth / 2)
    for (i in 0 until count) {
        val height = (heights[i] * maxHeight).coerceAtLeast(barWidth)
        val slot = if (rtl) count - 1 - i else i
        val left = slot * step + (step - barWidth) / 2
        val filled = (i + HALF) / count <= progress
        drawRoundRect(
            color = if (filled) played else unplayed,
            topLeft = Offset(left, (size.height - height) / 2),
            size = Size(barWidth, height),
            cornerRadius = radius,
        )
    }
}

private fun fractionAt(x: Float, width: Float, rtl: Boolean): Float {
    if (width <= 0f) return 0f
    val fraction = (x / width).coerceIn(0f, 1f)
    return if (rtl) 1f - fraction else fraction
}

/** The speed chip: a pill sized to its text inside a 48 dp target. */
@Composable
private fun SpeedChip(speed: VoiceSpeed, onClick: () -> Unit) {
    val label = stringResource(speed.label())
    val description = stringResource(R.string.voice_speed, label)
    Box(
        Modifier
            .sizeIn(minWidth = Nook.spacing.minTouchTarget, minHeight = Nook.spacing.minTouchTarget)
            .clip(Nook.shapes.pill)
            .clickable(role = Role.Button, onClickLabel = description, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = Nook.type.caption,
            color = Nook.colors.textPrimary,
            modifier = Modifier
                .background(Nook.colors.surface, Nook.shapes.pill)
                .padding(horizontal = Nook.spacing.xs, vertical = 2.dp),
        )
    }
}

/**
 * Whether a seek on this note would open it again (not loaded, ended or failed): then it asks for a fresh lock first,
 * as a tap on play does. Only a track already open moves without the gate (security review L2). O(1).
 */
internal fun seekOpens(active: Boolean, phase: VoicePhase): Boolean = !active || phase in REOPEN_PHASES

internal fun VoiceSpeed.label(): Int = when (this) {
    VoiceSpeed.Normal -> R.string.voice_speed_1
    VoiceSpeed.Faster -> R.string.voice_speed_15
    VoiceSpeed.Double -> R.string.voice_speed_2
}

/**
 * Reduce motion from the theme, or from the system's animator scale set to off (Settings.Global), whichever says so:
 * the theme's flag is not yet wired to the system setting everywhere.
 */
@Composable
fun reduceMotion(): Boolean {
    if (Nook.motion.reduceMotion) return true
    val resolver = LocalContext.current.contentResolver
    return remember(resolver) {
        Settings.Global.getFloat(resolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
    }
}

private val SPEED_PHASES = setOf(VoicePhase.Playing, VoicePhase.Paused)

/** Phases in which a seek would open the note again, so it goes through the fresh-lock gate. */
private val REOPEN_PHASES = setOf(VoicePhase.Idle, VoicePhase.Failed)
private val MIN_WIDTH = 200.dp
private const val UNPLAYED_ALPHA = 0.55f
private const val BAR_SHARE = 0.6f
private const val HEIGHT_SHARE = 0.6f
private const val HALF = 0.5f
