package nook.core.designsystem.secure

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-101: one notice per recording, at the first moment it captures Nook. */
class RecordingTrackerTest {

    @Test
    fun `a recording is noticed once while it lasts`() {
        val tracker = RecordingTracker()
        assertTrue(tracker.onRecording(visible = true, secure = false))
        assertFalse(tracker.onRecording(visible = true, secure = false))
        assertFalse(tracker.onPolicy(secure = false))
        assertFalse(tracker.onRecording(visible = false, secure = false))
        assertTrue("a new recording is noticed again", tracker.onRecording(visible = true, secure = false))
    }

    @Test
    fun `a recording over protected content is noticed when the protection ends`() {
        val tracker = RecordingTracker()
        assertFalse(tracker.onRecording(visible = true, secure = true))
        assertFalse(tracker.onPolicy(secure = true))
        assertTrue(tracker.onPolicy(secure = false))
        assertFalse(tracker.onPolicy(secure = true))
        assertFalse(tracker.onPolicy(secure = false))
    }

    @Test
    fun `policy changes without a recording tell nothing`() {
        val tracker = RecordingTracker()
        assertFalse(tracker.onPolicy(secure = false))
        assertFalse(tracker.onPolicy(secure = true))
        assertFalse(tracker.onRecording(visible = false, secure = false))
        assertFalse(tracker.onPolicy(secure = false))
    }
}
