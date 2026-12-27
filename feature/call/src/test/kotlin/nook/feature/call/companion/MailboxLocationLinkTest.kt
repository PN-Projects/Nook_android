package nook.feature.call.companion

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.common.result.Outcome
import nook.core.crypto.SecretBytes
import nook.core.protocol.location.LocationCodec
import nook.core.protocol.location.LocationId
import nook.core.protocol.location.LocationMessage
import nook.core.protocol.location.StopReason
import nook.core.protocol.mailbox.MailboxMessage
import nook.core.rtc.RetainedClear
import nook.core.signaling.BrokerFanout
import nook.core.signaling.mailbox.MAX_OWED_RETAINED
import nook.core.signaling.mailbox.Mailbox
import nook.core.signaling.mailbox.MailboxVault
import nook.core.testing.FakeClock
import nook.core.testing.InMemorySignalingHub
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The mailbox's location link (ADR-117, security review): a Location message the Companion Link opened before the
 * location engine collects (a process started by the link, with no screen yet) waits for it, because the ratchet has
 * already committed it and a broker's retained copy would be refused as a replay. Bounded, latest wins.
 */
class MailboxLocationLinkTest {
    private class EmptyVault : MailboxVault {
        override suspend fun load(): Outcome<SecretBytes?> = Outcome.Success(null)

        override suspend fun save(record: SecretBytes): Outcome<Unit> = Outcome.Unit

        override suspend fun wipe(): Outcome<Unit> = Outcome.Unit
    }

    private fun TestScope.link(): MailboxLocationLink {
        val clock = FakeClock()
        val hub = InMemorySignalingHub(backgroundScope)
        val fanout = BrokerFanout(listOf(hub.broker("broker")), clock, SeededRandomSource(1))
        val mailbox = Mailbox(
            EmptyVault(),
            EmptyVault(),
            MutableStateFlow(false),
            fanout,
            clock,
            SeededRandomSource(2),
            backgroundScope,
        )
        return MailboxLocationLink(mailbox)
    }

    /** Security re-review N2: the mailbox and the location ledger bound owed clears by the same number. */
    @Test
    fun theMailboxAndTheLedgerKeepTheSameNumberOfOwedClears() {
        assertEquals(MAX_OWED_RETAINED, RetainedClear.MAX_OWED)
    }

    /** The owed clears cross the link unchanged, broker list fingerprint included (security re-review M1, N3). */
    @Test
    fun owedClearsCrossTheLinkWithTheirBrokerList() = runTest {
        val link = link()
        val topic = "a".repeat(32)
        link.oweClears(listOf(RetainedClear(topic, setOf("broker"), 60_000, lenient = false, brokerSet = "other")))
        val back = link.owedClears().single()
        assertEquals(topic, back.topic)
        assertEquals("another list: every configured broker owes it", setOf("broker"), back.brokers)
        assertTrue(back.leftMillis in 1..60_000L)
        assertTrue("the current list's fingerprint", back.brokerSet.length == 32 && back.brokerSet != "other")
    }

    private fun stop(sentAt: Long): MailboxMessage.Location {
        val stop = LocationMessage.Stop(LocationId.of(ByteArray(LocationId.SIZE) { 7 })!!, StopReason.Stopped)
        return MailboxMessage.Location(sentAt, (LocationCodec.encode(stop) as Outcome.Success).value)
    }

    @Test
    fun `a location that arrives before the engine collects waits for it`() = runTest {
        val link = link()
        val message = stop(sentAt = 1_000L)
        val expected = message.payload.copyOf()
        link.offer(message)
        assertTrue("the opened message is zeroed once copied", message.payload.all { it == 0.toByte() })
        // The location engine starts only now (its screen or service was created later).
        val got = link.inbound.first()
        assertEquals(1_000L, got.sentAtMillis)
        assertArrayEquals(expected, got.payload)
    }

    @Test
    fun `beyond its bound the oldest waiting ones are dropped and the latest kept`() = runTest {
        val link = link()
        (1L..6L).forEach { sentAt -> link.offer(stop(sentAt)) }
        val got = link.inbound.take(4).toList()
        assertEquals(listOf(3L, 4L, 5L, 6L), got.map { it.sentAtMillis })
    }
}
