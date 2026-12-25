package nook.feature.chat

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.shared.LinkSend
import nook.core.shared.SharedLink
import nook.core.shared.TogetherSyncPort
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.seconds

/**
 * Together signals ride the chat ratchet as chat type 14 behind Caps bit 26 (ADR-087): the real post-quantum
 * ratchet, both chat engines and the fake pipe, with a recording port in place of feature:together (which feature:chat
 * never imports). The port links only on a session whose partner announced the bit, and its bytes arrive intact.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TogetherOverChatTest {

    private class RecordingPort : TogetherSyncPort {
        var link: SharedLink? = null
        val received = mutableListOf<ByteArray>()

        override fun linkUp(link: SharedLink) {
            this.link = link
        }

        override fun linkDown(epoch: Int) {
            if (link?.epoch == epoch) link = null
        }

        override fun receive(epoch: Int, payload: ByteArray): Boolean {
            received += payload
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
            together = port,
        ).also { it.start() }
    }

    private fun TestScope.settle() {
        advanceTimeBy(SETTLE)
        runCurrent()
    }

    @Test
    fun `signals cross the ratchet both ways on a session that announced the bit`() = runTest {
        val pipe = FakeChatPipe().apply { features = ProtocolFeatures.TOGETHER }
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
        assertTrue(pipe.offerer.aborted.isEmpty() && pipe.responder.aborted.isEmpty())

        pipe.disconnect()
        settle()
        assertNull("unlinked when the session ends", a.port.link)
    }

    @Test
    fun `the port is never linked to a partner without the bit`() = runTest {
        val pipe = FakeChatPipe().apply { features = ProtocolFeatures.SHARED_SYNC }
        val a = Phone(this, pipe.offerer, 1)
        val b = Phone(this, pipe.responder, 2)
        pipe.connect()
        settle()
        assertNull(a.port.link)
        assertNull(b.port.link)
    }

    private companion object {
        val SETTLE = 60.seconds
        val PULSE = byteArrayOf(1, 2, 3)
        val ACK = byteArrayOf(4, 1)
    }
}
