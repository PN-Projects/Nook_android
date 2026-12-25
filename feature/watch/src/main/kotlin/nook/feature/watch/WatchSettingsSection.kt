package nook.feature.watch

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.designsystem.component.NookConfirmDialog
import nook.core.designsystem.component.NookGroup
import nook.core.designsystem.component.NookListRow
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.theme.Nook
import nook.feature.watch.resume.WatchResume
import javax.inject.Inject

/** What "Forget watch positions" last did (ADR-105). */
enum class ForgetResult { Idle, Busy, Done, Failed }

/** Settings' handle on remembered watch positions (ADR-105). */
@HiltViewModel
class WatchSettingsViewModel @Inject constructor(private val resume: WatchResume) : ViewModel() {
    private val state = MutableStateFlow(ForgetResult.Idle)
    val forget: StateFlow<ForgetResult> = state.asStateFlow()
    private var job: Job? = null

    /** Deletes every remembered position and the key that named them; one run at a time, bounded in time. */
    fun forgetPositions() {
        if (job?.isActive == true) return
        state.value = ForgetResult.Busy
        job = viewModelScope.launch {
            val done = withTimeoutOrNull(FORGET_TIMEOUT_MILLIS) { resume.forget() } == true
            state.value = if (done) ForgetResult.Done else ForgetResult.Failed
        }
    }

    private companion object {
        const val FORGET_TIMEOUT_MILLIS = 10_000L
    }
}

/**
 * Watch together in Settings (ADR-105): "Forget watch positions", confirmed first. The app places it under Privacy.
 * Positions are kept on this phone and in archives the person exports (ADR-082); the footer says so.
 */
@Composable
fun WatchSettingsSection(viewModel: WatchSettingsViewModel) {
    val result by viewModel.forget.collectAsStateWithLifecycle()
    var confirming by remember { mutableStateOf(false) }
    NookGroup(
        header = stringResource(R.string.watch_settings_section),
        footer = stringResource(R.string.watch_settings_footer),
    ) {
        NookListRow(
            title = stringResource(R.string.watch_forget_positions),
            icon = NookIcons.Delete,
            onClick = if (result == ForgetResult.Busy) null else ({ confirming = true }),
        )
    }
    when (result) {
        ForgetResult.Done -> Outcome(stringResource(R.string.watch_forget_done))
        ForgetResult.Failed -> Outcome(stringResource(R.string.watch_forget_failed))
        ForgetResult.Idle, ForgetResult.Busy -> Unit
    }
    if (confirming) {
        NookConfirmDialog(
            title = stringResource(R.string.watch_forget_title),
            body = stringResource(R.string.watch_forget_body),
            confirmText = stringResource(R.string.watch_forget_confirm),
            dismissText = stringResource(R.string.watch_keep_positions),
            onConfirm = {
                confirming = false
                viewModel.forgetPositions()
            },
            onDismiss = { confirming = false },
            danger = true,
        )
    }
}

@Composable
private fun Outcome(text: String) {
    Text(
        text = text,
        style = Nook.type.caption,
        color = Nook.colors.textSecondary,
        modifier = Modifier
            .padding(horizontal = Nook.spacing.md, vertical = Nook.spacing.xs)
            .semantics { liveRegion = LiveRegionMode.Polite },
    )
}
