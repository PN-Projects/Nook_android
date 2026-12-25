package nook.feature.lock

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
            // As StorageSession.lockLocked: closing open storage clears the veil; a lock of closed storage returns
            // early and leaves it, until the next unlock lifts it.
            if (open) veiled = false
            open = false
        }

        /** StorageSession.contentShown: open and not veiled. */
        val contentShown: Boolean get() = open && !veiled

        /** When set, the unlock sweeps wait for it: storage is open, content not yet shown. */
        var sweepGate: CompletableDeferred<Unit>? = null

        /** When set, runs inside veil(false): the moment an unlock shows content again. */
        var onUnveil: (() -> Unit)? = null

        override fun veil(on: Boolean) {
            veiled = on
            if (!on) onUnveil?.invoke()
        }

        override suspend fun afterFirstUnlock() = Unit

        override suspend fun afterUnlock() {
            sweepGate?.await()
        }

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
        assertFalse("a hide while locked changes nothing (closing storage cleared the veil)", storage.veiled)
        lock.lockInOrder()
        runCurrent()
        assertEquals(LockState.Locked, lock.state.value)
        assertFalse(storage.open)
        assertTrue("a lock of closed storage leaves its veil, fail closed", storage.veiled)
        lock.open()
        assertEquals("unlocking works again afterwards", LockState.Unlocked, lock.state.value)
        assertTrue("and the unlock lifts the veil", storage.contentShown)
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
    fun `a panic while the unlock sweeps run publishes Locked with content already hidden`() = runTest {
        // Security review L5: storage is open (StorageSession publishes contentShown there) before the sweeps end.
        val lock = controller()
        val sweeps = CompletableDeferred<Unit>()
        storage.sweepGate = sweeps
        assertTrue(lock.beginAuthentication())
        launch { lock.onAuthenticationResult(AuthenticationResult.Success) }
        runCurrent()
        assertEquals(LockState.Opening, lock.state.value)
        assertTrue("storage is open while the sweeps run", storage.open)
        assertFalse("but nothing is shown before showIfStillOpening", storage.contentShown)
        val shownWhenLocked = mutableListOf<Boolean>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            lock.state.collect { if (it == LockState.Locked) shownWhenLocked += storage.contentShown }
        }
        lock.hideNow()
        assertEquals("content was hidden when Locked was published", listOf(false), shownWhenLocked)
        lock.lockInOrder()
        sweeps.complete(Unit)
        runCurrent()
        assertEquals(LockState.Locked, lock.state.value)
        assertFalse("storage closed again", storage.open)
        assertFalse(storage.contentShown)
    }

    @Test
    fun `after a panic the lock screen does not open the prompt by itself until Nook is back`() = runTest {
        val lock = controller()
        lock.open()
        assertFalse(lock.promptHeld.value)
        lock.hideNow()
        assertTrue("held from the panic on", lock.promptHeld.value)
        // What the lock screen decides on its first composition after the panic: no beginAuthentication().
        assertFalse(shouldAutoPrompt(lock.state.value, promptedThisVisit = false, promptHeld = lock.promptHeld.value))
        lock.lockInOrder()
        runCurrent()
        assertFalse(
            "recomposition after the lock still opens no prompt",
            shouldAutoPrompt(lock.state.value, promptedThisVisit = false, promptHeld = lock.promptHeld.value),
        )
        lock.processStopped()
        runCurrent()
        lock.processStarted()
        runCurrent()
        assertFalse("back in Nook: the prompt opens by itself again", lock.promptHeld.value)
        assertTrue(shouldAutoPrompt(lock.state.value, promptedThisVisit = false, promptHeld = lock.promptHeld.value))
    }

    @Test
    fun `a successful unlock clears the held prompt`() = runTest {
        val lock = controller()
        lock.hideNow()
        assertTrue(lock.promptHeld.value)
        lock.open()
        assertEquals(LockState.Unlocked, lock.state.value)
        assertFalse(lock.promptHeld.value)
    }

    @Test
    fun `a panic can never land between showing content and publishing Unlocked`() = runTest {
        val lock = controller()
        var stateWhileShowing: LockState? = null
        var hideFinishedWhileShowing = true
        var panic: Thread? = null
        storage.onUnveil = {
            storage.onUnveil = null
            // The panic arrives on another thread exactly while the unlock shows content again.
            val racing = Thread { lock.hideNow() }.apply { start() }
            panic = racing
            racing.join(RACE_WAIT_MILLIS)
            hideFinishedWhileShowing = !racing.isAlive
            stateWhileShowing = lock.state.value
        }
        lock.open()
        checkNotNull(panic) { "the unlock showed content" }.join()
        assertFalse("the panic waited for the unlock's last step", hideFinishedWhileShowing)
        assertEquals("never Locked while content is shown", LockState.Opening, stateWhileShowing)
        assertEquals("then the panic hid it", LockState.Locked, lock.state.value)
        assertTrue("content veiled again", storage.veiled)
    }

    @Test
    fun `hiding a locked app does nothing`() = runTest {
        val lock = controller()
        lock.hideNow()
        assertEquals(LockState.Locked, lock.state.value)
        assertFalse(storage.veiled)
        assertFalse(lock.contentMayShow())
    }

    private companion object {
        /** How long the race test lets the panic try to get in; with the fix it never can. */
        const val RACE_WAIT_MILLIS = 200L
    }
}
