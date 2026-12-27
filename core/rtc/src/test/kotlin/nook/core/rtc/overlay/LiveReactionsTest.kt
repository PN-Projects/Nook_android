package nook.core.rtc.overlay

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.result.Outcome
import nook.core.protocol.overlay.OverlayCodec
import nook.core.protocol.overlay.OverlayMessage
import nook.core.protocol.overlay.ReactionKind
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.rtc.ChatLink
import nook.core.rtc.ChatSend
import nook.core.rtc.OverlayInbound
import nook.core.rtc.OverlayTransport
import nook.core.rtc.PartnerFeatures
import nook.core.testing.FakeClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-090: live reactions are sent only where they can be seen, bounded both ways, and never kept. */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveReactionsTest {
    private class FakeOverlay(features: Long = ProtocolFeatures.OVERLAY) : OverlayTransport {
        override val link = MutableStateFlow<ChatLink?>(ChatLink(EPOCH, offerer = true, partnerMinor = 1, call = true))
        override val partnerFeatures = MutableStateFlow<PartnerFeatures?>(PartnerFeatures(EPOCH, features))
        val inbound = Channel<OverlayInbound>(Channel.UNLIMITED)
        override val overlayInbound: Flow<OverlayInbound> = inbound.receiveAsFlow()
        override val overlayClosed = MutableStateFlow<Int?>(null)
        val sent = ArrayList<ByteArray>()
        var answer = ChatSend.Sent

        override suspend fun sendOverlay(epoch: Int, payload: ByteArray): ChatSend {
            if (answer == ChatSend.Sent) sent += payload.copyOf()
            return answer
        }
    }

    private val clock = FakeClock()

    private fun TestScope.live(transport: OverlayTransport): Pair<LiveReactions, List<LiveReaction>> {
        val reactions = LiveReactions(transport, clock, SeededRandomSource(), backgroundScope)
        val seen = ArrayList<LiveReaction>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { reactions.reactions.collect { seen += it } }
        return reactions to seen
    }

    private fun reaction(kind: ReactionKind, position: Int = 40): ByteArray =
        (OverlayCodec.encode(OverlayMessage.Reaction(kind, position)) as Outcome.Success).value

    private fun inbound(payload: ByteArray, epoch: Int = EPOCH) = OverlayInbound(epoch, payload, clock.monotonicNanos())

    @Test
    fun aSentReactionLeavesEncodedAndFloatsHereToo() = runTest {
        val transport = FakeOverlay()
        val (live, seen) = live(transport)
        runCurrent()
        assertTrue(live.available.value)
        assertEquals(ReactionSend.Sent, live.send(ReactionKind.Kiss))
        val decoded = (OverlayCodec.decode(transport.sent.single()) as Outcome.Success).value as OverlayMessage.Reaction
        assertEquals(ReactionKind.Kiss, decoded.kind)
        assertTrue("somewhere across the middle", decoded.position in 12..88)
        assertEquals(listOf(LiveReaction(ReactionKind.Kiss, mine = true, position = decoded.position)), seen)
    }

    @Test
    fun nothingIsTransmittedToAPartnerThatDidNotAnnounceTheOverlay() = runTest {
        val transport = FakeOverlay(features = ProtocolFeatures.WATCH)
        val (live, seen) = live(transport)
        runCurrent()
        assertFalse(live.available.value)
        assertEquals(ReactionSend.Unavailable, live.send(ReactionKind.Heart))
        transport.partnerFeatures.value = PartnerFeatures(EPOCH + 1, ProtocolFeatures.OVERLAY)
        assertEquals("bits of another session do not count", ReactionSend.Unavailable, live.send(ReactionKind.Heart))
        transport.link.value = null
        assertEquals(ReactionSend.Unavailable, live.send(ReactionKind.Heart))
        assertTrue(transport.sent.isEmpty())
        assertTrue("nothing floats that nobody can see", seen.isEmpty())
    }

    @Test
    fun theSenderBucketHoldsTapsToItsRateAndBurst() = runTest {
        val transport = FakeOverlay()
        val (live, seen) = live(transport)
        val results = (0 until 100).map { live.send(ReactionKind.Fire) }
        assertEquals(LiveReactions.SEND_BURST, results.count { it == ReactionSend.Sent })
        assertEquals(LiveReactions.SEND_BURST, transport.sent.size)
        assertEquals(ReactionSend.Throttled, results.last())
        clock.advanceMillis(1_000)
        val refilled = (0 until 100).count { live.send(ReactionKind.Fire) == ReactionSend.Sent }
        assertEquals(LiveReactions.SEND_RATE_PER_SECOND.toInt(), refilled)
        assertEquals("only what left floats here", transport.sent.size, seen.size)
        assertTrue(
            "the sender stays below the receiver's limit",
            LiveReactions.SEND_RATE_PER_SECOND < LiveReactions.RECEIVE_RATE_PER_SECOND &&
                LiveReactions.SEND_BURST <= LiveReactions.RECEIVE_BURST,
        )
    }

    @Test
    fun aBusyOrClosedSessionFloatsNothing() = runTest {
        val transport = FakeOverlay()
        val (live, seen) = live(transport)
        transport.answer = ChatSend.Busy
        assertEquals(ReactionSend.Throttled, live.send(ReactionKind.Laugh))
        transport.answer = ChatSend.Closed
        assertEquals(ReactionSend.Unavailable, live.send(ReactionKind.Laugh))
        assertTrue(seen.isEmpty())
    }

    @Test
    fun partnerReactionsFloatOnlyFromThisSessionAndWhileFresh() = runTest {
        val transport = FakeOverlay()
        val (live, seen) = live(transport)
        assertTrue(live.accept(inbound(reaction(ReactionKind.Blush, 70))))
        assertEquals(listOf(LiveReaction(ReactionKind.Blush, mine = false, position = 70)), seen)
        assertFalse("another session", live.accept(inbound(reaction(ReactionKind.Blush), epoch = EPOCH + 1)))
        val old = inbound(reaction(ReactionKind.Tear))
        clock.advanceMillis(LiveReactions.STALE_MILLIS + 1)
        assertFalse("stale", live.accept(old))
        assertEquals(1, seen.size)
    }

    @Test
    fun aMalformedPayloadTurnsReactionsOffForThatSession() = runTest {
        val transport = FakeOverlay()
        val (live, seen) = live(transport)
        runCurrent()
        assertTrue(live.available.value)
        assertFalse(live.accept(inbound(byteArrayOf(1, 9, 0))))
        runCurrent()
        assertFalse("the button and tray go (security review L4)", live.available.value)
        assertFalse("latched", live.accept(inbound(reaction(ReactionKind.Heart))))
        assertEquals(ReactionSend.Unavailable, live.send(ReactionKind.Heart))
        assertTrue(transport.sent.isEmpty())
        assertTrue(seen.isEmpty())
        transport.link.value = ChatLink(EPOCH + 1, offerer = true, partnerMinor = 1, call = true)
        transport.partnerFeatures.value = PartnerFeatures(EPOCH + 1, ProtocolFeatures.OVERLAY)
        runCurrent()
        assertTrue("a new session starts clean", live.available.value)
        assertTrue(live.accept(inbound(reaction(ReactionKind.Heart), EPOCH + 1)))
    }

    /** ADR-119: a reader of other overlay types, recording what it was handed and answering as told. */
    private class RecordingExtension(private val answer: Boolean = true) : OverlayExtension {
        val accepted = ArrayList<ByteArray>()

        override fun owns(type: Int): Boolean = type == 3 || type == 4

        override fun accept(epoch: Int, payload: ByteArray): Boolean {
            accepted += payload.copyOf()
            return answer
        }
    }

    @Test
    fun anExtensionsTypesGoToItAfterTheSameChecksAndNeverFloatAsReactions() = runTest {
        val transport = FakeOverlay()
        val extension = RecordingExtension()
        val live = LiveReactions(transport, clock, SeededRandomSource(), backgroundScope, setOf(extension))
        runCurrent()
        assertFalse(live.accept(inbound(byteArrayOf(3, 4, 1))))
        assertEquals(listOf(listOf<Byte>(3, 4, 1)), extension.accepted.map { it.toList() })
        assertTrue("an owned type is not malformed", live.available.value)
        assertFalse("another session's payload never reaches it", live.accept(inbound(byteArrayOf(4, 1), EPOCH + 1)))
        val stale = inbound(byteArrayOf(3, 4, 1))
        clock.advanceMillis(LiveReactions.STALE_MILLIS + 1)
        assertFalse(live.accept(stale))
        assertEquals("only the fresh, same-session payload went to it", 1, extension.accepted.size)
        assertTrue("a reaction still floats", live.accept(inbound(reaction(ReactionKind.Heart))))
    }

    @Test
    fun theOverlaysLimiterCoversTheExtensionsTypesToo() = runTest {
        val extension = RecordingExtension()
        val live = LiveReactions(FakeOverlay(), clock, SeededRandomSource(), backgroundScope, setOf(extension))
        repeat(FLOOD) { live.accept(inbound(byteArrayOf(3, 4, 1))) }
        assertEquals(LiveReactions.RECEIVE_BURST, extension.accepted.size)
    }

    @Test
    fun anExtensionsRefusalTurnsTheWholeOverlayOffAndAMalformedReactionRefusesForTheExtensionToo() = runTest {
        val refusing = RecordingExtension(answer = false)
        val transport = FakeOverlay()
        val live = LiveReactions(transport, clock, SeededRandomSource(), backgroundScope, setOf(refusing))
        runCurrent()
        live.accept(inbound(byteArrayOf(3, 9)))
        runCurrent()
        assertFalse(live.available.value)
        assertEquals(EPOCH, live.refusal.refusedEpoch.value)
        val listening = RecordingExtension()
        val other = LiveReactions(FakeOverlay(), clock, SeededRandomSource(), backgroundScope, setOf(listening))
        other.accept(inbound(byteArrayOf(1, 9, 0)))
        assertEquals("a malformed reaction refuses the one shared record", EPOCH, other.refusal.refusedEpoch.value)
        val third = RecordingExtension()
        val unowned = LiveReactions(FakeOverlay(), clock, SeededRandomSource(), backgroundScope, setOf(third))
        unowned.accept(inbound(byteArrayOf(2, 1)))
        assertEquals("a malformed text is refused as before", EPOCH, unowned.refusal.refusedEpoch.value)
        assertTrue(third.accepted.isEmpty())
    }

    /**
     * Security review M3: there is one refusal record. A text from a partner that never announced on-screen text
     * (ADR-113's own refusal path) refuses the record every extension reads, and nothing more reaches an extension.
     */
    @Test
    fun anUngatedTextRefusesTheSharedRecordTheExtensionsRead() = runTest {
        val extension = RecordingExtension()
        val refusal = OverlayRefusal()
        val live = LiveReactions(FakeOverlay(), clock, SeededRandomSource(), backgroundScope, setOf(extension), refusal)
        assertTrue(live.refusal === refusal)
        val text = (OverlayCodec.encode(OverlayMessage.Text("hi")) as Outcome.Success).value
        assertFalse(live.accept(inbound(text)))
        assertEquals("the partner's Caps lacked bit 32: the overlay is refused", EPOCH, refusal.refusedEpoch.value)
        live.accept(inbound(byteArrayOf(3, 4, 1)))
        assertTrue("nothing more reaches an extension in that session", extension.accepted.isEmpty())
    }

    @Test
    fun aClosedOverlayHidesReactionsForThatSessionOnly() = runTest {
        val transport = FakeOverlay()
        val (live, _) = live(transport)
        runCurrent()
        transport.overlayClosed.value = EPOCH
        runCurrent()
        assertFalse(live.available.value)
        assertEquals(ReactionSend.Unavailable, live.send(ReactionKind.Heart))
        assertTrue(transport.sent.isEmpty())
        transport.link.value = ChatLink(EPOCH + 1, offerer = true, partnerMinor = 1, call = true)
        transport.partnerFeatures.value = PartnerFeatures(EPOCH + 1, ProtocolFeatures.OVERLAY)
        runCurrent()
        assertTrue(live.available.value)
    }

    @Test
    fun payloadsAreZeroedOnceReadWhateverBecameOfThem() = runTest {
        // Security review L2: no plaintext copy of a reaction is left behind, sent, floated, refused or dropped.
        val transport = FakeOverlay()
        val (live, _) = live(transport)
        val floated = inbound(reaction(ReactionKind.Fire, 30))
        val stale = inbound(reaction(ReactionKind.Fire, 30), epoch = EPOCH + 1)
        val malformed = inbound(byteArrayOf(1, 9, 9))
        assertTrue(live.accept(floated))
        assertFalse(live.accept(stale))
        assertFalse(live.accept(malformed))
        listOf(floated, stale, malformed).forEach { item -> assertTrue(item.payload.all { it.toInt() == 0 }) }
    }

    @Test
    fun theSentPayloadIsZeroedOnceTheTransportHasIt() = runTest {
        var handed: ByteArray? = null
        val transport = object : OverlayTransport by FakeOverlay() {
            override suspend fun sendOverlay(epoch: Int, payload: ByteArray): ChatSend {
                handed = payload
                return ChatSend.Sent
            }
        }
        val (live, _) = live(transport)
        assertEquals(ReactionSend.Sent, live.send(ReactionKind.Kiss))
        assertTrue(checkNotNull(handed).all { it.toInt() == 0 })
    }

    @Test
    fun aFloodOfTenThousandIsCutToTheReceiverBucket() = runTest {
        val transport = FakeOverlay()
        val (live, seen) = live(transport)
        val payload = reaction(ReactionKind.Heart)
        val frozen = (0 until FLOOD).count { live.accept(inbound(payload)) }
        assertEquals("all at one instant: the burst only", LiveReactions.RECEIVE_BURST, frozen)
        // One every millisecond for ten seconds: the burst plus the sustained rate, nothing more.
        var paced = 0
        repeat(FLOOD) {
            clock.advanceMillis(1)
            if (live.accept(inbound(payload))) paced++
        }
        val ceiling = LiveReactions.RECEIVE_BURST + (LiveReactions.RECEIVE_RATE_PER_SECOND * FLOOD / 1_000).toInt()
        assertTrue("$paced within $ceiling", paced <= ceiling)
        assertEquals(frozen + paced, seen.size)
    }

    private companion object {
        const val EPOCH = 3
        const val FLOOD = 10_000
    }
}
