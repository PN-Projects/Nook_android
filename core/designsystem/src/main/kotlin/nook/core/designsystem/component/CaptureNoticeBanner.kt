package nook.core.designsystem.component

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.delay
import nook.core.designsystem.R
import nook.core.designsystem.icon.NookIcons
import nook.core.designsystem.secure.CaptureWatch
import nook.core.designsystem.secure.ScreenCaptureKind
import nook.core.designsystem.theme.Nook

/**
 * The notice to the person whose phone just took a screenshot or a recording of Nook (FR-MEDIA-11, ADR-101): a calm
 * banner for [SHOWN_MILLIS], read politely by TalkBack, with OK to dismiss it sooner. [partnerTold] says whether the
 * chat will tell the partner (a verified partner); the copy says it is best effort either way. It appears after the
 * capture, so it is never in the image. Nothing animates. Place it once, over the unlocked screens.
 *
 * It shows [CaptureWatch.undisplayed], not a stream of events: a capture noticed while the banner is not composed (in
 * picture in picture, ADR-097 amendment L3) waits there and shows when the banner next is.
 */
@Composable
fun CaptureNoticeBanner(partnerTold: Boolean, modifier: Modifier = Modifier) {
    var shown by remember { mutableStateOf<ScreenCaptureKind?>(null) }
    var serial by remember { mutableStateOf(0L) }
    val pending by CaptureWatch.undisplayed.collectAsState()
    LaunchedEffect(pending) {
        val capture = pending ?: return@LaunchedEffect
        shown = capture.kind
        serial = capture.serial
        CaptureWatch.displayed(capture)
    }
    LaunchedEffect(serial) {
        if (shown != null) {
            delay(SHOWN_MILLIS)
            shown = null
        }
    }
    val kind = shown ?: return
    val title = when (kind) {
        ScreenCaptureKind.Screenshot -> R.string.capture_notice_screenshot
        ScreenCaptureKind.Recording -> R.string.capture_notice_recording
    }
    NookBanner(
        text = stringResource(if (partnerTold) R.string.capture_notice_told else R.string.capture_notice_local),
        title = stringResource(title),
        icon = NookIcons.EyeOff,
        action = stringResource(R.string.capture_notice_ok),
        onAction = { shown = null },
        modifier = modifier.padding(Nook.spacing.sm),
    )
}

private const val SHOWN_MILLIS = 6_000L
