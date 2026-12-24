package nook.feature.call

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook

/**
 * The voice and video call buttons of the conversation header (ADR-074 item 2). Disabled while a call runs or the
 * partner is unverified (calls need a verified partner, like the room's Call button). The microphone is required;
 * a video call without the camera permission starts with the camera off.
 */
@Composable
fun RowScope.CallHeaderButtons(
    viewModel: CallViewModel,
    enabled: Boolean,
    onMicrophoneDenied: () -> Unit,
    onStarted: () -> Unit = {},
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
    val usable = enabled && !view.state.isActive()
    NookIconButton(
        icon = NookIcons.Phone,
        label = stringResource(R.string.call_voice),
        enabled = usable,
        onClick = {
            video = false
            start()
        },
    )
    NookIconButton(
        icon = NookIcons.Video,
        label = stringResource(R.string.call_video),
        enabled = usable,
        onClick = {
            video = true
            start()
        },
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
