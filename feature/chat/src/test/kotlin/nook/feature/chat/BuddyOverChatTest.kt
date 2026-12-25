package nook.feature.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.history.buddy.BuddySyncPort
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.shared.LinkSend
import nook.core.shared.SharedLink
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Buddy backup offers ride the chat ratchet as chat type 16 behind Caps bit 30 (ADR-104): the real post-quantum
 * ratchet, both chat engines and the fake pipe, with a recording port in place of the buddy engine. The port is strict:
 * it links only on a session whose partner announced bit 30, so an older partner never receives type 16.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class BuddyOverChatTest {

    private class RecordingPort : BuddySyncPort {
        var link: SharedLink? = null
        val received = mutableListOf<ByteArray>()

        /** The arrays chat handed over, kept by reference: chat zeroes them once received (ADR-104 L6). */
        val handed = mutableListOf<ByteArray>()

        override fun linkUp(link: SharedLink) {
            this.link = link
        }

        override fun linkDown(epoch: Int) {
            if (link?.epoch == epoch) link = null
        }

        override fun receive(epoch: Int, payload: ByteArray): Boolean {
            // The contract of the buddy port: copy what is kept, the array is zeroed when this returns.
            received += payload.copyOf()
            handed += payload
            return true
        }

        override fun resync(epoch: Int) = Unit
    }

    private class Phone(test: TestScope, end: FakeChatPipe.End, seed: Long) {
        val port = RecordingPort()
        val chat = ChatEngine(
            transport = end,
            store = MemoryChatStore(),
            pairing = { ChatPairing(byteArrayOf(1, 2, 3), 0) },
            random = SeededRandomSource(seed),
            clock = SchedulerClock(test.testScheduler),
            scope = test.backgroundScope,
            shareTypingAndRead = { true },
            buddy = port,
        ).also { it.start() }
    }

    private fun TestScope.settle() {
        advanceTimeBy(SETTLE)
        runCurrent()
    }

    @Test
    fun `type 16 crosses the ratchet both ways on a session that announced bit 30`() = runTest {
        val pipe = FakeChatPipe().apply { features = ProtocolFeatures.BUDDY }
        val a = Phone(this, pipe.offerer, 1)
        val b = Phone(this, pipe.responder, 2)
        pipe.connect()
        settle()
        val aLink = a.port.link!!
        val bLink = b.port.link!!
        var sent: LinkSend? = null
        backgroundScope.launch { sent = aLink.send(PULSE) }
        settle()
        assertEquals(LinkSend.Sent, sent)
        assertArrayEquals(PULSE, b.port.received.single())
        backgroundScope.launch { bLink.send(ACK) }
        settle()
        assertArrayEquals(ACK, a.port.received.single())
        // Chat's own copies may hold a transfer key or a return token: zeroed once the port has them; the sender's
        // array is the sender's and stays untouched.
        assertTrue((a.port.handed + b.port.handed).all { copy -> copy.all { it == 0.toByte() } })
        assertArrayEquals(byteArrayOf(4), PULSE)
        assertTrue(pipe.offerer.aborted.isEmpty() && pipe.responder.aborted.isEmpty())

        pipe.disconnect()
        settle()
        assertNull("unlinked when the session ends", a.port.link)
    }

    @Test
    fun `an older partner without bit 30 is never linked, so it never gets type 16`() = runTest {
        val pipe = FakeChatPipe().apply { features = ProtocolFeatures.SHARED_SYNC or ProtocolFeatures.TOGETHER }
        val a = Phone(this, pipe.offerer, 1)
        val b = Phone(this, pipe.responder, 2)
        pipe.connect()
        settle()
        assertNull(a.port.link)
        assertNull(b.port.link)
    }

    private companion object {
        val SETTLE = 60.seconds

        /** A Fetch and a Delete (KeeperDeleted): the port's bytes are opaque to chat. */
        val PULSE = byteArrayOf(4)

        val ACK = byteArrayOf(3, 2)
    }
}
