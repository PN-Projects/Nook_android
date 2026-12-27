package nook.feature.lock

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.platform.PICKER_TRIP_MILLIS
import nook.core.common.result.Outcome
import nook.core.testing.FakeClock
import nook.core.testing.TestDispatcherProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADR-114 (security review): when Nook leaves, the lock publishes on the boot clock when content must stop showing,
 * so a surface outside Nook (the home screen widget) never depends on the lock's coroutine timer, which deep sleep
 * and a frozen or killed process stop. A return and an unlock clear it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppLockBoundTest {
    private class Storage : LockableStorage {
        var open = false
        var shownUntil: Long? = null
        val delay: String = LockDelay.ThirtySeconds.storageValue

        override suspend fun unlock(): Outcome<Unit> {
            open = true
            return Outcome.Unit
        }

        override suspend fun lock() {
            open = false
        }

        override fun veil(on: Boolean) = Unit

        override fun showUntil(bootElapsedMillis: Long?) {
            shownUntil = bootElapsedMillis
        }

        override suspend fun afterFirstUnlock() = Unit

        override suspend fun afterUnlock() = Unit

        override suspend fun storedLockDelay(): String = delay
    }

    private val storage = Storage()
    private val clock = FakeClock()

    private fun TestScope.controller() = AppLockController(
        storage,
        { true },
        clock,
        TestDispatcherProvider(kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)),
        null,
    )

    private suspend fun AppLockController.unlockNow() {
        assertTrue(beginAuthentication())
        onAuthenticationResult(AuthenticationResult.Success)
    }

    @Test
    fun `leaving publishes when content must stop showing, on the boot clock, and a return clears it`() = runTest {
        // ADR-114: a surface outside Nook (the widget) cannot rely on the coroutine timer, which deep sleep and a
        // frozen process stop; it reads this bound instead.
        val lock = controller()
        lock.unlockNow()
        assertEquals("in front: no bound", null, storage.shownUntil)
        clock.advanceMillis(5_000)
        val left = clock.bootElapsedMillis()
        lock.processStopped()
        runCurrent()
        assertEquals("the departure plus the chosen delay", left + 30_000, storage.shownUntil)
        clock.advanceMillis(10_000)
        lock.processStarted()
        runCurrent()
        assertEquals("back in Nook", null, storage.shownUntil)
        // A picker trip extends the bound to the trip's end, never further.
        lock.opening()
        val trip = clock.bootElapsedMillis()
        lock.processStopped()
        runCurrent()
        assertEquals(trip + PICKER_TRIP_MILLIS, storage.shownUntil)
        // The screen going off ends the trip: the bound falls back to the chosen delay from departure.
        lock.screenOff()
        runCurrent()
        assertEquals(trip + 30_000, storage.shownUntil)
    }
}
