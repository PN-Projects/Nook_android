package nook.feature.lock

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.common.result.Outcome
import nook.core.testing.FakeClock
import nook.core.testing.TestDispatcherProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The bounded "before storage closes" hooks (ADR-109 item 5): they run after content is hidden and while storage is
 * still open, and the lock closes storage within [AppLockController.BEFORE_CLOSE_MILLIS] whatever they do: finish,
 * throw or hang (the lock always wins).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppLockBeforeCloseTest {
    private class FakeStorage : LockableStorage {
        var open = false
        var veiled = false
        var locks = 0

        override suspend fun unlock(): Outcome<Unit> {
            open = true
            return Outcome.Unit
        }

        override suspend fun lock() {
            locks++
            if (open) veiled = false
            open = false
        }

        override fun veil(on: Boolean) {
            veiled = on
        }

        override suspend fun afterFirstUnlock() = Unit

        override suspend fun afterUnlock() = Unit

        override suspend fun storedLockDelay(): String? = null
    }

    private val storage = FakeStorage()

    private fun TestScope.controller(hooks: List<BeforeStorageCloses>) = AppLockController(
        storage,
        { true },
        FakeClock(),
        TestDispatcherProvider(StandardTestDispatcher(testScheduler)),
        delivery = null,
        beforeClose = { hooks },
    )

    private suspend fun AppLockController.unlockNow() {
        assertTrue(beginAuthentication())
        onAuthenticationResult(AuthenticationResult.Success)
        assertEquals(LockState.Unlocked, state.value)
    }

    @Test
    fun `a hook runs after content is hidden and before storage closes`() = runTest {
        val seen = mutableListOf<String>()
        val lock = controller(
            listOf(
                BeforeStorageCloses {
                    seen += "open=${storage.open} veiled=${storage.veiled} state=${lockStateOf()}"
                    delay(SHORT_WORK)
                    seen += "still open=${storage.open}"
                },
            ),
        )
        state = { lock.state.value }
        lock.unlockNow()
        lock.lockNow()
        assertEquals(listOf("open=true veiled=true state=Locked", "still open=true"), seen)
        assertFalse(storage.open)
        assertEquals(1, storage.locks)
    }

    @Test
    fun `the lock completes within the bound when a hook hangs`() = runTest {
        var finished = false
        val lock = controller(
            listOf(
                BeforeStorageCloses { awaitCancellation() },
                BeforeStorageCloses { finished = true },
            ),
        )
        lock.unlockNow()
        val start = testScheduler.currentTime
        lock.lockNow()
        val took = testScheduler.currentTime - start
        assertTrue("took $took ms", took <= AppLockController.BEFORE_CLOSE_MILLIS)
        assertFalse(storage.open)
        assertEquals(LockState.Locked, lock.state.value)
        // The other hook still ran: one hanging hook does not starve the rest.
        assertTrue(finished)
    }

    @Test
    fun `an Error while the hooks load still closes storage`() = runTest {
        val lock = AppLockController(
            storage,
            { true },
            FakeClock(),
            TestDispatcherProvider(StandardTestDispatcher(testScheduler)),
            delivery = null,
            beforeClose = { throw ExceptionInInitializerError("hook graph failed") },
        )
        lock.unlockNow()
        lock.lockNow()
        assertFalse(storage.open)
        assertEquals(1, storage.locks)
        assertEquals(LockState.Locked, lock.state.value)
    }

    @Test
    fun `a hook that throws an Error never stops the lock`() = runTest {
        val lock = controller(listOf(BeforeStorageCloses { throw AssertionError("hook error") }))
        lock.unlockNow()
        lock.lockNow()
        assertFalse(storage.open)
        assertEquals(LockState.Locked, lock.state.value)
    }

    @Test
    fun `a failing hook never stops the lock`() = runTest {
        val lock = controller(listOf(BeforeStorageCloses { error("hook failed") }))
        lock.unlockNow()
        lock.lockNow()
        assertFalse(storage.open)
        assertEquals(LockState.Locked, lock.state.value)
    }

    @Test
    fun `the panic's second half runs the hooks too and closes storage within the bound`() = runTest {
        var ran = false
        val lock = controller(
            listOf(
                BeforeStorageCloses {
                    ran = true
                    awaitCancellation()
                },
            ),
        )
        lock.unlockNow()
        lock.hideNow()
        val start = testScheduler.currentTime
        lock.lockInOrder().join()
        assertTrue(testScheduler.currentTime - start <= AppLockController.BEFORE_CLOSE_MILLIS)
        assertTrue(ran)
        assertFalse(storage.open)
    }

    @Test
    fun `with no hook the lock does not wait at all`() = runTest {
        val lock = controller(emptyList())
        lock.unlockNow()
        val start = testScheduler.currentTime
        lock.lockNow()
        assertEquals(start, testScheduler.currentTime)
        assertFalse(storage.open)
    }

    private var state: (() -> LockState)? = null

    private fun lockStateOf(): LockState? = state?.invoke()

    private companion object {
        const val SHORT_WORK = 50L
    }
}
