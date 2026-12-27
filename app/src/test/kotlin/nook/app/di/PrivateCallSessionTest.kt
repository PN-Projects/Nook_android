package nook.app.di

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.feature.call.mode.CallMode
import nook.feature.call.mode.CallModeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Security review (ADR-121 amendment 1, item 5): an Intimacy call is Private or it is hung up (fail closed), and
 * "lights low" changes the person's settings only once the call is active, so a call that never connects leaves them
 * untouched.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PrivateCallSessionTest {
    private val inCall = MutableStateFlow(false)
    private val mode = MutableStateFlow<CallModeState>(CallModeState.Armed(CallMode.Private, 0))
    private var activeCalls = 0
    private var hangUps = 0

    @Test
    fun aCallThatNeverConnectsChangesNothingAndEnds() = runTest {
        val session = launch { follow() }
        runCurrent()
        // The arm is dropped (refused, hung up before answering, or past its window): never active.
        mode.value = CallModeState.Idle
        runCurrent()
        assertTrue(session.isCompleted)
        assertEquals("lights low never touched the settings", 0, activeCalls)
        assertEquals(0, hangUps)
    }

    @Test
    fun aPrivateCallRunsToItsEndUntouched() = runTest {
        val session = launch { follow() }
        inCall.value = true
        runCurrent()
        mode.value = CallModeState.Running(CallMode.Private)
        runCurrent()
        assertEquals(1, activeCalls)
        assertFalse(session.isCompleted)
        inCall.value = false
        mode.value = CallModeState.Idle
        runCurrent()
        assertTrue(session.isCompleted)
        assertEquals(0, hangUps)
    }

    @Test
    fun aCallThatDidNotBecomePrivateIsHungUp() = runTest {
        // MakePrivate was ignored (a Sleep call, or CallModes had not seen the call yet).
        for (state in listOf(CallModeState.Running(CallMode.Sleep), CallModeState.Running(CallMode.Standard))) {
            hangUps = 0
            inCall.value = true
            mode.value = state
            val session = launch { follow() }
            runCurrent()
            assertEquals(1, hangUps)
            assertTrue(session.isCompleted)
        }
        // Active with no mode at all (Idle) is not Private either.
        hangUps = 0
        mode.value = CallModeState.Idle
        launch { follow() }
        runCurrent()
        assertEquals(1, hangUps)
    }

    @Test
    fun aCallThatStopsBeingPrivateMidwayIsHungUp() = runTest {
        inCall.value = true
        mode.value = CallModeState.Running(CallMode.Private)
        val session = launch { follow() }
        runCurrent()
        assertEquals(0, hangUps)
        mode.value = CallModeState.Running(CallMode.Standard)
        runCurrent()
        assertEquals(1, hangUps)
        assertTrue(session.isCompleted)
    }

    @Test
    fun aStandardCallThePrivateChoiceMissedIsWatchedAndHungUpOnceActive() = runTest {
        // Re-review L3: the choice was ignored (another call ran), so the call is Standard and not active yet.
        mode.value = CallModeState.Running(CallMode.Standard)
        val session = launch { follow() }
        runCurrent()
        assertFalse("not active yet: still watched, never given up", session.isCompleted)
        assertEquals(0, hangUps)
        inCall.value = true
        runCurrent()
        assertEquals(1, hangUps)
        assertEquals("never treated as an Intimacy call", 0, activeCalls)
        assertTrue(session.isCompleted)
    }

    @Test
    fun aStandardCallThatEndsBeforeActiveEndsTheSessionQuietly() = runTest {
        mode.value = CallModeState.Armed(CallMode.Standard, 0)
        val session = launch { follow() }
        runCurrent()
        assertFalse(session.isCompleted)
        mode.value = CallModeState.Idle
        runCurrent()
        assertTrue(session.isCompleted)
        assertEquals(0, hangUps + activeCalls)
    }

    @Test
    fun aPlacingNotArmedPrivateIsRefused() {
        // What the bridge checks right after placing: anything but Private means the choice was ignored.
        assertTrue(PrivateCallSession.placedPrivately(CallModeState.Armed(CallMode.Private, 0)))
        assertTrue(PrivateCallSession.placedPrivately(CallModeState.Running(CallMode.Private)))
        assertFalse(PrivateCallSession.placedPrivately(CallModeState.Running(CallMode.Standard)))
        assertFalse(PrivateCallSession.placedPrivately(CallModeState.Running(CallMode.Sleep)))
        assertFalse(PrivateCallSession.placedPrivately(CallModeState.Armed(CallMode.Standard, 0)))
        assertFalse(PrivateCallSession.placedPrivately(CallModeState.Idle))
    }

    @Test
    fun onlyArmedOrRunningPrivateCounts() {
        assertTrue(PrivateCallSession.isPrivate(CallModeState.Armed(CallMode.Private, 0)))
        assertTrue(PrivateCallSession.isPrivate(CallModeState.Running(CallMode.Private)))
        assertFalse(PrivateCallSession.isPrivate(CallModeState.Idle))
        assertFalse(PrivateCallSession.isPrivate(CallModeState.Armed(CallMode.Standard, 0)))
        assertFalse(PrivateCallSession.isPrivate(CallModeState.Running(CallMode.Sleep)))
    }

    private suspend fun follow() = PrivateCallSession.follow(
        inCall,
        mode,
        onActive = { activeCalls++ },
        hangUp = { hangUps++ },
    )
}
