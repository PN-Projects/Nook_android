package nook.app.pip

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PixelMap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Security review (High, ADR-097 item 3): in picture in picture the screens kept composed under a call (the open
 * conversation, its thumbnails, the update card) are never drawn, and when the call or film ends the window is blank.
 * The screens are drawn in a colour nothing else uses, so a single pixel of it is a leak.
 */
@RunWith(AndroidJUnit4::class)
class PipLayersTest {

    @get:Rule
    val compose = createComposeRule()

    private var pictureInPicture by mutableStateOf(true)
    private var inCall by mutableStateOf(true)

    private fun show() {
        compose.setContent {
            Box(Modifier.fillMaxSize().testTag(ROOT)) {
                BeneathCallAndFilm(pictureInPicture, covered = inCall) {
                    Box(Modifier.fillMaxSize().background(SCREENS))
                    BasicText(CONVERSATION)
                }
                // The call layer: the partner's picture over part of the screen only.
                if (inCall) Box(Modifier.fillMaxSize(0.5f).background(Color.Blue).testTag(CALL))
            }
        }
    }

    private fun pixels(): PixelMap = compose.onNodeWithTag(ROOT).captureToImage().toPixelMap()

    private fun PixelMap.any(predicate: (Color) -> Boolean): Boolean {
        for (y in 0 until height step STEP) for (x in 0 until width step STEP) if (predicate(this[x, y])) return true
        return false
    }

    @Test
    fun theCallEndingInTheWindowShowsNothingOfTheScreens() {
        show()
        compose.onNodeWithTag(CALL).assertExists()
        assertFalse("screens drawn under a call in the window", pixels().any { it == SCREENS })

        compose.runOnIdle { inCall = false } // The partner hangs up while the window floats.
        compose.waitForIdle()

        compose.onNodeWithTag(PIP_BLANK_TAG).assertExists()
        compose.onNodeWithText(CONVERSATION).assertDoesNotExist()
        assertFalse("every pixel is the blank", pixels().any { it != Color.Black })
    }

    @Test
    fun outsideTheWindowTheScreensShowOnceTheCallEnds() {
        pictureInPicture = false
        show()
        compose.onNodeWithText(CONVERSATION).assertDoesNotExist() // Hidden from TalkBack under the call.
        compose.runOnIdle { inCall = false }
        compose.waitForIdle()
        compose.onNodeWithTag(PIP_BLANK_TAG).assertDoesNotExist()
        compose.onNodeWithText(CONVERSATION).assertExists()
        assertTrue(pixels().any { it == SCREENS })
    }

    @Test
    fun aClosingWindowIsBlankAboveEverything() {
        compose.setContent {
            Box(Modifier.fillMaxSize().testTag(ROOT)) {
                Box(Modifier.fillMaxSize().background(SCREENS))
                PipBlank()
            }
        }
        compose.waitForIdle()
        assertFalse(pixels().any { it != Color.Black })
    }

    private companion object {
        const val ROOT = "root"
        const val CALL = "call"
        const val CONVERSATION = "conversation"
        const val STEP = 4
        val SCREENS = Color.Magenta
    }
}
