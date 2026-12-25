package nook.app.pip

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics

/** Test tag of [PipBlank]. */
internal const val PIP_BLANK_TAG = "pip-blank"

/**
 * The screens that stay composed under a call or a film (ADR-061), with what keeps them out of a picture-in-picture
 * window (ADR-097 item 3, security review High):
 * - under a call or a film ([covered]) or in the window ([pictureInPicture]) they are hidden from accessibility
 *   services, so TalkBack never reads or offers the room behind;
 * - in the window they are never drawn at all (still composed, so their state survives): the call or the film is the
 *   only picture the window may carry, and the moment either ends (the partner hangs up, the film session drops) the
 *   conversation beneath must not show in a floating window over another app;
 * - in the window with nothing covering them, an opaque [PipBlank] is drawn above them, so the frames between the
 *   end of the call or film and the window closing are blank whatever else changes.
 *
 * Must be called inside a full-screen Box, before (under) the call and film layers. O(1) per frame: the draw is
 * skipped, not drawn and covered.
 */
@Composable
internal fun BeneathCallAndFilm(pictureInPicture: Boolean, covered: Boolean, content: @Composable BoxScope.() -> Unit) {
    val modifier = Modifier
        .fillMaxSize()
        .then(if (covered || pictureInPicture) Modifier.clearAndSetSemantics {} else Modifier)
        .then(
            if (pictureInPicture) Modifier.drawWithContent { /* ADR-097: never drawn in the window. */ } else Modifier
        )
    Box(modifier, content = content)
    if (pictureInPicture && !covered) PipBlank()
}

/** An opaque black layer over everything beneath it, with no content (only a test tag). */
@Composable
internal fun PipBlank() {
    Box(Modifier.fillMaxSize().background(Color.Black).testTag(PIP_BLANK_TAG))
}
