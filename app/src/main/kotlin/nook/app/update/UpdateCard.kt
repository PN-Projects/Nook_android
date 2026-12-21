package nook.app.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import nook.app.R
import nook.core.common.error.ErrorCode
import nook.core.designsystem.component.NookPrimaryButton
import nook.core.designsystem.component.NookQuietButton
import nook.core.designsystem.theme.Nook
import nook.core.update.AppUpdates
import nook.core.update.UpdateState
import java.util.Locale
import javax.inject.Inject

/** Owns the card's visibility and forwards the person's choices to the updater (ADR-057). */
@HiltViewModel
class UpdateViewModel @Inject constructor(private val updates: AppUpdates) : ViewModel() {
    val state: StateFlow<UpdateState> = updates.state
    val installConfirmations: Flow<Intent> = updates.installConfirmations
    val currentVersion: String get() = updates.currentVersion
    val enabled: Boolean get() = updates.enabled
    val autoCheck: StateFlow<Boolean> = updates.autoCheck
    val noticePending: StateFlow<Boolean> = updates.noticePending

    private val visible = MutableStateFlow(false)
    val cardVisible: StateFlow<Boolean> = visible.asStateFlow()

    private var started = false

    init {
        viewModelScope.launch { updates.prompts.collect { visible.value = true } }
    }

    /** Once per process, after unlock: the daily automatic check (honours the Settings switch). */
    fun start() {
        if (started) return
        started = true
        updates.checkAutomatically()
    }

    fun onResumed() = updates.onAppResumed()

    fun update() = updates.update()

    fun cancel() = updates.cancel()

    fun permissionSettings(): Intent = updates.installPermissionSettings()

    fun checkNow() = updates.checkNow()

    fun setAutoCheck(enabled: Boolean) = updates.setAutoCheck(enabled)

    /** The one-time notice: the person chose whether daily checks stay on. */
    fun acknowledgeNotice(keepOn: Boolean) = updates.acknowledgeNotice(keepOn)

    /** "Later", or tapping outside an offer: snooze it. While working, closing only hides the card. */
    fun close() {
        visible.value = false
        if (state.value is UpdateState.Available) updates.later()
    }
}

/**
 * The update card, drawn over the app inside the same window: it keeps the secure-window flag (FR-SEC-2), and it
 * sits behind the lock gate because AppRoot does. Shows only what a release says publicly: version and notes.
 */
@Composable
fun UpdateCardHost(viewModel: UpdateViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val state by viewModel.state.collectAsStateWithLifecycle()
    val visible by viewModel.cardVisible.collectAsStateWithLifecycle()
    val noticePending by viewModel.noticePending.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { viewModel.start() }
    // Android's install confirmation must be started by the foreground activity.
    LaunchedEffect(Unit) { viewModel.installConfirmations.collect { context.startSafely(it) } }
    LifecycleResumeEffect(Unit) {
        viewModel.onResumed()
        onPauseOrDispose { }
    }
    if (noticePending) {
        // Not dismissible by tapping outside: no automatic request happens until the person chooses.
        Scrim(onTapOutside = {}) {
            UpdateNotice(
                onKeepOn = { viewModel.acknowledgeNotice(keepOn = true) },
                onTurnOff = { viewModel.acknowledgeNotice(keepOn = false) },
            )
        }
        return
    }
    if (!visible || state.release == null) return
    Scrim(onTapOutside = viewModel::close) {
        UpdateCard(
            state = state,
            currentVersion = viewModel.currentVersion,
            onUpdate = viewModel::update,
            onClose = viewModel::close,
            onCancel = viewModel::cancel,
            onAllow = { context.startSafely(viewModel.permissionSettings()) },
            onOpenPage = { url -> context.startSafely(Intent(Intent.ACTION_VIEW, url.toUri())) },
        )
    }
}

@Composable
private fun Scrim(onTapOutside: () -> Unit, content: @Composable () -> Unit) {
    Box(
        Modifier
            .fillMaxSize()
            .background(SCRIM)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                onClick = onTapOutside,
            ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        content()
    }
}

/** Shown once, before the first automatic request: what the daily check sends, and the choice (ADR-057). */
@Composable
private fun UpdateNotice(onKeepOn: () -> Unit, onTurnOff: () -> Unit) {
    CardColumn(stringResource(R.string.update_notice_title)) {
        Note(stringResource(R.string.update_notice_body), Nook.colors.textPrimary)
        NookPrimaryButton(stringResource(R.string.update_notice_keep), onKeepOn, Modifier.fillMaxWidth())
        NookQuietButton(stringResource(R.string.update_notice_off), onTurnOff, Modifier.fillMaxWidth())
    }
}

@Composable
private fun CardColumn(title: String, content: @Composable () -> Unit) {
    Column(
        Modifier
            .safeDrawingPadding()
            .padding(Nook.spacing.md)
            .widthIn(max = CARD_MAX_WIDTH)
            .fillMaxWidth()
            .background(Nook.colors.surfaceRaised, Nook.shapes.card)
            // Taps inside the card never reach the scrim.
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
            .verticalScroll(rememberScrollState())
            .padding(Nook.spacing.lg)
            .semantics { paneTitle = title },
        verticalArrangement = Arrangement.spacedBy(Nook.spacing.sm),
    ) {
        Text(
            text = title,
            style = Nook.type.title,
            color = Nook.colors.textPrimary,
            modifier = Modifier.semantics { heading() },
        )
        content()
    }
}

@Suppress("LongParameterList") // Plain callbacks keep the card a pure function of state.
@Composable
private fun UpdateCard(
    state: UpdateState,
    currentVersion: String,
    onUpdate: () -> Unit,
    onClose: () -> Unit,
    onCancel: () -> Unit,
    onAllow: () -> Unit,
    onOpenPage: (String) -> Unit,
) {
    val release = state.release ?: return
    // A signer mismatch means the published APK is not signed with Nook's key: a release-channel warning. The
    // release page is not offered then, so nobody is steered towards installing that file by hand.
    val untrusted = state is UpdateState.Failed && state.error.code == ErrorCode.PLATFORM_UPDATE_SIGNER_MISMATCH
    CardColumn(stringResource(if (untrusted) R.string.update_refused_title else R.string.update_title)) {
        if (!untrusted) {
            Note(stringResource(R.string.update_versions, release.version, currentVersion))
            release.notes.take(MAX_NOTES_SHOWN).forEach { Note("• $it", Nook.colors.textPrimary) }
        }
        Body(state, onUpdate, onClose, onCancel, onAllow)
        if (!untrusted) {
            NookQuietButton(
                text = stringResource(R.string.update_open_page),
                onClick = { onOpenPage(release.pageUrl) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun Body(
    state: UpdateState,
    onUpdate: () -> Unit,
    onClose: () -> Unit,
    onCancel: () -> Unit,
    onAllow: () -> Unit,
) {
    val full = Modifier.fillMaxWidth()
    when (state) {
        is UpdateState.Available -> {
            val apk = state.release.apk
            if (apk != null) {
                Note(stringResource(R.string.update_download_size, megabytes(apk.sizeBytes)))
                NookPrimaryButton(stringResource(R.string.update_now), onUpdate, full)
            } else {
                Note(stringResource(R.string.update_no_apk))
            }
            NookQuietButton(stringResource(R.string.update_later), onClose, full)
        }
        is UpdateState.NeedsInstallPermission -> {
            Note(stringResource(R.string.update_permission_body))
            NookPrimaryButton(stringResource(R.string.update_permission_allow), onAllow, full)
            NookQuietButton(stringResource(R.string.update_later), onClose, full)
        }
        is UpdateState.Downloading -> {
            LinearProgressIndicator(progress = { state.percent / PERCENT }, modifier = full)
            Note(
                stringResource(
                    R.string.update_downloading,
                    state.percent,
                    megabytes(state.downloadedBytes),
                    megabytes(state.totalBytes),
                ),
            )
            NookQuietButton(stringResource(R.string.update_cancel), onCancel, full)
            NookQuietButton(stringResource(R.string.update_hide), onClose, full)
        }
        is UpdateState.Verifying -> {
            LinearProgressIndicator(full)
            Note(stringResource(R.string.update_verifying))
        }
        is UpdateState.ReadyToInstall -> {
            Note(stringResource(R.string.update_ready))
            NookPrimaryButton(stringResource(R.string.update_install), onUpdate, full)
        }
        is UpdateState.Installing -> {
            Note(stringResource(R.string.update_installing))
            NookQuietButton(stringResource(R.string.update_installer_again), onUpdate, full)
        }
        is UpdateState.Failed -> {
            Text(
                text = stringResource(failureText(state.error.code)),
                style = Nook.type.body,
                color = Nook.colors.textPrimary,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (state.error.retryable) NookPrimaryButton(stringResource(R.string.update_retry), onUpdate, full)
            NookQuietButton(stringResource(R.string.update_hide), onClose, full)
        }
        UpdateState.Disabled, UpdateState.Idle, UpdateState.Checking, is UpdateState.UpToDate -> Unit
    }
}

/** Copy for every code the updater can fail with (typed errors are mapped here, never built in view models). */
internal fun failureText(code: ErrorCode): Int = when (code) {
    ErrorCode.NETWORK_UNAVAILABLE, ErrorCode.NETWORK_TIMEOUT -> R.string.update_error_offline
    ErrorCode.NETWORK_RATE_LIMITED -> R.string.update_error_busy
    ErrorCode.NETWORK_EGRESS_DENIED, ErrorCode.NETWORK_TLS_FAILURE -> R.string.update_error_connection
    ErrorCode.PLATFORM_UPDATE_NO_APK -> R.string.update_no_apk
    ErrorCode.PLATFORM_UPDATE_VERIFICATION_FAILED -> R.string.update_error_verify
    ErrorCode.PLATFORM_UPDATE_SIGNER_MISMATCH -> R.string.update_error_signer
    ErrorCode.PLATFORM_UPDATE_INSTALL_FAILED -> R.string.update_error_install
    ErrorCode.STORAGE_FULL -> R.string.update_error_storage
    ErrorCode.STORAGE_IO -> R.string.update_error_save
    else -> R.string.update_error_check
}

@Composable
private fun Note(text: String, color: Color = Nook.colors.textSecondary) =
    Text(text = text, style = Nook.type.body, color = color)

private fun megabytes(bytes: Long): String = String.format(Locale.ROOT, "%.1f", bytes / BYTES_PER_MB)

/** Opens system screens and the browser; a missing handler is not an error worth crashing for. */
private fun Context.startSafely(intent: Intent) {
    try {
        startActivity(intent)
    } catch (_: ActivityNotFoundException) {
        // No browser or settings screen on this device; the card stays open with its other options.
    }
}

private const val MAX_NOTES_SHOWN = 5
private const val PERCENT = 100f
private const val BYTES_PER_MB = 1_048_576.0
private val CARD_MAX_WIDTH = 480.dp
private val SCRIM = Color(0x99000000)
