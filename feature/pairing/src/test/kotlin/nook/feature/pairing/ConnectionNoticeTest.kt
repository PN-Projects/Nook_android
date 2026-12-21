package nook.feature.pairing

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class) // Virtual-time control of kotlinx-coroutines-test.
class ConnectionNoticeTest {
    private class Inputs {
        val waiting = MutableStateFlow(false)
        val online = MutableStateFlow(true)
        val connected = MutableStateFlow(false)
        val seen = mutableListOf<ConnectionNotice>()
        val last: ConnectionNotice get() = seen.last()
    }

    private fun runNotices(block: suspend TestScope.(Inputs) -> Unit) = runTest {
        val inputs = Inputs()
        backgroundScope.launch {
            connectionNotices(inputs.waiting, inputs.online, inputs.connected, grace = 20.seconds)
                .collect { inputs.seen += it }
        }
        runCurrent()
        block(inputs)
    }

    @Test
    fun `nothing is shown while no phase waits on the network, even offline`() = runNotices { inputs ->
        inputs.online.value = false
        advanceTimeBy(60.seconds)
        runCurrent()
        assertEquals(listOf(ConnectionNotice.None), inputs.seen)
    }

    @Test
    fun `offline shows at once while waiting and clears when back online and connected`() = runNotices { inputs ->
        inputs.waiting.value = true
        inputs.online.value = false
        runCurrent()
        assertEquals(ConnectionNotice.Offline, inputs.last)
        inputs.online.value = true
        inputs.connected.value = true
        runCurrent()
        assertEquals(ConnectionNotice.None, inputs.last)
    }

    @Test
    fun `helpers unreachable shows only after the grace period without a connection`() = runNotices { inputs ->
        inputs.waiting.value = true
        advanceTimeBy(19.seconds)
        runCurrent()
        assertEquals(ConnectionNotice.None, inputs.last)
        advanceTimeBy(2.seconds)
        runCurrent()
        assertEquals(ConnectionNotice.HelpersUnreachable, inputs.last)
        // One connection clears it.
        inputs.connected.value = true
        runCurrent()
        assertEquals(ConnectionNotice.None, inputs.last)
    }

    @Test
    fun `a connection inside the grace period never shows the notice`() = runNotices { inputs ->
        inputs.waiting.value = true
        advanceTimeBy(10.seconds)
        inputs.connected.value = true
        advanceTimeBy(60.seconds)
        runCurrent()
        assertFalse(ConnectionNotice.HelpersUnreachable in inputs.seen)
    }

    @Test
    fun `the waiting phases are exactly inviting, joining and comparing`() {
        assertTrue(PairingPhase.Inviting("x", 0, partnerConnecting = false).waitsOnHelpers())
        assertTrue(PairingPhase.Joining(0).waitsOnHelpers())
        assertTrue(
            PairingPhase.Comparing(emptyList(), ownConfirmed = false, partnerConfirmed = false, 0).waitsOnHelpers()
        )
        listOf(PairingPhase.Locked, PairingPhase.Idle, PairingPhase.Verified).forEach {
            assertFalse(it.waitsOnHelpers())
        }
        assertFalse(PairingPhase.Failed(PairingFailure.WordsDidNotMatch).waitsOnHelpers())
    }
}
