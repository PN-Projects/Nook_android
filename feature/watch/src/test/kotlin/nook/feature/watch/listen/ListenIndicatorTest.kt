package nook.feature.watch.listen

import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import nook.core.designsystem.secure.DiscreetNotice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Listen together's notification and what the media session publishes (ADR-118, security review M and L): music
 * plays out of sight only with the notification verified on screen; discreet mode reaches the notification and the
 * session's title; the session never publishes an exact duration, the playlist's length or the track's place.
 */
class ListenIndicatorTest {

    @Test
    fun `a blocked channel or notifications turned off never count as shown`() {
        assertFalse(ListenIndicator.canShow(true, NotificationManagerCompat.IMPORTANCE_NONE))
        assertFalse(ListenIndicator.canShow(false, NotificationManagerCompat.IMPORTANCE_LOW))
        assertFalse(ListenIndicator.canShow(false, null))
        assertTrue(ListenIndicator.canShow(true, NotificationManagerCompat.IMPORTANCE_LOW))
        // Not created yet: the service creates it at low importance when it posts.
        assertTrue(ListenIndicator.canShow(true, null))
        // Blocked wins over everything else, even a notification Android still lists.
        assertEquals(ListenIndicator.Check.Blocked, ListenIndicator.check(false, foreground = true, posted = true))
    }

    @Test
    fun `shown only while in the foreground and listed among the active notifications`() {
        assertEquals(ListenIndicator.Check.NotRunning, ListenIndicator.check(true, foreground = false, posted = true))
        assertEquals(ListenIndicator.Check.Missing, ListenIndicator.check(true, foreground = true, posted = false))
        assertEquals(ListenIndicator.Check.Visible, ListenIndicator.check(true, foreground = true, posted = true))
    }

    @Test
    fun `discreet mode gives the neutral title, no body, secret on the lock screen and no media player`() {
        val ordinary = ListenNotice.ordinary(TITLE)
        assertEquals(NotificationCompat.VISIBILITY_PRIVATE, ordinary.visibility)
        assertNull(ordinary.text)
        assertTrue(ListenNotice.mediaStyle(discreet = false))
        val discreet = DiscreetNotice.content(true, ordinary, NEUTRAL)
        assertEquals(NEUTRAL, discreet.title)
        assertNull(discreet.text)
        assertEquals(NotificationCompat.VISIBILITY_SECRET, discreet.visibility)
        assertFalse(ListenNotice.mediaStyle(discreet = true))
    }

    @Test
    fun `the session's published title follows discreet mode`() {
        val snapshot = ListenSnapshot(playing = true, positionMillis = 12_000, durationMillis = 187_345)
        assertEquals(TITLE, ListenPublication.of(snapshot, discreet = false, TITLE, NEUTRAL).title)
        assertEquals(NEUTRAL, ListenPublication.of(snapshot, discreet = true, TITLE, NEUTRAL).title)
    }

    @Test
    fun `the session publishes a coarse duration and never passes it`() {
        assertNull(ListenPublication.coarse(0))
        assertEquals(10_000L, ListenPublication.coarse(1))
        assertEquals(10_000L, ListenPublication.coarse(10_000))
        assertEquals(190_000L, ListenPublication.coarse(187_345))
        val shown = ListenPublication.of(ListenSnapshot(true, 187_345, 187_345), false, TITLE, NEUTRAL)
        assertEquals(190_000L, shown.durationMillis)
        assertTrue(shown.positionMillis <= shown.durationMillis!!)
        for (duration in listOf(1L, 999L, 59_999L, 3_600_001L)) {
            val coarse = ListenPublication.coarse(duration)!!
            assertTrue(coarse >= duration && coarse % ListenPublication.DURATION_STEP_MILLIS == 0L)
            assertTrue(coarse - duration < ListenPublication.DURATION_STEP_MILLIS)
        }
        // The window is fixed: three placeholders, the current one in the middle, whatever the playlist.
        assertEquals(3, ListenPublication.ITEMS)
        assertEquals(1, ListenPublication.CURRENT)
    }

    private companion object {
        const val TITLE = "Listening together"
        const val NEUTRAL = "New activity"
    }
}
