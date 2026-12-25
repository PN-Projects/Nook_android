package nook.feature.watch

import nook.core.media.watch.WatchEnd
import nook.core.media.watch.WatchPhase
import nook.core.media.watch.WatchWait
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-097: when a film can go into a small window, and which transport action it offers. */
class WatchPictureInPictureTest {
    private fun ui(phase: WatchPhase, open: Boolean = true) = WatchUi(phase = phase, playerOpen = open)

    @Test
    fun `only a film open in the player can go into the window`() {
        val running = listOf(
            WatchPhase.Countdown(0),
            WatchPhase.Playing,
            WatchPhase.Paused,
            WatchPhase.Waiting(WatchWait.PartnerBuffering),
        )
        running.forEach { assertTrue(it.toString(), ui(it).filmForPictureInPicture) }
        running.forEach { assertFalse("no player open", ui(it, open = false).filmForPictureInPicture) }
        val notYetOrOver = listOf(WatchPhase.Idle, WatchPhase.Preparing, WatchPhase.Ended(WatchEnd.Finished))
        notYetOrOver.forEach { assertFalse(it.toString(), ui(it).filmForPictureInPicture) }
    }

    @Test
    fun `the window offers Pause while playing or counting down, Play otherwise`() {
        assertTrue(ui(WatchPhase.Playing).playingForPictureInPicture)
        assertTrue(ui(WatchPhase.Countdown(5)).playingForPictureInPicture)
        assertFalse(ui(WatchPhase.Paused).playingForPictureInPicture)
        assertFalse(ui(WatchPhase.Waiting(WatchWait.MyBuffering)).playingForPictureInPicture)
    }

    @Test
    fun `the displayed size applies the pixel ratio and is total`() {
        assertEquals(1920 to 1080, displayedSize(1920, 1080, 1f))
        // Anamorphic: 1440 stored pixels shown 4:3 wider.
        assertEquals(1920 to 1080, displayedSize(1440, 1080, 4f / 3f))
        assertEquals("a broken ratio counts as square", 640 to 480, displayedSize(640, 480, Float.NaN))
        assertEquals(640 to 480, displayedSize(640, 480, 0f))
        assertEquals(640 to 480, displayedSize(640, 480, Float.POSITIVE_INFINITY))
        assertNull(displayedSize(0, 1080, 1f))
        assertNull(displayedSize(1920, -1, 1f))
    }
}
