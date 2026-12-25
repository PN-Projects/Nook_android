package nook.feature.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** FR-CHAT-9 and ADR-096: when a message notice may be posted, over every combination of its inputs. */
class ChatNotifierPolicyTest {
    private val flags = listOf(false, true)

    @Test
    fun nothingIsPostedDuringAPrivateCall() {
        for (count in 0..2) for (visible in flags) for (hidden in flags) {
            assertFalse(ChatNotifier.shouldPost(count, visible, hidden, quiet = true))
        }
    }

    @Test
    fun outsideAPrivateCallTheUsualRulesDecide() {
        for (count in 0..2) for (visible in flags) for (hidden in flags) {
            val expected = count > 0 && !visible && !hidden
            assertEquals(expected, ChatNotifier.shouldPost(count, visible, hidden, quiet = false))
        }
        assertTrue(ChatNotifier.shouldPost(1, chatVisible = false, hidden = false, quiet = false))
    }
}
