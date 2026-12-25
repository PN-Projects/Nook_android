package nook.feature.lock

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.platform.Delivery
import nook.core.common.platform.DeliveryHold
import nook.core.common.result.Outcome
import nook.core.testing.FakeClock
import nook.core.testing.SchedulerClock
import nook.core.testing.TestDispatcherProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * ADR-102 (security review L-3): storage is veiled, so contentShown is false, before Locked is published on every
 * lock path; veiling twice is harmless and an unlock shows content again. Split from AppLockControllerTest, which
 * detekt's LargeClass limits.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AppLockVeilTest {
    private class FakeStorage : LockableStorage {
        var open = false
        var delay: String? = null
        var veiled = false

        /** StorageSession.contentShown: open and not veiled. */
        val contentShown: Boolean get() = open && !veiled

        /** The lock state at each veil(true), read through [lockState] (ADR-102: veiled before Locked). */
        var lockState: (() -> LockState)? = null
        val statesAtVeil = mutableListOf<LockState>()

        override suspend fun unlock(): Outcome<Unit> {
            open = true
            return Outcome.Unit
        }

        override suspend fun lock() {
            // As StorageSession: closing clears the veil; a lock of closed storage changes nothing.
            if (open) veiled = false
            open = false
        }

        override fun veil(on: Boolean) {
            if (on) lockState?.let { statesAtVeil += it() }
            veiled = on
        }

        override suspend fun afterFirstUnlock() = Unit

        override suspend fun afterUnlock() = Unit

        override suspend fun storedLockDelay(): String? = delay
    }

    private val storage = FakeStorage()
    private val clock = FakeClock()

    /** Something is on its way while this is true (ADR-084). */
    private var owed = false

    private var progress = 0L

    private fun TestScope.controller(delivery: DeliveryHold? = null) = AppLockController(
        storage,
        { true },
        clock,
        TestDispatcherProvider(StandardTestDispatcher(testScheduler)),
        delivery,
    )

    // The hold measures the scheduler's time; the lock's own delay uses the manual clock above.
    private fun TestScope.hold() = DeliveryHold(
        probe = { Delivery(owed, progress++) },
        clock = SchedulerClock(testScheduler),
        scope = backgroundScope,
        unlocked = { storage.open },
    )

    private suspend fun AppLockController.unlockNow() {
        assertTrue(beginAuthentication())
        onAuthenticationResult(AuthenticationResult.Success)
    }

    /**
     * What anything following the lock state sees at the moment Locked is published: an unconfined collector runs
     * inside the publishing call, as close as a JVM test gets to the UI reacting (ADR-102, security review L-3).
     */
    private fun TestScope.contentShownWhenLocked(lock: AppLockController): List<Boolean> {
        storage.lockState = { lock.state.value }
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            lock.state.collect { if (it == LockState.Locked) seen += storage.contentShown }
        }
        return seen
    }

    @Test
    fun `content is veiled before Locked is published, on every lock path`() = runTest {
        // Security review L-3: a capture reported while protected views go away must never find content still shown.
        storage.delay = LockDelay.ThirtySeconds.storageValue
        val hold = hold()
        val lock = controller(hold)
        lock.unlockNow()
        // Observed from Unlocked on: the process starts Locked, which says nothing about a lock's order.
        val seen = contentShownWhenLocked(lock)
        assertTrue(storage.contentShown)
        lock.lockNow()
        assertEquals("explicit lock", listOf(false), seen)
        assertEquals("veiled while still Unlocked", LockState.Unlocked, storage.statesAtVeil.first())
        assertFalse(storage.open)

        lock.unlockNow()
        assertTrue("unlocking lifts the veil", storage.contentShown)
        lock.processStopped()
        runCurrent()
        clock.advanceMillis(30_000)
        advanceTimeBy(30_001)
        assertEquals("the background timer", listOf(false, false), seen)

        lock.unlockNow()
        lock.processStopped()
        runCurrent()
        clock.advanceMillis(120_000)
        lock.processStarted()
        assertEquals("the synchronous check on return", listOf(false, false, false), seen)
        runCurrent()

        storage.delay = LockDelay.Immediately.storageValue
        lock.unlockNow()
        owed = true
        lock.processStopped()
        runCurrent()
        hold.promoted()
        assertEquals("a lock over a delivery hold", listOf(false, false, false, false), seen)
        assertTrue("storage stays open for the delivery", storage.open)
        lock.lockNow()

        lock.unlockNow()
        lock.hideNow()
        assertEquals("a panic", 5, seen.size)
        assertFalse(seen.any { it })
        assertTrue(
            "every first veil of a lock came while content still showed",
            storage.statesAtVeil.count { it == LockState.Unlocked } >= 5,
        )
    }

    @Test
    fun `veiling twice is harmless and unlocking shows content again`() = runTest {
        val lock = controller()
        lock.unlockNow()
        lock.hideNow()
        assertTrue(storage.veiled)
        lock.lockNow()
        assertFalse("closing storage drops the veil", storage.veiled)
        lock.lockNow()
        assertTrue("a lock of closed storage veils again, harmlessly", storage.veiled)
        assertFalse(storage.open)
        assertFalse(storage.contentShown)
        lock.unlockNow()
        assertEquals(LockState.Unlocked, lock.state.value)
        assertTrue("an unlock lifts the veil and shows content again", storage.contentShown)
        lock.lockNow()
        lock.lockNow()
        lock.unlockNow()
        assertTrue(storage.contentShown)
    }
}
