package nook.feature.lock

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import nook.core.designsystem.pip.LocalPictureInPicture
import nook.core.designsystem.theme.Nook

/**
 * Shows [content] only while unlocked (FR-SEC-1). In every other state the content is not composed at all, so
 * nothing private exists in the UI tree to be drawn, captured or read by accessibility services.
 */
@Composable
fun LockGate(controller: AppLockController, authenticator: BiometricAuthenticator, content: @Composable () -> Unit) {
    val state by controller.state.collectAsStateWithLifecycle()
    if (state == LockState.Unlocked) {
        content()
        return
    }
    // After a panic Nook is leaving the screen: no prompt by itself until Nook comes back (ADR-098 item 2).
    val promptHeld by controller.promptHeld.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val promptTitle = stringResource(R.string.lock_prompt_title)
    // The prompt opens by itself once per visit; after a cancel the person taps Unlock (no prompt loops).
    var promptedThisVisit by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { promptedThisVisit = false }
    val startAuthentication: () -> Unit = {
        scope.launch {
            if (controller.beginAuthentication()) {
                if (authenticator.canAuthenticate()) {
                    authenticator.authenticate(promptTitle)
                } else {
                    controller.onAuthenticationResult(AuthenticationResult.Error)
                }
            }
        }
    }
    // ADR-097: a lock that fires in picture in picture never prompts from the small window; the window closes and
    // the prompt comes when the person opens Nook again. ADR-098: nor does a panic, until the person comes back.
    val pip = LocalPictureInPicture.current
    LaunchedEffect(state, promptedThisVisit, promptHeld, pip) {
        if (!pip && shouldAutoPrompt(state, promptedThisVisit, promptHeld)) {
            promptedThisVisit = true
            startAuthentication()
        }
    }
    // A prompt whose result can no longer arrive (its activity was recreated or brought back from elsewhere) would
    // leave the lock in Authenticating with Unlock disabled. Nook resuming means no prompt covers it: once the result
    // had its moment to land, the lock goes back to Locked. A result after that is ignored, so this fails closed.
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { resumes++ }
    LaunchedEffect(resumes) {
        if (resumes > 0 && controller.state.value == LockState.Authenticating) {
            delay(PROMPT_RESULT_GRACE_MILLIS)
            controller.promptLost()
        }
    }
    LockScreen(state = state, onUnlock = startAuthentication)
}

@Composable
fun LockScreen(state: LockState, onUnlock: () -> Unit) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Nook.colors.background)
            .safeDrawingPadding()
            .padding(horizontal = Nook.spacing.lg),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // A quiet, content-free mark: no partner name, photo or message preview (UX_SPEC.md 3.9).
        Box(
            Modifier
                .size(LOCK_MARK_SIZE)
                .background(Nook.colors.us.copy(alpha = MARK_ALPHA), CircleShape),
        )
        Spacer(Modifier.height(Nook.spacing.xl))
        val insecure = state == LockState.DeviceNotSecure
        Text(
            text = stringResource(if (insecure) R.string.lock_insecure_title else R.string.lock_title),
            style = Nook.type.headline,
            color = Nook.colors.textPrimary,
            modifier = Modifier.semantics { heading() },
        )
        Spacer(Modifier.height(Nook.spacing.sm))
        Text(
            text = stringResource(bodyFor(state)),
            style = Nook.type.body,
            color = Nook.colors.textSecondary,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .widthIn(max = BODY_MAX_WIDTH)
                .semantics { liveRegion = LiveRegionMode.Polite },
        )
        Spacer(Modifier.height(Nook.spacing.xl))
        val busy = state == LockState.Authenticating || state == LockState.Opening
        Button(
            onClick = {
                if (insecure) {
                    context.startActivity(
                        Intent(Settings.ACTION_SECURITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    )
                } else {
                    onUnlock()
                }
            },
            enabled = !busy,
            shape = Nook.shapes.pill,
            // textPrimary on surfaceRaised is a pair the contrast test guarantees at AA for body text.
            colors = ButtonDefaults.buttonColors(
                containerColor = Nook.colors.surfaceRaised,
                contentColor = Nook.colors.textPrimary
            ),
            modifier = Modifier.sizeIn(minHeight = Nook.spacing.minTouchTarget, minWidth = BUTTON_MIN_WIDTH),
        ) {
            Text(
                text = stringResource(if (insecure) R.string.lock_insecure_action else R.string.lock_action_unlock),
                style = Nook.type.label,
            )
        }
    }
}

/**
 * Whether the lock screen opens the system prompt by itself (pure, tested): once per visit, only from Locked, and
 * never while a panic is taking Nook off the screen ([AppLockController.promptHeld]). O(1).
 */
internal fun shouldAutoPrompt(state: LockState, promptedThisVisit: Boolean, promptHeld: Boolean): Boolean =
    state == LockState.Locked && !promptedThisVisit && !promptHeld

private fun bodyFor(state: LockState): Int = when (state) {
    LockState.DeviceNotSecure -> R.string.lock_insecure_body
    LockState.Opening -> R.string.lock_opening
    is LockState.Failed -> when (state.reason) {
        FailureReason.LockedOut -> R.string.lock_failed_locked_out
        FailureReason.StorageUnavailable -> R.string.lock_failed_storage
        FailureReason.AuthenticationError -> R.string.lock_failed_error
    }
    else -> R.string.lock_body
}

/** How long a prompt's result may take to arrive after Nook resumes (it normally lands before the resume). */
private const val PROMPT_RESULT_GRACE_MILLIS = 2_000L
private val LOCK_MARK_SIZE = 72.dp
private const val MARK_ALPHA = 0.35f
private val BODY_MAX_WIDTH = 320.dp
private val BUTTON_MIN_WIDTH = 160.dp
