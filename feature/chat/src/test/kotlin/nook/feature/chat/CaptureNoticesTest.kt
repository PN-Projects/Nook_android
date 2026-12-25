package nook.feature.chat

import kotlinx.coroutines.test.runTest
import nook.core.common.platform.NookClock
import nook.core.designsystem.secure.CaptureDecision
import nook.core.designsystem.secure.CaptureSupport
import nook.core.designsystem.secure.ScreenCaptureKind
import nook.core.protocol.chat.CaptureKind
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.SystemLines
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * ADR-101: the rate limit between Android's capture callbacks and the chat, the line codes, which viewer items hold to
 * view (FR-MEDIA-12), and that a secure screen sends nothing (rule 11: a person who turns screenshots off is never
 * the subject of a notice, because no capture of Nook can be taken or reported).
 */
class CaptureNoticesTest {

    private class Clock : NookClock {
        var nanos = 0L

        override fun nowEpochMillis(): Long = nanos / NANOS_PER_MILLI

        override fun monotonicNanos(): Long = nanos

        override fun bootElapsedMillis(): Long = nanos / NANOS_PER_MILLI
    }

    @Test
    fun `three at once, then one a minute`() = runTest {
        val clock = Clock()
        val noted = mutableListOf<CaptureKind>()
        val notices = CaptureNotices(clock, shown = { true }) { noted += it }
        repeat(CaptureNotices.BURST) { assertTrue(notices.on(ScreenCaptureKind.Screenshot)) }
        assertFalse("over the limit: shown to this person only", notices.on(ScreenCaptureKind.Recording))
        clock.nanos += 30 * NANOS_PER_SECOND
        assertFalse(notices.on(ScreenCaptureKind.Screenshot))
        clock.nanos += 30 * NANOS_PER_SECOND
        assertTrue(notices.on(ScreenCaptureKind.Recording))
        assertEquals(List(CaptureNotices.BURST) { CaptureKind.Screenshot } + CaptureKind.Recording, noted)
    }

    @Test
    fun `a burst of screenshots is bounded however long it lasts`() = runTest {
        val clock = Clock()
        var noted = 0
        val notices = CaptureNotices(clock, shown = { true }) { noted++ }
        // One screenshot a second for an hour.
        repeat(3_600) {
            notices.on(ScreenCaptureKind.Screenshot)
            clock.nanos += NANOS_PER_SECOND
        }
        assertTrue("at most the burst plus one a minute: $noted", noted <= CaptureNotices.BURST + 60)
    }

    @Test
    fun `a secure screen hands nothing to the chat`() = runTest {
        var noted = 0
        val notices = CaptureNotices(Clock(), shown = { true }) { noted++ }
        // As CaptureWatch does: only captures the decision keeps reach the chat.
        ScreenCaptureKind.entries.forEach { kind ->
            if (CaptureDecision.notice(kind, CaptureSupport.ScreenshotsAndRecordings, secure = true)) notices.on(kind)
        }
        assertEquals(0, noted)
    }

    @Test
    fun `a capture while content is hidden is dropped, not kept for later, and takes no token`() = runTest {
        val clock = Clock()
        var shown = false
        val noted = mutableListOf<CaptureKind>()
        val notices = CaptureNotices(clock, shown = { shown }) { noted += it }
        // Integration review L2: a lock or panic closes protected views and a recording is reported meanwhile.
        repeat(CaptureNotices.BURST + 2) {
            ScreenCaptureKind.entries.forEach { assertFalse(notices.on(it)) }
        }
        assertTrue("nothing reaches the chat while veiled or locked", noted.isEmpty())
        shown = true
        // Nothing was kept: only a new capture is handed on, and the dropped ones used none of the burst.
        repeat(CaptureNotices.BURST) { assertTrue(notices.on(ScreenCaptureKind.Recording)) }
        assertEquals(List(CaptureNotices.BURST) { CaptureKind.Recording }, noted)
    }

    @Test
    fun `line codes map both ways and nothing else is a capture`() {
        CaptureKind.entries.forEach { assertEquals(it, captureKindOf(it.lineCode())) }
        assertEquals(SystemLines.CAPTURE_SCREENSHOT, CaptureKind.Screenshot.lineCode())
        assertNull(captureKindOf(SystemLines.RESTORE_DONE))
        assertNull(captureKindOf(null))
        assertNull(captureKindOf("capture.other"))
    }

    @Test
    fun `own capture lines never promise that the partner is told`() {
        val xml = File("src/main/res/values/strings.xml").readText(Charsets.UTF_8)
        val lines = Regex("""<string name="(chat_line_capture_[a-z_]+)">(.*?)</string>""").findAll(xml)
            .associate { it.groupValues[1] to it.groupValues[2] }
        assertEquals(4, lines.size)
        lines.values.forEach { text ->
            listOf("is told", "sees a note", "leaves a note").forEach {
                assertFalse("\"$it\" in: $text", text.lowercase().contains(it))
            }
        }
    }

    @Test
    fun `a restore line shows only as this phone's own, capture lines from either phone`() {
        listOf(SystemLines.RESTORE_IDENTITY_CHANGED, SystemLines.RESTORE_DONE, SystemLines.RESTORE_CANCELLED).forEach {
            assertNull("an incoming $it shows nothing", systemLineText(it, mine = false))
            assertTrue(systemLineText(it, mine = true) != null)
        }
        assertEquals(
            R.string.chat_line_restore_identity_changed,
            systemLineText(SystemLines.RESTORE_IDENTITY_CHANGED, mine = true),
        )
        assertEquals(
            R.string.chat_line_capture_screenshot_partner,
            systemLineText(SystemLines.CAPTURE_SCREENSHOT, mine = false),
        )
        assertEquals(R.string.chat_line_capture_recording_mine, systemLineText(SystemLines.CAPTURE_RECORDING, true))
        assertNull(systemLineText("capture.other", mine = false))
        assertNull(systemLineText(null, mine = true))
    }

    @Test
    fun `protected and view-once photos and videos hold to view, nothing else does`() {
        fun view(kind: MessageKind, viewOnce: Boolean) = AttachmentView(
            kind = kind, state = null, size = 1, done = 1, thumbnail = null, accepted = true, failure = null,
            name = null, ref = null, viewOnce = viewOnce, consumed = false,
        )
        fun item(protected: Boolean) = ChatItem(
            id = "x", mine = false, body = null, deleted = false, edited = false, state = MessageState.Delivered,
            timeMillis = 0, reply = null, myReaction = null, partnerReaction = null, captureProtected = protected,
        )
        listOf(MessageKind.Photo, MessageKind.Video).forEach { kind ->
            assertTrue(holdsToView(item(protected = true), view(kind, viewOnce = false)))
            assertTrue(holdsToView(item(protected = true), view(kind, viewOnce = true)))
            assertTrue(holdsToView(item(protected = false), view(kind, viewOnce = true)))
            assertFalse(holdsToView(item(protected = false), view(kind, viewOnce = false)))
        }
        listOf(MessageKind.VoiceNote, MessageKind.File).forEach { kind ->
            assertFalse(holdsToView(item(protected = true), view(kind, viewOnce = true)))
        }
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
        const val NANOS_PER_SECOND = 1_000_000_000L
    }
}
