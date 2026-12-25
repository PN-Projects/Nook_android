package nook.feature.chat

import nook.core.media.VaultRef
import nook.core.storage.db.MessageKind
import nook.core.storage.db.MessageState
import nook.core.storage.db.TransferState
import nook.feature.chat.voice.voiceDisclosure
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Which held voice notes play inline (ADR-091) and when a loaded one must be freed, plus what the composer discloses
 * around the microphone (security review of the voice notes UI: H1, M1, M2, M3).
 */
class VoiceNoteInlineTest {

    private fun attachment(
        kind: MessageKind = MessageKind.VoiceNote,
        viewOnce: Boolean = false,
        openable: Boolean = true,
    ) = AttachmentView(
        kind = kind,
        state = TransferState.Complete,
        size = 1_000,
        done = 1_000,
        thumbnail = null,
        accepted = true,
        failure = null,
        name = null,
        ref = if (openable) VaultRef("att", "file", ByteArray(4)) else null,
        viewOnce = viewOnce,
        consumed = false,
        durationMillis = 3_000,
    )

    private fun item(id: String, attachment: AttachmentView?, deleted: Boolean = false) = ChatItem(
        id = id,
        mine = false,
        body = null,
        deleted = deleted,
        edited = false,
        state = MessageState.Delivered,
        timeMillis = 0,
        reply = null,
        myReaction = null,
        partnerReaction = null,
        captureProtected = attachment?.viewOnce == true,
        attachment = attachment,
    )

    @Test
    fun `a held voice note plays inline`() {
        assertTrue(playsInline(attachment()))
    }

    @Test
    fun `a view-once voice note never plays inline, it takes the viewer that consumes and shreds it`() {
        // Valid on the wire from another version or a modified app: the receiver fails closed (FR-MEDIA-7).
        assertFalse(playsInline(attachment(viewOnce = true)))
    }

    @Test
    fun `photos, videos and files, and a note without its file or key, never play inline`() {
        assertFalse(playsInline(attachment(kind = MessageKind.Photo)))
        assertFalse(playsInline(attachment(kind = MessageKind.Video)))
        assertFalse(playsInline(attachment(kind = MessageKind.File)))
        assertFalse(playsInline(attachment(openable = false)))
    }

    @Test
    fun `a loaded note stays only while it is still in the list, not deleted and still openable`() {
        val note = item("a", attachment())
        assertTrue(stillPlayable(listOf(item("b", attachment()), note), "a"))
        // Deleted for both, disappeared (gone from the list), shredded (no file or key), or now view-once.
        assertFalse(stillPlayable(listOf(item("a", attachment(), deleted = true)), "a"))
        assertFalse(stillPlayable(listOf(item("b", attachment())), "a"))
        assertFalse(stillPlayable(emptyList(), "a"))
        assertFalse(stillPlayable(listOf(item("a", attachment(openable = false))), "a"))
        assertFalse(stillPlayable(listOf(item("a", null)), "a"))
        assertFalse(stillPlayable(listOf(item("a", attachment(viewOnce = true))), "a"))
    }

    @Test
    fun `the protection choice shows whenever a new message can be written or recorded`() {
        // The normal state with the microphone showing: empty, unfocused field, nothing chosen yet (FR-MEDIA-19).
        assertTrue(voiceDisclosure(editing = false, recording = false, protect = false).protectChip)
        // While a note is held or locked, before the release that sends it.
        assertTrue(voiceDisclosure(editing = false, recording = true, protect = false).protectChip)
        assertFalse(voiceDisclosure(editing = true, recording = false, protect = false).protectChip)
    }

    @Test
    fun `while recording the verified line shows, and the best-effort caption when protected`() {
        // FR-MEDIA-5: a held note skips the send preview, so its line is on screen before the release.
        val plain = voiceDisclosure(editing = false, recording = true, protect = false)
        assertTrue(plain.verified)
        assertFalse(plain.bestEffort)
        val protectedNote = voiceDisclosure(editing = false, recording = true, protect = true)
        assertTrue(protectedNote.verified)
        assertTrue(protectedNote.bestEffort)
        assertEquals(
            voiceDisclosure(editing = false, recording = false, protect = true).copy(protectChip = false),
            voiceDisclosure(editing = true, recording = false, protect = true),
        )
        assertFalse(voiceDisclosure(editing = false, recording = false, protect = true).verified)
    }
}
