package nook.feature.lock

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.testing.FakeClock
import nook.core.testing.TestDispatcherProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AppLockControllerTest {
    private companion object {
        const val WINDOW = 5 * 60 * 1000L
    }

    private class FakeStorage : LockableStorage {
        var open = false
        var unlocks = 0
        var locks = 0
        var sweeps = 0
        var unlockSweeps = 0
        var delay: String? = null
        var failWith: ErrorCode? = null

        override suspend fun unlock(): Outcome<Unit> {
            failWith?.let { return failure(it) }
            unlocks++
            open = true
            return Outcome.Unit
        }

        override suspend fun lock() {
            locks++
            open = false
        }

        override suspend fun afterFirstUnlock() {
            sweeps++
        }

        override suspend fun afterUnlock() {
            unlockSweeps++
        }

        override suspend fun storedLockDelay(): String? = delay
    }

    private var secure = true
    private val storage = FakeStorage()
    private val clock = FakeClock()

    private fun TestScope.controller() = AppLockController(
        storage,
        { secure },
        clock,
        TestDispatcherProvider(kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)),
    )

    private suspend fun AppLockController.unlockNow() {
        assertTrue(beginAuthentication())
        onAuthenticationResult(AuthenticationResult.Success)
    }

    @Test
    fun `the lock is fresh only for the window after an authentication, and never while locked`() = runTest {
        val lock = controller()
        assertFalse("locked: never fresh", lock.authenticatedWithin(WINDOW))
        lock.unlockNow()
        assertTrue(lock.authenticatedWithin(WINDOW))
        clock.advanceMillis(WINDOW + 1)
        assertFalse("the window passed", lock.authenticatedWithin(WINDOW))
        lock.noteAuthenticated()
        assertTrue("a re-authentication renews it", lock.authenticatedWithin(WINDOW))
        lock.lockNow()
        lock.noteAuthenticated()
        assertFalse("a prompt result while locked changes nothing", lock.authenticatedWithin(WINDOW))
    }

    @Test
    fun `starts locked and opens storage only after a successful prompt`() = runTest {
        val lock = controller()
        assertEquals(LockState.Locked, lock.state.value)
        assertTrue(lock.beginAuthentication())
        assertEquals(LockState.Authenticating, lock.state.value)
        assertFalse("a second prompt cannot start", lock.beginAuthentication())
        lock.onAuthenticationResult(AuthenticationResult.Success)
        assertEquals(LockState.Unlocked, lock.state.value)
        assertTrue(storage.open)
        // A result that arrives without a prompt in progress is ignored.
        lock.onAuthenticationResult(AuthenticationResult.Success)
        assertEquals(1, storage.unlocks)
    }

    @Test
    fun `cancel, lockout, errors and storage failures never open the app`() = runTest {
        val lock = controller()
        lock.beginAuthentication()
        lock.onAuthenticationResult(AuthenticationResult.Cancelled)
        assertEquals(LockState.Locked, lock.state.value)
        lock.beginAuthentication()
        lock.onAuthenticationResult(AuthenticationResult.LockedOut)
        assertEquals(LockState.Failed(FailureReason.LockedOut), lock.state.value)
        lock.beginAuthentication()
        lock.onAuthenticationResult(AuthenticationResult.Error)
        assertEquals(LockState.Failed(FailureReason.AuthenticationError), lock.state.value)
        storage.failWith = ErrorCode.CRYPTO_KEY_UNAVAILABLE
        lock.unlockNow()
        assertEquals(LockState.Failed(FailureReason.StorageUnavailable), lock.state.value)
        assertFalse(storage.open)
    }

    @Test
    fun `a phone without a screen lock never unlocks`() = runTest {
        secure = false
        val lock = controller()
        assertEquals(LockState.DeviceNotSecure, lock.state.value)
        assertFalse(lock.beginAuthentication())
        assertEquals(0, storage.unlocks)
        // After a screen lock is added, returning to the app offers the normal unlock.
        secure = true
        lock.processStarted()
        runCurrent()
        assertEquals(LockState.Locked, lock.state.value)
    }

    @Test
    fun `immediate delay locks on background and zeroes keys`() = runTest {
        val lock = controller()
        lock.unlockNow()
        lock.processStopped()
        runCurrent()
        assertEquals(LockState.Locked, lock.state.value)
        assertFalse(storage.open)
    }

    @Test
    fun `timed delay locks only after the delay`() = runTest {
        storage.delay = LockDelay.ThirtySeconds.storageValue
        val lock = controller()
        lock.unlockNow()

        lock.processStopped()
        runCurrent()
        clock.advanceMillis(29_000)
        advanceTimeBy(29_000)
        lock.processStarted()
        runCurrent()
        assertEquals("back within the delay", LockState.Unlocked, lock.state.value)

        lock.processStopped()
        runCurrent()
        clock.advanceMillis(30_000)
        advanceTimeBy(30_001)
        assertEquals("the timer locked in the background", LockState.Locked, lock.state.value)
        assertFalse(storage.open)
    }

    @Test
    fun `a late timer cannot leave content visible on return`() = runTest {
        storage.delay = LockDelay.ThirtySeconds.storageValue
        val lock = controller()
        lock.unlockNow()
        lock.processStopped()
        runCurrent()
        // Deep sleep: boot-elapsed time moved on, the coroutine timer has not fired yet.
        clock.advanceMillis(120_000)
        lock.processStarted()
        // Synchronous: content is hidden before any coroutine runs.
        assertEquals(LockState.Locked, lock.state.value)
        runCurrent()
        assertFalse(storage.open)
    }

    @Test
    fun `leaving for the device credential screen does not relock`() = runTest {
        val lock = controller()
        assertTrue(lock.beginAuthentication())
        lock.processStopped()
        runCurrent()
        lock.processStarted()
        runCurrent()
        assertEquals(LockState.Authenticating, lock.state.value)
        lock.onAuthenticationResult(AuthenticationResult.Success)
        assertEquals(LockState.Unlocked, lock.state.value)
    }

    @Test
    fun `removing the screen lock while away locks and refuses`() = runTest {
        storage.delay = LockDelay.FiveMinutes.storageValue
        val lock = controller()
        lock.unlockNow()
        lock.processStopped()
        runCurrent()
        secure = false
        lock.processStarted()
        runCurrent()
        assertEquals(LockState.DeviceNotSecure, lock.state.value)
        assertFalse(storage.open)
    }

    @Test
    fun `sweeper runs once per process and lockNow is immediate`() = runTest {
        val lock = controller()
        lock.unlockNow()
        lock.lockNow()
        assertEquals(LockState.Locked, lock.state.value)
        assertFalse(storage.open)
        lock.unlockNow()
        assertEquals(1, storage.sweeps)
        assertEquals("the view-once and temporary sweep runs after every unlock", 2, storage.unlockSweeps)
        assertEquals(2, storage.unlocks)
    }

    @Test
    fun `stored lock delay parsing is total and defaults to the most private choice`() {
        assertEquals(LockDelay.Immediately, LockDelay.parse(null))
        assertEquals(LockDelay.Immediately, LockDelay.parse("-1"))
        assertEquals(LockDelay.Immediately, LockDelay.parse("garbage"))
        LockDelay.entries.forEach { assertEquals(it, LockDelay.parse(it.storageValue)) }
    }
}
