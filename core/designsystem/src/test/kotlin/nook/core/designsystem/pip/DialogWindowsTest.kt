package nook.core.designsystem.pip

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-097 amendment M1: open dialog and popup windows are counted, and `open` follows the count. */
class DialogWindowsTest {
    @Test
    fun handlesAreCountedAndOpenFollowsThem() {
        val before = DialogWindows.openHandles
        assertEquals("no window left open by another test", 0, before)
        assertFalse(DialogWindows.open.value)
        val dialog = DialogWindows.present()
        val menu = DialogWindows.present()
        assertEquals(2, DialogWindows.openHandles)
        assertTrue(DialogWindows.open.value)
        dialog.close()
        assertTrue("one window still open", DialogWindows.open.value)
        menu.close()
        assertEquals(0, DialogWindows.openHandles)
        assertFalse(DialogWindows.open.value)
    }

    @Test
    fun closingTwiceCountsOnce() {
        val first = DialogWindows.present()
        val second = DialogWindows.present()
        first.close()
        first.close()
        assertEquals("a second close never releases another window's handle", 1, DialogWindows.openHandles)
        assertTrue(DialogWindows.open.value)
        second.close()
        assertEquals(0, DialogWindows.openHandles)
        assertFalse(DialogWindows.open.value)
    }

    @Test
    fun manyNestedWindowsCloseInAnyOrder() {
        val handles = List(16) { DialogWindows.present() }
        assertEquals(16, DialogWindows.openHandles)
        handles.reversed().forEachIndexed { index, handle ->
            assertTrue(DialogWindows.open.value)
            handle.close()
            assertEquals(16 - index - 1, DialogWindows.openHandles)
        }
        assertFalse(DialogWindows.open.value)
    }
}
