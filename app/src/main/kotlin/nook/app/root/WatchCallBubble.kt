package nook.app.root

import androidx.compose.runtime.Composable
import nook.feature.call.CallViewModel
import nook.feature.call.rememberCallVideoState
import nook.feature.watch.WatchCallVideo

/**
 * The running call as the film's partner bubble sees it (ADR-113): feature:call's answer mapped to feature:watch's
 * type here, so neither feature imports the other. Null when no call runs.
 */
@Composable
internal fun rememberWatchCallVideo(call: CallViewModel, inCall: Boolean): WatchCallVideo? {
    if (!inCall) return null
    val state = rememberCallVideoState(call)
    return WatchCallVideo(
        partnerVideo = state.partnerVideo,
        covered = state.covered,
        privateCall = state.privateCall,
    )
}
