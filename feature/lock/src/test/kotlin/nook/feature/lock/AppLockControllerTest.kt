package nook.feature.lock

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.platform.Delivery
import nook.core.common.platform.DeliveryHold
import nook.core.common.platform.PICKER_TRIP_MILLIS
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.testing.FakeClock
import nook.core.testing.SchedulerClock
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
            // As StorageSession: closing clears the veil; a lock of closed storage changes nothing.
            if (open) veiled = false
            open = false
        }

        var veiled = false

        /** StorageSession.contentShown: open and not veiled. */
        val contentShown: Boolean get() = open && !veiled

        /** The lock state at each veil(true), read through [lockState] (ADR-102: veiled before Locked). */
        var lockState: (() -> LockState)? = null
        val statesAtVeil = mutableListOf<LockState>()

        override fun veil(on: Boolean) {
            if (on) lockState?.let { statesAtVeil += it() }
            veiled = on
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

    private fun TestScope.controller(delivery: DeliveryHold? = null) = AppLockController(
        storage,
        { secure },
        clock,
        TestDispatcherProvider(kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)),
        delivery,
    )

    /** Something is on its way while this is true (ADR-084). */
    private var owed = false

    private var progress = 0L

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
    fun `a picker trip counts as being in Nook, once, and only within its bound`() = runTest {
        // ADR-077: the delay is Immediately by default; choosing a film must not lock storage on the way.
        val lock = controller()
        lock.unlockNow()
        lock.opening()
        lock.processStopped()
        runCurrent()
        assertEquals(LockState.Unlocked, lock.state.value)
        assertTrue(storage.open)
        clock.advanceMillis(20_000)
        advanceTimeBy(20_000)
        lock.processStarted()
        lock.returned()
        runCurrent()
        assertEquals("back within the trip", LockState.Unlocked, lock.state.value)
        // The trip was used: the next departure locks at once again.
        lock.processStopped()
        runCurrent()
        assertEquals(LockState.Locked, lock.state.value)
        assertFalse(storage.open)
    }

    @Test
    fun `a picker trip that outlasts its bound locks`() = runTest {
        val lock = controller()
        lock.unlockNow()
        lock.opening()
        lock.processStopped()
        runCurrent()
        clock.advanceMillis(PICKER_TRIP_MILLIS)
        advanceTimeBy(PICKER_TRIP_MILLIS + 1)
        runCurrent()
        assertEquals(LockState.Locked, lock.state.value)
        assertFalse(storage.open)
    }

    @Test
    fun `a late return from a long picker trip shows nothing`() = runTest {
        val lock = controller()
        lock.unlockNow()
        lock.opening()
        lock.processStopped()
        runCurrent()
        // The timer has not run yet (deep sleep), but the return is checked against the boot clock.
        clock.advanceMillis(PICKER_TRIP_MILLIS + 1)
        lock.processStarted()
        assertEquals(LockState.Locked, lock.state.value)
        runCurrent()
        assertFalse("the keys were zeroed", storage.open)
    }

    @Test
    fun `the screen turning off ends a picker trip`() = runTest {
        // Security review M-1: the timer does not count while the phone sleeps, so a dark screen ends the trip.
        val lock = controller()
        lock.unlockNow()
        lock.opening()
        lock.processStopped()
        runCurrent()
        assertEquals(LockState.Unlocked, lock.state.value)
        lock.screenOff()
        runCurrent()
        assertEquals(LockState.Locked, lock.state.value)
        assertFalse(storage.open)
    }

    @Test
    fun `the screen turning off before Nook is reported gone still ends the trip`() = runTest {
        // The process stop arrives about 0.7 s after the last activity stops; the screen can go dark first.
        val lock = controller()
        lock.unlockNow()
        lock.opening()
        lock.screenOff()
        runCurrent()
        lock.processStopped()
        runCurrent()
        assertEquals(LockState.Locked, lock.state.value)
        assertFalse(storage.open)
    }

    @Test
    fun `the screen turning off during a trip leaves a timed delay counting from departure`() = runTest {
        storage.delay = LockDelay.ThirtySeconds.storageValue
        val lock = controller()
        lock.unlockNow()
        lock.opening()
        lock.processStopped()
        runCurrent()
        clock.advanceMillis(10_000)
        advanceTimeBy(10_000)
        lock.screenOff()
        runCurrent()
        assertEquals(LockState.Unlocked, lock.state.value)
        clock.advanceMillis(20_000)
        advanceTimeBy(20_001)
        assertEquals("thirty seconds after leaving, not after the screen went dark", LockState.Locked, lock.state.value)
        assertFalse(storage.open)
    }

    @Test
    fun `an announcement is bounded from when it was made, not from departure`() = runTest {
        val lock = controller()
        lock.unlockNow()
        lock.opening()
        clock.advanceMillis(PICKER_TRIP_MILLIS + 1)
        advanceTimeBy(PICKER_TRIP_MILLIS + 1)
        lock.processStopped()
        runCurrent()
        assertEquals(LockState.Locked, lock.state.value)
        assertFalse(storage.open)
    }

    @Test
    fun `a lock clears an announcement that never left`() = runTest {
        // Security review L1: a picker that failed to launch, then Lock now, then an unlock: no trip is left over.
        val lock = controller()
        lock.unlockNow()
        lock.opening()
        lock.lockNow()
        lock.unlockNow()
        lock.processStopped()
        runCurrent()
        assertEquals(LockState.Locked, lock.state.value)
    }

    @Test
    fun `a picker trip announced while locked changes nothing`() = runTest {
        val lock = controller()
        lock.opening()
        lock.unlockNow()
        lock.processStopped()
        runCurrent()
        assertEquals(LockState.Locked, lock.state.value)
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
    fun `a lost prompt returns to Locked and its late result opens nothing`() = runTest {
        val lock = controller()
        assertTrue(lock.beginAuthentication())
        lock.promptLost()
        assertEquals(LockState.Locked, lock.state.value)
        lock.onAuthenticationResult(AuthenticationResult.Success)
        assertEquals("a result after the reset is ignored", LockState.Locked, lock.state.value)
        assertFalse(storage.open)
        assertTrue("Unlock works again", lock.beginAuthentication())
        lock.onAuthenticationResult(AuthenticationResult.Success)
        assertEquals(LockState.Unlocked, lock.state.value)
        lock.promptLost()
        assertEquals("only Authenticating is reset", LockState.Unlocked, lock.state.value)
    }

    @Test
    fun `leaving with something on its way hides content at once and closes storage when delivery settles`() =
        runTest {
            val hold = hold()
            val lock = controller(hold)
            lock.unlockNow()
            owed = true
            lock.processStopped()
            runCurrent()
            hold.promoted()
            assertEquals("content leaves the screen at once", LockState.Locked, lock.state.value)
            assertTrue("content flows go empty (INTIMATE_MEDIA_PROTECTION row 7)", storage.veiled)
            assertTrue("storage stays open for the delivery", storage.open)
            advanceTimeBy(30_000)
            assertTrue(storage.open)
            owed = false
            advanceTimeBy(DeliveryHold.SETTLE_MILLIS + DeliveryHold.PROBE_MILLIS * 2)
            runCurrent()
            assertFalse("closed once nothing is owed", storage.open)
            assertFalse(hold.holding.value)
        }

    @Test
    fun `the hold never keeps storage open beyond the grace`() = runTest {
        val hold = hold()
        val lock = controller(hold)
        lock.unlockNow()
        owed = true
        lock.processStopped()
        runCurrent()
        hold.promoted()
        advanceTimeBy(DeliveryHold.GRACE_MILLIS - DeliveryHold.PROBE_MILLIS)
        assertTrue(storage.open)
        advanceTimeBy(DeliveryHold.PROBE_MILLIS * 2)
        runCurrent()
        assertFalse(storage.open)
    }

    @Test
    fun `a hold the keep-alive service never confirms closes storage`() = runTest {
        val hold = hold()
        val lock = controller(hold)
        lock.unlockNow()
        owed = true
        lock.processStopped()
        advanceTimeBy(DeliveryHold.PROMOTE_MILLIS + DeliveryHold.PROBE_MILLIS * 2)
        runCurrent()
        assertFalse("fails closed (security review H2)", storage.open)
    }

    @Test
    fun `leaving with nothing owed closes storage within the first probe`() = runTest {
        val lock = controller(hold())
        lock.unlockNow()
        lock.processStopped()
        runCurrent()
        assertEquals(LockState.Locked, lock.state.value)
        assertFalse(storage.open)
    }

    @Test
    fun `lock now and returning end a hold at once`() = runTest {
        val hold = hold()
        val lock = controller(hold)
        lock.unlockNow()
        owed = true
        lock.processStopped()
        runCurrent()
        hold.promoted()
        assertTrue(storage.open)
        lock.lockNow()
        assertFalse("an explicit lock never waits for delivery", storage.open)
        assertFalse(hold.holding.value)

        lock.unlockNow()
        assertFalse("unlocking shows content again", storage.veiled)
        lock.processStopped()
        runCurrent()
        hold.promoted()
        assertTrue(storage.open)
        lock.processStarted()
        runCurrent()
        assertEquals("returning meets the lock as before", LockState.Locked, lock.state.value)
        assertFalse(storage.open)
    }

    @Test
    fun `no hold starts while locked`() = runTest {
        val hold = hold()
        val lock = controller(hold)
        owed = true
        lock.processStopped()
        hold.left() // Even asked directly: storage is closed.
        runCurrent()
        assertFalse(hold.holding.value)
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

    @Test
    fun `leaving locks at once only with the Immediately delay`() = runTest {
        val immediate = controller()
        immediate.unlockNow()
        assertTrue("the default delay: picture in picture is refused", immediate.locksOnLeave)
        storage.delay = LockDelay.ThirtySeconds.storageValue
        val timed = controller()
        timed.unlockNow()
        assertFalse(timed.locksOnLeave)
    }

    @Test
    fun `picture in picture starts the lock delay and the lock fires inside it`() = runTest {
        // ADR-097: the small window counts as having left Nook.
        storage.delay = LockDelay.ThirtySeconds.storageValue
        val lock = controller()
        lock.unlockNow()
        lock.pictureInPicture(entered = true)
        runCurrent()
        clock.advanceMillis(29_000)
        advanceTimeBy(29_000)
        assertEquals(LockState.Unlocked, lock.state.value)
        clock.advanceMillis(1_000)
        advanceTimeBy(1_001)
        assertEquals("the delay passed in the window", LockState.Locked, lock.state.value)
        assertFalse(storage.open)
    }

    @Test
    fun `closing the window never extends the delay that entering started`() = runTest {
        storage.delay = LockDelay.ThirtySeconds.storageValue
        val lock = controller()
        lock.unlockNow()
        lock.pictureInPicture(entered = true)
        runCurrent()
        clock.advanceMillis(20_000)
        advanceTimeBy(20_000)
        // The window is closed: ON_STOP follows, 20 s into the delay.
        lock.processStopped()
        runCurrent()
        clock.advanceMillis(10_000)
        advanceTimeBy(10_001)
        assertEquals("30 s after entering, not after closing", LockState.Locked, lock.state.value)
        assertFalse(storage.open)
    }

    @Test
    fun `a late timer behind a window that closed still locks on return`() = runTest {
        storage.delay = LockDelay.ThirtySeconds.storageValue
        val lock = controller()
        lock.unlockNow()
        lock.pictureInPicture(entered = true)
        runCurrent()
        clock.advanceMillis(25_000)
        lock.processStopped()
        runCurrent()
        // Deep sleep: the boot clock passed the delay counted from entering; the timer has not fired.
        clock.advanceMillis(6_000)
        lock.processStarted()
        assertEquals("hidden synchronously", LockState.Locked, lock.state.value)
    }

    @Test
    fun `expanding the window is a return checked on the boot clock`() = runTest {
        storage.delay = LockDelay.ThirtySeconds.storageValue
        val lock = controller()
        lock.unlockNow()
        lock.pictureInPicture(entered = true)
        runCurrent()
        clock.advanceMillis(10_000)
        advanceTimeBy(10_000)
        lock.pictureInPicture(entered = false)
        lock.processStarted() // The activity resumed full screen.
        runCurrent()
        assertEquals("back within the delay", LockState.Unlocked, lock.state.value)
        // The timer was cancelled: staying in front never locks.
        clock.advanceMillis(60_000)
        advanceTimeBy(60_000)
        assertEquals(LockState.Unlocked, lock.state.value)
        // Entering again starts a fresh delay; expanding after it (a late timer) hides content at once.
        lock.pictureInPicture(entered = true)
        runCurrent()
        clock.advanceMillis(31_000)
        lock.pictureInPicture(entered = false)
        lock.processStarted()
        assertEquals(LockState.Locked, lock.state.value)
        runCurrent()
        assertFalse(storage.open)
    }

    @Test
    fun `the screen going off and on in the window neither restarts nor cancels the delay`() = runTest {
        storage.delay = LockDelay.ThirtySeconds.storageValue
        val lock = controller()
        lock.unlockNow()
        lock.pictureInPicture(entered = true)
        runCurrent()
        clock.advanceMillis(10_000)
        advanceTimeBy(10_000)
        // Screen off: the process stops; screen on: the window shows again and the process starts.
        lock.processStopped()
        runCurrent()
        clock.advanceMillis(5_000)
        advanceTimeBy(5_000)
        lock.processStarted()
        runCurrent()
        assertEquals(LockState.Unlocked, lock.state.value)
        clock.advanceMillis(15_000)
        advanceTimeBy(15_001)
        assertEquals("30 s after the window opened", LockState.Locked, lock.state.value)
        assertFalse(storage.open)
    }

    @Test
    fun `a delay that passed while the screen was off locks when the window shows again`() = runTest {
        storage.delay = LockDelay.ThirtySeconds.storageValue
        val lock = controller()
        lock.unlockNow()
        lock.pictureInPicture(entered = true)
        runCurrent()
        lock.processStopped()
        runCurrent()
        // Deep sleep: the boot clock moved on, the coroutine timer has not fired.
        clock.advanceMillis(40_000)
        lock.processStarted()
        assertEquals("hidden synchronously", LockState.Locked, lock.state.value)
        runCurrent()
        assertFalse(storage.open)
    }

    @Test
    fun `a window that ended is followed by ordinary returns`() = runTest {
        storage.delay = LockDelay.ThirtySeconds.storageValue
        val lock = controller()
        lock.unlockNow()
        lock.pictureInPicture(entered = true)
        runCurrent()
        // Closed (the call ended): ON_STOP follows, then the person opens Nook again within the delay.
        lock.pictureInPicture(entered = false)
        lock.processStopped()
        runCurrent()
        clock.advanceMillis(10_000)
        advanceTimeBy(10_000)
        lock.processStarted()
        runCurrent()
        assertEquals(LockState.Unlocked, lock.state.value)
        // A real return cancelled the timer: staying in Nook never locks under the person.
        clock.advanceMillis(60_000)
        advanceTimeBy(60_000)
        assertEquals(LockState.Unlocked, lock.state.value)
    }

    @Test
    fun `removing the screen lock while in the window locks and refuses`() = runTest {
        // Security review L1: a start in the window is not a return, but device security is still checked.
        storage.delay = LockDelay.ThirtySeconds.storageValue
        val lock = controller()
        lock.unlockNow()
        lock.pictureInPicture(entered = true)
        runCurrent()
        lock.processStopped()
        runCurrent()
        secure = false
        lock.processStarted() // Still in the window: the screen came back on well within the delay.
        runCurrent()
        assertEquals(LockState.DeviceNotSecure, lock.state.value)
        assertFalse(storage.open)
        // No timer is left behind to lock again later.
        clock.advanceMillis(60_000)
        advanceTimeBy(60_000)
        assertEquals(LockState.DeviceNotSecure, lock.state.value)
    }

    @Test
    fun `a window ended by the destroyed activity leaves the next start a full return`() = runTest {
        // Security review L1: the activity is destroyed in the window with no mode-change callback; the host ends the
        // window for the lock, so the next start clears the panic's prompt hold, ends a delivery hold and re-checks.
        storage.delay = LockDelay.ThirtySeconds.storageValue
        val hold = hold()
        val lock = controller(hold)
        lock.unlockNow()
        lock.pictureInPicture(entered = true)
        runCurrent()
        lock.hideNow() // A panic from the window.
        lock.lockInOrder()
        runCurrent()
        assertTrue(lock.promptHeld.value)
        lock.pictureInPicture(entered = false) // PipHost ON_DESTROY, not a configuration change.
        lock.processStopped()
        runCurrent()
        secure = false
        lock.processStarted()
        runCurrent()
        assertFalse("a return: the lock screen may offer the prompt again", lock.promptHeld.value)
        assertEquals("a return re-checks device security", LockState.DeviceNotSecure, lock.state.value)
        assertFalse(hold.holding.value)
        assertFalse(storage.open)
    }

    @Test
    fun `picture in picture with the Immediately delay locks at once`() = runTest {
        // Defence in depth: the policy refuses this, and the lock fails closed if it happened anyway.
        val lock = controller()
        lock.unlockNow()
        lock.pictureInPicture(entered = true)
        runCurrent()
        assertEquals(LockState.Locked, lock.state.value)
        assertFalse(storage.open)
    }

    @Test
    fun `picture in picture starts no delivery hold`() = runTest {
        storage.delay = LockDelay.ThirtySeconds.storageValue
        val hold = hold()
        val lock = controller(hold)
        lock.unlockNow()
        owed = true
        lock.pictureInPicture(entered = true)
        runCurrent()
        assertFalse("the process is still in front", hold.holding.value)
    }

    @Test
    fun `stored lock delay parsing is total and defaults to the most private choice`() {
        assertEquals(LockDelay.Immediately, LockDelay.parse(null))
        assertEquals(LockDelay.Immediately, LockDelay.parse("-1"))
        assertEquals(LockDelay.Immediately, LockDelay.parse("garbage"))
        LockDelay.entries.forEach { assertEquals(it, LockDelay.parse(it.storageValue)) }
    }
}
