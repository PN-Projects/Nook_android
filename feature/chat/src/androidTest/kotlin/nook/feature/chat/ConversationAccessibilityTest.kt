package nook.feature.chat

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.Composable
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import nook.core.designsystem.component.NookIconButton
import nook.core.designsystem.icon.NookIcons
import nook.feature.chat.A11yChecks.assertControlsLabelledAndLarge
import nook.feature.chat.A11yChecks.assertNoClippedText
import nook.feature.chat.A11yChecks.setNookContent
import nook.feature.chat.pins.StarredPage
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * ADR-122: the conversation, the most-used screen. Its header (partner, presence, calls, overflow), the
 * jump-to-newest button with its unread count, the "New messages" divider and the starred page's empty state render
 * in the Nook theme, every control has a TalkBack name and a 48 dp target, and nothing is cut off at 200 percent text.
 * The parts are stateless, so no view model, ratchet or storage is involved.
 */
@RunWith(AndroidJUnit4::class)
class ConversationAccessibilityTest {

    @get:Rule
    val compose = createComposeRule()

    @Composable
    private fun Conversation() {
        Column {
            Header(
                presence = Presence.Here,
                typing = false,
                partnerName = "Sam",
                onOpenSpace = {},
                calls = {
                    NookIconButton(NookIcons.Phone, "Voice call", onClick = {})
                    NookIconButton(NookIcons.Video, "Video call", onClick = {})
                },
                overflow = { NookIconButton(NookIcons.More, "More options", onClick = {}) },
            )
            UnreadDividerLine()
            JumpToNewest(unread = 3, onClick = {})
        }
    }

    @Test
    fun conversationPartsRenderWithLabelledLargeControls() {
        compose.setNookContent { Conversation() }
        compose.onNodeWithText("Sam").assertExists()
        compose.onNodeWithText("New messages").assertExists()
        compose.onNodeWithContentDescription("Jump to the newest message, 3 unread").assertExists()
        // The name opens Our space, then two calls, the overflow and the jump button.
        compose.assertControlsLabelledAndLarge(expectAtLeast = 5)
    }

    @Test
    fun conversationPartsAtTwiceTheTextSizeClipNothing() {
        compose.setNookContent(fontScale = 2f) { Conversation() }
        compose.assertNoClippedText()
    }

    @Test
    fun starredPageEmptyStateRendersWithALabelledBackButton() {
        compose.setNookContent { StarredPage(emptyList(), "Sam", onJump = {}, onUnstar = {}, onBack = {}) }
        compose.onNodeWithText("Nothing starred yet").assertExists()
        compose.assertControlsLabelledAndLarge(expectAtLeast = 1)
    }
}
