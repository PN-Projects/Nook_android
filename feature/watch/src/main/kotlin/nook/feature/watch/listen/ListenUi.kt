package nook.feature.watch.listen

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.NookCompactButton
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.core.media.watch.WatchEnd
import nook.core.media.watch.WatchPhase
import nook.core.media.watch.WatchWait
import nook.core.protocol.watch.ListenStep
import nook.feature.watch.R
import nook.feature.watch.TogetherIcons
import nook.feature.watch.WatchUi
import nook.feature.watch.WatchViewModel
import nook.feature.watch.formatTime

/**
 * Opens the system picker for up to 50 audio files and starts Listen together (ADR-118); returns the action for a menu
 * entry. The picker is limited to files on this phone and grants access to the files chosen only; Nook never asks for
 * storage permission or copies a file. When the partner's phone can receive a stream, the person chooses how.
 */
@Composable
fun rememberListenStarter(viewModel: WatchViewModel): () -> Unit {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    var picked by remember { mutableStateOf<List<Uri>?>(null) }
    val launcher = rememberLauncherForActivityResult(LocalAudio) { uris ->
        viewModel.picking(false)
        val chosen = uris.take(MAX_PICK)
        when {
            chosen.isEmpty() -> Unit
            ui.canStream -> picked = chosen
            else -> viewModel.coordinator.listen(chosen, stream = false)
        }
    }
    picked?.let { uris ->
        NookConfirmDialog(
            title = stringResource(R.string.listen_mode_title),
            body = stringResource(R.string.listen_mode_body),
            confirmText = stringResource(R.string.listen_mode_stream),
            dismissText = stringResource(R.string.listen_cancel),
            extraText = stringResource(R.string.listen_mode_sync),
            onConfirm = {
                picked = null
                viewModel.coordinator.listen(uris, stream = true)
            },
            onExtra = {
                picked = null
                viewModel.coordinator.listen(uris, stream = false)
            },
            onDismiss = { picked = null },
        )
    }
    return { launcher.pick(viewModel) }
}

/**
 * The compact player of Listen together (UX_SPEC.md 3.5.1, ADR-118), under the chat header like a messenger's music
 * bar: the partner's invitation, then title and "2 of 12", a scrubber with the partner's playhead, previous, play and
 * pause, next, and leave. Nothing when no playlist runs.
 */
@Composable
fun ListenBar(viewModel: WatchViewModel, modifier: Modifier = Modifier) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    if (!ui.listening) return
    val coordinator = viewModel.coordinator
    val copies = rememberLauncherForActivityResult(LocalAudio) { uris ->
        viewModel.picking(false)
        if (uris.isNotEmpty()) coordinator.joinListening(uris.take(MAX_PICK))
    }
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs)
            .background(Nook.colors.surfaceRaised, Nook.shapes.card)
            .padding(Nook.spacing.sm)
            .semantics { liveRegion = LiveRegionMode.Polite },
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.xs),
    ) {
        when (val phase = ui.phase) {
            is WatchPhase.Invited -> Invitation(ui, phase.file.stream, coordinator::joinListeningStream, {
                copies.pick(viewModel)
            }, coordinator::decline)
            is WatchPhase.Ended -> Ended(ui, phase.why, onClose = coordinator::dismiss)
            WatchPhase.Idle -> Line(stringResource(R.string.listen_next_track))
            else -> Player(ui, phase, viewModel)
        }
    }
}

@Composable
private fun Invitation(ui: WatchUi, stream: Boolean, onJoin: () -> Unit, onCopies: () -> Unit, onNotNow: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        NookIcon(TogetherIcons.Music, tint = Nook.colors.partner)
        Text(stringResource(R.string.listen_invited_title), style = Nook.type.title, color = Nook.colors.textPrimary)
    }
    Text(
        stringResource(if (stream) R.string.listen_invited_stream_body else R.string.listen_invited_body, ui.title),
        style = Nook.type.body,
        color = Nook.colors.textPrimary,
        maxLines = 3,
        overflow = TextOverflow.Ellipsis,
    )
    ui.track?.let { (number, count) -> Caption(stringResource(R.string.listen_track, number, count)) }
    if (ui.checking) {
        Caption(stringResource(R.string.listen_getting_ready))
    } else {
        Row(horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
            if (stream) {
                NookCompactButton(stringResource(R.string.listen_join), onClick = onJoin)
            } else {
                NookCompactButton(stringResource(R.string.listen_choose_copies), onClick = onCopies)
            }
            NookQuietButton(stringResource(R.string.listen_not_now), onClick = onNotNow)
        }
    }
}

@Composable
private fun Ended(ui: WatchUi, why: WatchEnd, onClose: () -> Unit) {
    // Between two tracks of a running playlist: the next one is on its way.
    if (ui.listenRunning) return Line(stringResource(R.string.listen_next_track))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        NookIcon(TogetherIcons.Music, tint = Nook.colors.textSecondary)
        Text(
            stringResource(
                when (why) {
                    WatchEnd.PartnerLeft -> R.string.listen_ended_partner
                    WatchEnd.ConnectionLost -> R.string.listen_ended_connection
                    WatchEnd.DifferentFile -> R.string.listen_ended_no_copies
                    else -> R.string.listen_ended
                },
            ),
            style = Nook.type.body,
            color = Nook.colors.textPrimary,
            modifier = Modifier.weight(1f),
        )
        NookIconButton(NookIcons.Close, stringResource(R.string.listen_close), onClick = onClose)
    }
}

@Composable
private fun Player(ui: WatchUi, phase: WatchPhase, viewModel: WatchViewModel) {
    val coordinator = viewModel.coordinator
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        NookIcon(TogetherIcons.Music, tint = Nook.colors.us)
        Text(
            ui.title,
            style = Nook.type.body,
            color = Nook.colors.textPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        ui.track?.let { (number, count) -> Caption(stringResource(R.string.listen_track, number, count)) }
    }
    status(phase)?.let { Caption(stringResource(it)) }
    Scrubber(ui, onSeek = coordinator::seekTo)
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        NookIconButton(
            TogetherIcons.Previous,
            stringResource(R.string.listen_previous),
            onClick = { coordinator.skip(ListenStep.Previous) },
        )
        val playing = phase == WatchPhase.Playing || phase is WatchPhase.Countdown
        NookIconButton(
            if (playing) NookIcons.Pause else NookIcons.Play,
            stringResource(if (playing) R.string.listen_pause else R.string.listen_play),
            onClick = coordinator::togglePlay,
            container = Nook.colors.background,
        )
        NookIconButton(
            TogetherIcons.Next,
            stringResource(R.string.listen_next),
            onClick = { coordinator.skip(ListenStep.Next) },
        )
        Spacer(Modifier.weight(1f))
        NookIconButton(NookIcons.Close, stringResource(R.string.listen_leave), onClick = coordinator::leaveListening)
    }
}

private fun status(phase: WatchPhase): Int? = when (phase) {
    is WatchPhase.Inviting -> R.string.listen_waiting
    WatchPhase.Preparing, is WatchPhase.Countdown -> R.string.listen_getting_ready
    WatchPhase.Waiting(WatchWait.Connection) -> R.string.listen_reconnecting
    is WatchPhase.Waiting -> R.string.listen_partner_buffering
    else -> null
}

/**
 * The track's scrubber, with the partner's playhead as a dot under it (O(1) per frame). A drag seeks both phones when
 * it ends, never on every step of the drag.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Scrubber(ui: WatchUi, onSeek: (Long) -> Unit) {
    val duration = ui.durationMillis.coerceAtLeast(1)
    val own = ui.partnerGapMillis?.let { gap -> ui.partnerPositionMillis?.minus(gap) }
    var dragging by remember { mutableStateOf(false) }
    val slider = remember { SliderState(0f) }
    if (!dragging) slider.value = ((own ?: 0L).toFloat() / duration).coerceIn(0f, 1f)
    val scrubber = stringResource(R.string.listen_scrubber)
    Slider(
        state = slider,
        onValueChange = {
            dragging = true
            slider.value = it
        },
        onValueChangeFinished = {
            onSeek((slider.value * duration).toLong())
            dragging = false
        },
        enabled = ui.durationMillis > 0,
        colors = SliderDefaults.colors(
            thumbColor = Nook.colors.us,
            activeTrackColor = Nook.colors.us,
            inactiveTrackColor = Nook.colors.background,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = scrubber },
    )
    ui.partnerPositionMillis?.let { partner ->
        val at = (partner.toFloat() / duration).coerceIn(MIN_WEIGHT, 1f - MIN_WEIGHT)
        val label = stringResource(R.string.listen_partner_at, formatTime(partner))
        Row(
            Modifier
                .fillMaxWidth()
                .height(DOT.dp)
                .semantics { contentDescription = label },
        ) {
            Spacer(Modifier.weight(at))
            Box(
                Modifier
                    .size(DOT.dp)
                    .background(Nook.colors.partner, CircleShape),
            )
            Spacer(Modifier.weight(1f - at))
        }
    }
}

@Composable
private fun Line(text: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xs)) {
        NookIcon(TogetherIcons.Music, tint = Nook.colors.us)
        Caption(text)
    }
}

@Composable
private fun Caption(text: String) {
    Text(text, style = Nook.type.caption, color = Nook.colors.textSecondary)
}

/** Announces the trip (ADR-077) and opens the picker; a phone without one gets a notice instead of a crash. */
private fun ActivityResultLauncher<Array<String>>.pick(viewModel: WatchViewModel) {
    viewModel.picking(true)
    try {
        launch(AUDIO_TYPES)
    } catch (_: ActivityNotFoundException) {
        viewModel.picking(false)
        viewModel.noPicker()
    }
}

private val AUDIO_TYPES = arrayOf("audio/*")
private const val MAX_PICK = 50
private const val DOT = 8
private const val MIN_WEIGHT = 0.001f

/** The document picker for several files, limited to files on this phone (as Watch together's, review L7). */
private object LocalAudio : ActivityResultContracts.OpenMultipleDocuments() {
    override fun createIntent(context: Context, input: Array<String>): Intent =
        super.createIntent(context, input).putExtra(Intent.EXTRA_LOCAL_ONLY, true)
}
