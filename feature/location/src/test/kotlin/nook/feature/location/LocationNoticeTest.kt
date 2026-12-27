package nook.feature.location

import androidx.core.app.NotificationCompat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/** The sharer's notification (acceptance test 7): never a name, never a place, never "New activity". */
class LocationNoticeTest {
    private val words = LocationNotice.Words(
        title = "Sharing your location with your partner",
        discreetTitle = "Location sharing is on",
        until = "Until %1\$s",
        confirm = "Reminder: still sharing. Tap Keep sharing by %1\$s, or it ends then.",
    )

    @Test
    fun ordinaryNoticeSaysWhoSeesItAndWhenItEnds() {
        val text = LocationNotice.text(discreet = false, endsAt = "18:30", words = words)
        assertEquals("Sharing your location with your partner", text.title)
        assertEquals("Until 18:30", text.text)
        assertEquals(NotificationCompat.VISIBILITY_PRIVATE, text.visibility)
    }

    @Test
    fun discreetModeKeepsTheIndicatorButSaysLess() {
        val text = LocationNotice.text(discreet = true, endsAt = "18:30", words = words)
        assertEquals("Location sharing is on", text.title)
        assertEquals("Until 18:30", text.text)
        assertEquals(NotificationCompat.VISIBILITY_SECRET, text.visibility)
        assertFalse(text.title.contains("partner"))
    }

    @Test
    fun theDailyReminderAsksForTheConfirmationWithATimeOnly() {
        val text = LocationNotice.text(discreet = false, endsAt = "Fri 18:30", words = words, confirmBy = "Tue 09:00")
        assertEquals("Reminder: still sharing. Tap Keep sharing by Tue 09:00, or it ends then.", text.text)
        val discreet = LocationNotice.text(discreet = true, endsAt = "Fri 18:30", words = words, confirmBy = "09:00")
        assertEquals("Location sharing is on", discreet.title)
        assertEquals(NotificationCompat.VISIBILITY_SECRET, discreet.visibility)
    }
}
