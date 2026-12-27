package nook.feature.qualitylab

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.theme.Nook
import nook.core.rtc.PathKind
import nook.core.rtc.quality.AudioProfile
import nook.core.rtc.quality.ConnectionReport
import nook.core.rtc.quality.ConnectionTest
import nook.core.rtc.quality.QualitySample
import nook.core.rtc.quality.QualityView
import nook.core.rtc.quality.Thermal
import nook.core.rtc.quality.Verdict
import nook.core.rtc.quality.VideoPreset
import nook.core.rtc.quality.VideoStep

/**
 * The Quality Lab panel over the call (CALL_QUALITY.md section 6): live numbers, the person's choices and the
 * connection test. Shown from the call screen; nothing here leaves the phone.
 */
@Composable
fun QualityLabPanel(viewModel: QualityLabViewModel, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val quality by viewModel.quality.collectAsStateWithLifecycle()
    val call by viewModel.call.collectAsStateWithLifecycle()
    val test by viewModel.test.collectAsStateWithLifecycle()
    Column(
        modifier
            .fillMaxWidth()
            .widthIn(max = PANEL_MAX_WIDTH)
            .heightIn(max = PANEL_MAX_HEIGHT)
            .clip(Nook.shapes.card)
            .background(Nook.colors.surface)
            .verticalScroll(rememberScrollState())
            .padding(Nook.spacing.md),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.quality_title),
                style = Nook.type.title,
                color = Nook.colors.textPrimary,
                modifier = Modifier.weight(1f),
            )
            NookQuietButton(text = stringResource(R.string.quality_close), onClick = onClose)
        }
        val view = quality
        if (view == null) {
            Caption(stringResource(R.string.quality_waiting))
        } else {
            BatteryOffer(view, call.lowData, onSaver = { viewModel.setPreset(VideoPreset.DataSaver) })
            Live(view)
            VoiceCleanUp(view)
        }
        Section(stringResource(R.string.quality_video_choice))
        Choices(
            options = VideoPreset.entries,
            current = if (call.lowData) VideoPreset.DataSaver else call.preset,
            label = { presetLabel(it) },
            onSelect = { preset ->
                if (call.lowData && preset != VideoPreset.DataSaver) viewModel.setLowData(false)
                viewModel.setPreset(preset)
            },
        )
        Section(stringResource(R.string.quality_audio_choice))
        Choices(
            options = AudioProfile.entries,
            current = call.audioProfile,
            label = { audioLabel(it) },
            onSelect = viewModel::setAudioProfile,
        )
        Caption(stringResource(R.string.quality_audio_note))
        TestSection(test, view, viewModel)
        Caption(stringResource(R.string.quality_private))
    }
}

@Composable
private fun BatteryOffer(view: QualityView, lowData: Boolean, onSaver: () -> Unit) {
    if (!view.conditions.batteryLow || lowData || view.conditions.preset == VideoPreset.DataSaver) return
    Column(
        Modifier.fillMaxWidth().clip(Nook.shapes.input).background(Nook.colors.surfaceRaised).padding(Nook.spacing.sm),
    ) {
        Text(stringResource(R.string.quality_battery_low), style = Nook.type.body, color = Nook.colors.textPrimary)
        NookQuietButton(text = stringResource(R.string.quality_use_saver), onClick = onSaver)
    }
}

@Composable
private fun Live(view: QualityView) {
    val latest = view.samples.lastOrNull()
    Section(stringResource(R.string.quality_now))
    Metric(R.string.quality_video_step, stepLabel(view.target.videoStep))
    if (view.ceiling != VideoStep.Fhd) Metric(R.string.quality_ceiling, stepLabel(view.ceiling))
    Metric(R.string.quality_audio_rate, bitrate(view.target.audioBps))
    if (latest == null) return
    Metric(R.string.quality_sent, resolution(latest.sentWidth, latest.sentHeight, latest.sentFps))
    Metric(R.string.quality_received, resolution(latest.receivedWidth, latest.receivedHeight, latest.receivedFps))
    Metric(R.string.quality_bitrate, "${bitrate(latest.sentBps)} ↑  ${bitrate(latest.receivedBps)} ↓")
    Metric(R.string.quality_uplink, bitrate(latest.availableOutgoingBps))
    Metric(R.string.quality_rtt, latest.roundTripMs?.let { "$it ms" })
    Metric(R.string.quality_jitter, latest.jitterMs?.let { "$it ms" })
    Metric(R.string.quality_loss, "${percent(latest.outgoingLoss)} ↑  ${percent(latest.incomingLoss)} ↓")
    Metric(R.string.quality_buffer, latest.jitterBufferMs?.let { "$it ms" })
    Metric(R.string.quality_concealment, percent(latest.concealmentRatio))
    Metric(R.string.quality_freezes, freezes(latest))
    Metric(R.string.quality_codec_times, codecTimes(latest))
    Metric(R.string.quality_codecs, listOfNotNull(latest.audioCodec, latest.videoCodec).joinToString(" · "))
    Metric(R.string.quality_hardware, latest.hardwareEncoder?.let { stringResource(yesNo(it)) })
    Metric(R.string.quality_limit, latest.limitation)
    Metric(R.string.quality_path, pathLabel(latest.path))
    Metric(R.string.quality_heat, heatLabel(view.conditions.thermal))
}

/** ADR-123: where the echo canceller, noise suppressor and level control run on this phone. */
@Composable
private fun VoiceCleanUp(view: QualityView) {
    val processing = view.audioProcessing ?: return
    Section(stringResource(R.string.quality_processing))
    AudioProcessingRows.rows(processing).forEach { row -> Metric(row.label, stringResource(row.value)) }
    Caption(stringResource(AudioProcessingRows.note(processing)))
}

@Composable
private fun TestSection(test: TestState, view: QualityView?, viewModel: QualityLabViewModel) {
    Section(stringResource(R.string.quality_test_title))
    when (test) {
        TestState.Idle -> Caption(stringResource(R.string.quality_test_body))
        is TestState.Running -> {
            val elapsed = ((view?.samples?.lastOrNull()?.atMillis ?: test.startMillis) - test.startMillis)
                .coerceIn(0, ConnectionTest.DURATION_MS) / MILLIS_PER_SECOND
            Text(
                stringResource(R.string.quality_test_running, elapsed, ConnectionTest.DURATION_MS / MILLIS_PER_SECOND),
                style = Nook.type.body,
                color = Nook.colors.textPrimary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        is TestState.Done -> Report(test.report, onUse = { viewModel.useRecommendation(test.report) })
    }
    if (test !is TestState.Running) {
        NookPrimaryButton(text = stringResource(R.string.quality_test_start), onClick = viewModel::runTest)
    }
}

@Composable
private fun Report(report: ConnectionReport, onUse: () -> Unit) {
    Text(
        stringResource(verdictText(report.verdict)),
        style = Nook.type.body,
        color = Nook.colors.textPrimary,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
    if (report.verdict == Verdict.Unknown) return
    Metric(R.string.quality_uplink, bitrate(report.uplinkBps))
    Metric(R.string.quality_rtt, report.roundTripMs?.let { "$it ms" })
    Metric(R.string.quality_loss, percent(report.loss))
    if (report.relayed) Caption(stringResource(R.string.quality_test_relayed))
    Text(
        stringResource(R.string.quality_test_recommend, presetLabel(report.preset), audioLabel(report.audio)),
        style = Nook.type.body,
        color = Nook.colors.textSecondary,
    )
    NookQuietButton(text = stringResource(R.string.quality_test_use), onClick = onUse)
}

@Composable
private fun <T> Choices(options: List<T>, current: T, label: @Composable (T) -> String, onSelect: (T) -> Unit) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        options.forEach { option ->
            val on = option == current
            Text(
                text = label(option),
                style = Nook.type.label,
                color = if (on) Nook.colors.background else Nook.colors.textPrimary,
                modifier = Modifier
                    .sizeIn(minHeight = Nook.spacing.minTouchTarget)
                    .clip(Nook.shapes.pill)
                    .background(if (on) Nook.colors.textPrimary else Nook.colors.surfaceRaised)
                    .semantics { selected = on }
                    .clickable(role = Role.RadioButton) { onSelect(option) }
                    .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.sm),
            )
        }
    }
}

@Composable
private fun Section(text: String) {
    Spacer(Modifier.height(Nook.spacing.xs))
    Text(text, style = Nook.type.label, color = Nook.colors.textSecondary)
}

@Composable
private fun Caption(text: String) {
    Text(text, style = Nook.type.caption, color = Nook.colors.textSecondary)
}

/** One line of the live panel; a metric the phone did not report shows as a dash, never a made-up zero. */
@Composable
private fun Metric(label: Int, value: String?) {
    Row(Modifier.fillMaxWidth()) {
        Text(
            stringResource(label),
            style = Nook.type.body,
            color = Nook.colors.textSecondary,
            modifier = Modifier.weight(1f),
        )
        Text(value?.takeIf { it.isNotBlank() } ?: DASH, style = Nook.type.body, color = Nook.colors.textPrimary)
    }
}

@Composable
private fun presetLabel(preset: VideoPreset): String = stringResource(
    when (preset) {
        VideoPreset.MaxQuality -> R.string.quality_preset_max
        VideoPreset.Balanced -> R.string.quality_preset_balanced
        VideoPreset.DataSaver -> R.string.quality_preset_saver
    },
)

@Composable
private fun audioLabel(profile: AudioProfile): String = stringResource(
    when (profile) {
        AudioProfile.SpeechStandard -> R.string.quality_audio_standard
        AudioProfile.SpeechHd -> R.string.quality_audio_hd
        AudioProfile.HighFidelity -> R.string.quality_audio_fidelity
        AudioProfile.QuietVoice -> R.string.quality_audio_quiet
        AudioProfile.DataSaver -> R.string.quality_audio_saver
    },
)

@Composable
private fun stepLabel(step: VideoStep): String =
    if (step == VideoStep.Paused) stringResource(R.string.quality_video_paused) else "${step.height}p · ${step.fps} fps"

@Composable
private fun pathLabel(path: PathKind): String? = when (path) {
    PathKind.Direct -> stringResource(R.string.quality_path_direct)
    PathKind.Relayed -> stringResource(R.string.quality_path_relayed)
    PathKind.Unknown -> null
}

@Composable
private fun heatLabel(thermal: Thermal): String = stringResource(
    when (thermal) {
        Thermal.Normal -> R.string.quality_heat_normal
        Thermal.Moderate -> R.string.quality_heat_warm
        Thermal.Severe -> R.string.quality_heat_hot
    },
)

private fun verdictText(verdict: Verdict): Int = when (verdict) {
    Verdict.Excellent -> R.string.quality_verdict_excellent
    Verdict.Good -> R.string.quality_verdict_good
    Verdict.Fair -> R.string.quality_verdict_fair
    Verdict.Poor -> R.string.quality_verdict_poor
    Verdict.Unknown -> R.string.quality_verdict_unknown
}

private fun yesNo(value: Boolean): Int = if (value) R.string.quality_yes else R.string.quality_no

internal fun bitrate(bps: Int?): String? = when {
    bps == null -> null
    bps >= MEGA -> "%.1f Mbps".format(bps / MEGA.toDouble())
    else -> "${bps / KILO} kbps"
}

internal fun percent(fraction: Double?): String? = fraction?.let { "%.1f%%".format(it * PERCENT) }

private fun resolution(width: Int?, height: Int?, fps: Double?): String? {
    val wide = width?.takeIf { it > 0 } ?: return null
    val high = height?.takeIf { it > 0 } ?: return null
    return "$wide×$high" + (fps?.let { " · %.0f fps".format(it) } ?: "")
}

private fun freezes(sample: QualitySample): String? {
    val count = sample.freezeCount ?: return null
    return "$count · ${(sample.totalFreezeMs ?: 0L) / MILLIS_PER_SECOND} s"
}

private fun codecTimes(sample: QualitySample): String? {
    val encode = sample.encodeMsPerFrame?.let { "%.1f".format(it) }
    val decode = sample.decodeMsPerFrame?.let { "%.1f".format(it) }
    if (encode == null && decode == null) return null
    return "${encode ?: DASH} / ${decode ?: DASH} ms"
}

private const val DASH = "–"
private const val MEGA = 1_000_000
private const val KILO = 1_000
private const val PERCENT = 100.0
private const val MILLIS_PER_SECOND = 1_000L
private val PANEL_MAX_WIDTH = 560.dp
private val PANEL_MAX_HEIGHT = 640.dp
