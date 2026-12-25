package nook.feature.lock

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.result.Outcome
import nook.core.testing.FakeClock
import nook.core.testing.TestDispatcherProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Security review L-4 (ADR-097): every new activity outside a picture-in-picture window ends one for the lock, in case
 * the window ended unseen during a recreation. Ending one that was never entered must change nothing.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppLockPictureInPictureEndTest {
    private class Storage : LockableStorage {
        var open = false
        val delay: String = LockDelay.ThirtySeconds.storageValue

        override suspend fun unlock(): Outcome<Unit> {
            open = true
            return Outcome.Unit
        }

        override suspend fun lock() {
            open = false
        }

        override fun veil(on: Boolean) = Unit

        override suspend fun afterFirstUnlock() = Unit

        override suspend fun afterUnlock() = Unit

        override suspend fun storedLockDelay(): String? = delay
    }

    private val storage = Storage()
    private val clock = FakeClock()

    private fun TestScope.controller() =
        AppLockController(storage, { true }, clock, TestDispatcherProvider(StandardTestDispatcher(testScheduler)))

    private suspend fun AppLockController.unlockNow() {
        assertTrue(beginAuthentication())
        onAuthenticationResult(AuthenticationResult.Success)
    }

    @Test
    fun `ending a window that was never entered changes nothing`() = runTest {
        val lock = controller()
        lock.unlockNow()
        assertFalse("not in a window", lock.pictureInPicture(entered = false))
        runCurrent()
        assertEquals(LockState.Unlocked, lock.state.value)
        clock.advanceMillis(60_000)
        advanceTimeBy(60_000)
        assertEquals("no departure was recorded: staying in Nook never locks", LockState.Unlocked, lock.state.value)
        // Away (ON_STOP), a new activity ends no window either: neither restarts nor cancels the delay.
        lock.processStopped()
        runCurrent()
        clock.advanceMillis(20_000)
        advanceTimeBy(20_000)
        assertFalse(lock.pictureInPicture(entered = false))
        runCurrent()
        clock.advanceMillis(10_000)
        advanceTimeBy(10_001)
        assertEquals("30 s after leaving", LockState.Locked, lock.state.value)
        assertFalse(storage.open)
    }

    @Test
    fun `a window that ended unseen across a recreation leaves the resume a full return`() = runTest {
        // Security review L-4: the activity was destroyed in the window for a configuration change and the window
        // ended before the next activity existed. The next activity ends it for the lock, then reports the return.
        val lock = controller()
        lock.unlockNow()
        lock.pictureInPicture(entered = true)
        runCurrent()
        clock.advanceMillis(10_000)
        advanceTimeBy(10_000)
        assertTrue("it was in the window", lock.pictureInPicture(entered = false))
        lock.processStarted() // PipHost at the resume.
        runCurrent()
        assertEquals("back within the delay", LockState.Unlocked, lock.state.value)
        clock.advanceMillis(60_000)
        advanceTimeBy(60_000)
        assertEquals("a real return cancelled the timer", LockState.Unlocked, lock.state.value)
        // The same after the delay passed: hidden synchronously.
        lock.pictureInPicture(entered = true)
        runCurrent()
        clock.advanceMillis(31_000)
        assertTrue(lock.pictureInPicture(entered = false))
        lock.processStarted()
        assertEquals(LockState.Locked, lock.state.value)
        runCurrent()
        assertFalse(storage.open)
    }

    @Test
    fun `a window told ended and entered again keeps its first departure time`() = runTest {
        // Defence in depth for the recreation path: an end and a re-entry never restart the delay.
        val lock = controller()
        lock.unlockNow()
        lock.pictureInPicture(entered = true)
        runCurrent()
        clock.advanceMillis(20_000)
        advanceTimeBy(20_000)
        lock.pictureInPicture(entered = false)
        lock.pictureInPicture(entered = true)
        runCurrent()
        clock.advanceMillis(10_000)
        advanceTimeBy(10_001)
        assertEquals("30 s after the first entry", LockState.Locked, lock.state.value)
        assertFalse(storage.open)
    }
}
