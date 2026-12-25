package nook.feature.call

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.NookIcon
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook

/**
 * The voice and video call buttons of the conversation header (ADR-074 item 2). Disabled while a call runs or the
 * partner is unverified (calls need a verified partner, like the room's Call button). The microphone is required;
 * a video call without the camera permission starts with the camera off. A long press on either (TalkBack's second
 * action "More ways to call") opens the call modes (ADR-096); a tap stays the one-tap fast path. [onMovieNight], from
 * the app, adds Movie night to the modes.
 */
@Composable
fun RowScope.CallHeaderButtons(
    viewModel: CallViewModel,
    enabled: Boolean,
    onMicrophoneDenied: () -> Unit,
    onStarted: () -> Unit = {},
    onMovieNight: (() -> Unit)? = null,
) {
    val view by viewModel.view.collectAsStateWithLifecycle()
    var video by remember { mutableStateOf(false) }
    val start = rememberCallPermissions(
        onReady = { camera ->
            onStarted()
            viewModel.startCall(video, camera)
        },
        onDenied = onMicrophoneDenied,
    )
    val modes = rememberCallModes(viewModel, onMovieNight, onMicrophoneDenied, onStarted)
    val usable = enabled && !view.state.isActive()
    val more = stringResource(R.string.call_modes)
    NookIconButton(
        icon = NookIcons.Phone,
        label = stringResource(R.string.call_voice),
        enabled = usable,
        onClick = {
            video = false
            start()
        },
        onLongClick = modes,
        longClickLabel = more,
    )
    NookIconButton(
        icon = NookIcons.Video,
        label = stringResource(R.string.call_video),
        enabled = usable,
        onClick = {
            video = true
            start()
        },
        onLongClick = modes,
        longClickLabel = more,
    )
}

/**
 * What the conversation shows of calls under its header: a ringing call with Join and Not now, how the last call
 * ended, or that the microphone was refused. Nothing otherwise.
 */
@Composable
fun CallStrip(viewModel: CallViewModel, microphoneDenied: Boolean) {
    val view by viewModel.view.collectAsStateWithLifecycle()
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    var joinDenied by remember { mutableStateOf(false) }
    val join = rememberCallPermissions(
        onReady = { camera -> viewModel.callOrJoin(camera) },
        onDenied = { joinDenied = true },
    )
    val ringing = view.incomingCall && !view.state.isActive()
    val refused = microphoneDenied || joinDenied
    if (!ringing && notice == null && !refused) return
    Column(Modifier.fillMaxWidth().padding(horizontal = Nook.spacing.sm, vertical = Nook.spacing.xxs)) {
        if (ringing) IncomingCall(onJoin = join, onDecline = viewModel::decline)
        if (refused) {
            Message(stringResource(R.string.call_permission_microphone), Nook.colors.warning)
        }
        notice?.let { CallNoticeCard(it, onClose = viewModel::dismissNotice) }
    }
}

/**
 * A running call while Watch together fills the screen (ADR-075): mute and End stay one tap away, as ADR-061 asks of
 * any screen over a call; the call itself goes on unchanged underneath.
 */
@Composable
fun CallPill(viewModel: CallViewModel, modifier: Modifier = Modifier) {
    val view by viewModel.view.collectAsStateWithLifecycle()
    val microphoneOn = view.local.microphoneOn
    Row(
        modifier = modifier
            .background(Color.Black.copy(alpha = PILL_SCRIM), Nook.shapes.pill)
            .padding(horizontal = Nook.spacing.xs, vertical = Nook.spacing.xxs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Nook.spacing.xxs),
    ) {
        NookIcon(NookIcons.Phone, tint = Nook.colors.success, size = 18.dp)
        Text(stringResource(R.string.call_on_call), style = Nook.type.label, color = Color.White)
        NookIconButton(
            icon = if (microphoneOn) NookIcons.Mic else NookIcons.MicOff,
            label = stringResource(if (microphoneOn) R.string.call_mute else R.string.call_unmute),
            onClick = viewModel::toggleMicrophone,
            tint = Color.White,
            size = 40.dp,
            iconSize = 20.dp,
        )
        NookIconButton(
            icon = NookIcons.CallEnd,
            label = stringResource(R.string.call_end),
            onClick = viewModel::hangup,
            tint = Color.White,
            container = Nook.colors.danger,
            size = 40.dp,
            iconSize = 20.dp,
        )
    }
}

private const val PILL_SCRIM = 0.6f
