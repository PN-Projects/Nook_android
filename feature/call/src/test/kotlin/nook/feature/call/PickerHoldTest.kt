package nook.feature.call

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-077 item 4: the quiet-session hold while a picker is in front, bounded and never started from nothing. */
@OptIn(ExperimentalCoroutinesApi::class)
class PickerHoldTest {

    private var wished = true

    private fun TestScope.hold() = PickerHold(backgroundScope, HOLD, wished = { wished })

    @Test
    fun `a hold keeps a wished session and ends on return`() = runTest {
        val hold = hold()
        hold.set(true)
        assertTrue(hold.picking.value)
        hold.set(false)
        assertFalse(hold.picking.value)
    }

    @Test
    fun `a picker never starts a session nobody wished for, read at the moment it opens`() = runTest {
        val hold = hold()
        wished = false
        hold.set(true)
        assertFalse(hold.picking.value)
    }

    @Test
    fun `a hold ends after its bound`() = runTest {
        val hold = hold()
        hold.set(true)
        advanceTimeBy(HOLD - 1)
        runCurrent()
        assertTrue(hold.picking.value)
        advanceTimeBy(2)
        runCurrent()
        assertFalse(hold.picking.value)
    }

    @Test
    fun `the screen turning off ends a hold and its timer`() = runTest {
        val hold = hold()
        hold.set(true)
        hold.screenOff()
        assertFalse(hold.picking.value)
        // The cancelled timer never fires into a later hold: a new hold gets a fresh bound, not its remainder.
        advanceTimeBy(HOLD / 2)
        hold.set(true)
        advanceTimeBy(HOLD / 2 + 1)
        runCurrent()
        assertTrue(hold.picking.value)
        advanceTimeBy(HOLD / 2)
        runCurrent()
        assertFalse("the new hold ends at its own bound", hold.picking.value)
    }

    @Test
    fun `a hold ends with the watch session that wished for it`() = runTest {
        val hold = hold()
        hold.set(true)
        hold.watchingChanged(was = false, now = true)
        assertTrue(hold.picking.value)
        hold.watchingChanged(was = true, now = false)
        assertFalse(hold.picking.value)
    }

    private companion object {
        const val HOLD = 120_000L
    }
}
