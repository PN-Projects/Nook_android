package nook.core.common.platform

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-096 amendment: the process-wide notification quiet a Private call holds. */
class NotificationQuietTest {
    @Test
    fun `quiet lasts exactly while a handle is open`() {
        val before = NotificationQuiet.openHolds
        val handle = NotificationQuiet.hold()
        assertTrue(NotificationQuiet.quiet.value)
        handle.close()
        assertEquals(before, NotificationQuiet.openHolds)
        assertEquals(before > 0, NotificationQuiet.quiet.value)
    }

    @Test
    fun `two holders never lift each other's quiet and a second close changes nothing`() {
        val first = NotificationQuiet.hold()
        val second = NotificationQuiet.hold()
        first.close()
        first.close()
        assertTrue("the second holder still holds", NotificationQuiet.quiet.value)
        second.close()
        assertFalse(NotificationQuiet.quiet.value)
        assertEquals(0, NotificationQuiet.openHolds)
    }
}
