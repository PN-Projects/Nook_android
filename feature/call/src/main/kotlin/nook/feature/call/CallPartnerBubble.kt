package nook.feature.call

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import nook.core.rtc.PeerState
import nook.core.rtc.webrtc.CallVideoViews
import nook.feature.call.mode.CallMode
import nook.feature.call.mode.CallModeState

/**
 * What the film's partner bubble needs to know about the running call (ADR-113), so feature:watch never imports this
 * feature: the app maps it across. [partnerVideo]: connected, the partner's camera on and not veiled (ADR-121);
 * [covered]: this phone's call is covered (FR-CALL-4); [privateCall]: a Private call (ADR-096), whose video never
 * leaves the call screen.
 */
@Immutable
data class CallVideoState(val partnerVideo: Boolean, val covered: Boolean, val privateCall: Boolean)

/** The running call as the bubble sees it; recomposes only when one of the three answers changes. */
@Composable
fun rememberCallVideoState(viewModel: CallViewModel): CallVideoState {
    val view by viewModel.view.collectAsStateWithLifecycle()
    val mode by viewModel.mode.collectAsStateWithLifecycle()
    // ADR-121: a veiled call (an Intimacy call's Pause) never draws the partner's picture, whatever its mode.
    val veiled by viewModel.veiled.collectAsStateWithLifecycle()
    return CallVideoState(
        partnerVideo = view.state == PeerState.Connected && view.partner?.cameraOn == true && !veiled,
        covered = view.covered,
        // Fail closed: a Private call still being placed or joined counts too.
        privateCall = mode.active == CallMode.Private || (mode as? CallModeState.Armed)?.mode == CallMode.Private,
    )
}

/**
 * The partner's live video for the round bubble over a film (ADR-113): the call's own video track and EGL context,
 * drawn into a TextureView that the caller clips to a circle. Inside the window, so the window's secure flag
 * (ADR-059) covers it like every other pixel; the caller shows it only when the bubble rules allow. This phone's own
 * camera is never shown here.
 */
@Composable
fun PartnerVideoBubble(viewModel: CallViewModel, modifier: Modifier = Modifier) {
    val video = viewModel.video
    val label = stringResource(R.string.call_partner_video)
    AndroidView(
        factory = { context -> CallVideoViews.createBubble(context, video) },
        onRelease = { CallVideoViews.releaseBubble(it, video) },
        modifier = modifier.semantics { contentDescription = label },
    )
}
