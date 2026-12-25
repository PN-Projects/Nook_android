package nook.feature.call

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import nook.core.designsystem.component.NookAlertDialog
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.feature.call.mode.CallModeOption

/**
 * The call mode chooser (ADR-096, COUPLE_FEATURES.md section F): Voice, Video, Private video, Sleep call and, when
 * the app offers it, Movie night. A list dialog whose window follows the activity's screenshot policy (ADR-059). The
 * one-tap Voice and Video buttons stay where they were; this is the second way in.
 */
@Composable
internal fun CallModeChooser(movieNight: Boolean, onPick: (CallModeOption) -> Unit, onDismiss: () -> Unit) {
    NookAlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.Inherit),
        containerColor = Nook.colors.surfaceRaised,
        title = { Text(stringResource(R.string.call_modes_title), style = Nook.type.title) },
        text = {
            Column(Modifier.heightIn(max = MAX_HEIGHT).verticalScroll(rememberScrollState())) {
                CallModeOption.entries
                    .filter { movieNight || it != CallModeOption.MovieNight }
                    .forEach { option ->
                        NookListRow(
                            title = stringResource(option.title()),
                            supporting = stringResource(option.note()),
                            icon = option.icon(),
                            onClick = {
                                onDismiss()
                                onPick(option)
                            },
                        )
                    }
            }
        },
        confirmButton = { NookQuietButton(stringResource(R.string.call_mode_cancel), onDismiss) },
    )
}

/**
 * Remembers the chooser and the permission request behind it: [open] shows the chooser; a call option asks for the
 * microphone (required) and the camera (optional) and then starts; Movie night calls [onMovieNight] at once.
 */
@Composable
internal fun rememberCallModes(
    viewModel: CallViewModel,
    onMovieNight: (() -> Unit)?,
    onMicrophoneDenied: () -> Unit,
    onStarted: () -> Unit,
): () -> Unit {
    var showing by rememberSaveable { mutableStateOf(false) }
    var chosen by rememberSaveable { mutableStateOf(CallModeOption.Voice) }
    val start = rememberCallPermissions(
        onReady = { camera ->
            onStarted()
            viewModel.startMode(chosen, camera)
        },
        onDenied = onMicrophoneDenied,
    )
    if (showing) {
        CallModeChooser(
            movieNight = onMovieNight != null,
            onPick = { option ->
                if (option == CallModeOption.MovieNight) {
                    onMovieNight?.invoke()
                } else {
                    chosen = option
                    start()
                }
            },
            onDismiss = { showing = false },
        )
    }
    return { showing = true }
}

private fun CallModeOption.title(): Int = when (this) {
    CallModeOption.Voice -> R.string.call_voice
    CallModeOption.Video -> R.string.call_video
    CallModeOption.PrivateVideo -> R.string.call_mode_private
    CallModeOption.Sleep -> R.string.call_mode_sleep
    CallModeOption.MovieNight -> R.string.call_mode_movie
}

private fun CallModeOption.note(): Int = when (this) {
    CallModeOption.Voice -> R.string.call_mode_voice_note
    CallModeOption.Video -> R.string.call_mode_video_note
    CallModeOption.PrivateVideo -> R.string.call_mode_private_note
    CallModeOption.Sleep -> R.string.call_mode_sleep_note
    CallModeOption.MovieNight -> R.string.call_mode_movie_note
}

private fun CallModeOption.icon(): ImageVector = when (this) {
    CallModeOption.Voice -> NookIcons.Phone
    CallModeOption.Video -> NookIcons.Video
    CallModeOption.PrivateVideo -> NookIcons.Lock
    CallModeOption.Sleep -> NookIcons.Moon
    CallModeOption.MovieNight -> NookIcons.Watch
}

private val MAX_HEIGHT = 480.dp
