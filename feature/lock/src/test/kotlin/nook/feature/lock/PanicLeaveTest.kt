package nook.feature.lock

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-098 item 2f (security review H): below Android 13 a panic's recents thumbnail is blank. */
class PanicLeaveTest {
    private var opened = 0
    private var closed = 0

    private fun guard(sdk: Int) = PanicRecentsGuard(sdk) {
        opened++
        AutoCloseable { closed++ }
    }

    @Test
    fun `below Android 13 the secure flag is held from the panic until the next unlock`() {
        listOf(26, 29, 32).forEach { sdk ->
            opened = 0
            closed = 0
            val guard = guard(sdk)
            guard.engage()
            guard.engage()
            assertTrue(guard.engaged)
            assertEquals("one handle however many panics", 1, opened)
            guard.release()
            guard.release()
            assertFalse(guard.engaged)
            assertEquals("closed once", 1, closed)
        }
    }

    @Test
    fun `Android 13 and later take no recents snapshot, so nothing is forced`() {
        val guard = guard(33)
        guard.engage()
        assertFalse(guard.engaged)
        assertEquals(0, opened)
        guard.release()
        assertEquals(0, closed)
    }

    @Test
    fun `the flag is on before the task leaves, and the task leaves only after the lock screen was drawn`() {
        val guard = guard(26)
        val events = mutableListOf<String>()
        var pending: (() -> Unit)? = null
        val leave = PanicLeave(guard) { action ->
            events += "scheduled; secure=${guard.engaged}"
            pending = action
        }
        leave.leave { events += "moved to back; secure=${guard.engaged}" }
        assertEquals("nothing leaves in the panic's own turn", listOf("scheduled; secure=true"), events)
        pending!!.invoke()
        assertEquals(listOf("scheduled; secure=true", "moved to back; secure=true"), events)
    }
}
