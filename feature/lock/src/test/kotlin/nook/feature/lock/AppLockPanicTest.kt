package nook.feature.lock

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.result.Outcome
import nook.core.testing.FakeClock
import nook.core.testing.TestDispatcherProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-098: the app lock's half of a panic hides content at once and never lets an unlock in progress win. */
@OptIn(ExperimentalCoroutinesApi::class)
class AppLockPanicTest {
    private class GatedStorage : LockableStorage {
        var open = false
        var veiled = false
        var locks = 0

        /** When set, unlock waits for it: the window in which a panic races an unlock. */
        var gate: CompletableDeferred<Unit>? = null

        override suspend fun unlock(): Outcome<Unit> {
            gate?.await()
            open = true
            return Outcome.Unit
        }

        override suspend fun lock() {
            locks++
            open = false
            veiled = false
        }

        override fun veil(on: Boolean) {
            veiled = on
        }

        override suspend fun afterFirstUnlock() = Unit

        override suspend fun afterUnlock() = Unit

        override suspend fun storedLockDelay(): String? = null
    }

    private val storage = GatedStorage()

    private fun TestScope.controller() =
        AppLockController(storage, { true }, FakeClock(), TestDispatcherProvider(StandardTestDispatcher(testScheduler)))

    private suspend fun AppLockController.open() {
        assertTrue(beginAuthentication())
        onAuthenticationResult(AuthenticationResult.Success)
    }

    @Test
    fun `hideNow hides unlocked content synchronously, then the lock closes storage`() = runTest {
        val lock = controller()
        lock.open()
        assertTrue(lock.contentMayShow())
        lock.hideNow()
        assertEquals("hidden before any coroutine ran", LockState.Locked, lock.state.value)
        assertTrue("content flows go empty at once", storage.veiled)
        assertFalse(lock.contentMayShow())
        assertFalse(lock.authenticatedWithin(Long.MAX_VALUE))
        lock.lockInOrder()
        runCurrent()
        assertFalse("keys zeroed", storage.open)
        assertEquals(1, storage.locks)
    }

    @Test
    fun `hiding twice and locking twice change nothing more`() = runTest {
        val lock = controller()
        lock.open()
        lock.hideNow()
        lock.lockInOrder()
        runCurrent()
        lock.hideNow()
        assertFalse("a locked app is never veiled behind the next unlock", storage.veiled)
        lock.lockInOrder()
        runCurrent()
        assertEquals(LockState.Locked, lock.state.value)
        assertFalse(storage.open)
        lock.open()
        assertEquals("unlocking works again afterwards", LockState.Unlocked, lock.state.value)
    }

    @Test
    fun `a panic while the prompt shows makes its success open nothing`() = runTest {
        val lock = controller()
        assertTrue(lock.beginAuthentication())
        lock.hideNow()
        assertEquals(LockState.Locked, lock.state.value)
        lock.onAuthenticationResult(AuthenticationResult.Success)
        assertEquals(LockState.Locked, lock.state.value)
        assertFalse(storage.open)
    }

    @Test
    fun `a panic while storage opens closes it again and never shows content`() = runTest {
        val lock = controller()
        val gate = CompletableDeferred<Unit>()
        storage.gate = gate
        assertTrue(lock.beginAuthentication())
        val seen = mutableListOf<LockState>()
        backgroundScope.launch { lock.state.collect { seen += it } }
        launch { lock.onAuthenticationResult(AuthenticationResult.Success) }
        runCurrent()
        assertEquals(LockState.Opening, lock.state.value)
        lock.hideNow()
        lock.lockInOrder()
        gate.complete(Unit)
        runCurrent()
        assertEquals(LockState.Locked, lock.state.value)
        assertFalse("storage closed again", storage.open)
        assertFalse("Unlocked was never published", LockState.Unlocked in seen)
    }

    @Test
    fun `hiding a locked app does nothing`() = runTest {
        val lock = controller()
        lock.hideNow()
        assertEquals(LockState.Locked, lock.state.value)
        assertFalse(storage.veiled)
        assertFalse(lock.contentMayShow())
    }
}
