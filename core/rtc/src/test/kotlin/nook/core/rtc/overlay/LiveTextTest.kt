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
import nook.core.protocol.overlay.OverlayText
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

/** ADR-113: on-screen text goes only to a partner that announced bit 32, bounded both ways, and is never kept. */
@OptIn(ExperimentalCoroutinesApi::class)
class LiveTextTest {
    private class FakeOverlay(features: Long = BOTH, minor: Int = 2) : OverlayTransport {
        override val link =
            MutableStateFlow<ChatLink?>(ChatLink(EPOCH, offerer = true, partnerMinor = minor, call = true))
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

    private class Live(val reactions: LiveReactions, val text: LiveText, val seen: List<OnScreenText>)

    private val clock = FakeClock()

    private fun TestScope.live(transport: OverlayTransport): Live {
        val reactions = LiveReactions(transport, clock, SeededRandomSource(), backgroundScope)
        val text = LiveText(reactions, transport, clock, backgroundScope)
        val seen = ArrayList<OnScreenText>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { text.texts.collect { seen += it } }
        runCurrent()
        return Live(reactions, text, seen)
    }

    private fun textPayload(text: String): ByteArray =
        (OverlayCodec.encode(OverlayMessage.Text(text)) as Outcome.Success).value

    private fun inbound(payload: ByteArray, epoch: Int = EPOCH) = OverlayInbound(epoch, payload, clock.monotonicNanos())

    private fun FakeOverlay.sentTypes(): List<Int> = sent.map { it[0].toInt() }

    @Test
    fun aSentLineLeavesAsTypeTwoAndShowsHereToo() = runTest {
        val transport = FakeOverlay()
        val live = live(transport)
        assertTrue(live.text.available.value)
        assertEquals(TextSend.Sent, live.text.send("  Look at the dog \uD83D\uDC36 "))
        val decoded = (OverlayCodec.decode(transport.sent.single()) as Outcome.Success).value
        assertEquals(OverlayMessage.Text("Look at the dog \uD83D\uDC36"), decoded)
        assertEquals(listOf(OnScreenText("Look at the dog \uD83D\uDC36", mine = true)), live.seen)
    }

    @Test
    fun aPartnerWithoutBit32NeverReceivesTypeTwo() = runTest {
        // A minor-1 partner never sees bit 32 (ADR-107), so its Caps carry only the overlay bit: the same case.
        val transport = FakeOverlay(features = ProtocolFeatures.OVERLAY, minor = 1)
        val live = live(transport)
        assertFalse(live.text.available.value)
        assertTrue("reactions still work", live.reactions.available.value)
        assertEquals(TextSend.Unavailable, live.text.send("hello"))
        transport.partnerFeatures.value = PartnerFeatures(EPOCH, ProtocolFeatures.OVERLAY_TEXT)
        assertEquals("bit 32 without the overlay is not enough", TextSend.Unavailable, live.text.send("hello"))
        transport.partnerFeatures.value = PartnerFeatures(EPOCH + 1, BOTH)
        assertEquals("bits of another session do not count", TextSend.Unavailable, live.text.send("hello"))
        transport.partnerFeatures.value = PartnerFeatures(EPOCH, ProtocolFeatures.OVERLAY)
        live.reactions.send(ReactionKind.Heart)
        assertEquals("only the reaction left, never a type 2", listOf(OverlayCodec.REACTION), transport.sentTypes())
        assertTrue("nothing shows that nobody can see", live.seen.isEmpty())
    }

    @Test
    fun aClosedOrMissingSessionSendsNothing() = runTest {
        val transport = FakeOverlay()
        val live = live(transport)
        transport.overlayClosed.value = EPOCH
        runCurrent()
        assertFalse(live.text.available.value)
        assertEquals(TextSend.Unavailable, live.text.send("hello"))
        transport.overlayClosed.value = null
        transport.link.value = null
        assertEquals(TextSend.Unavailable, live.text.send("hello"))
        assertTrue(transport.sent.isEmpty())
    }

    @Test
    fun blankOrCleanedAwayTextIsNeverSent() = runTest {
        val transport = FakeOverlay()
        val live = live(transport)
        listOf("", "   ", "\n\t", "\u202E\u2066").forEach { assertEquals(TextSend.Empty, live.text.send(it)) }
        assertTrue(transport.sent.isEmpty())
        assertEquals(TextSend.Sent, live.text.send("a\u202Eb\nc"))
        assertEquals(
            OverlayMessage.Text("abc"),
            (OverlayCodec.decode(transport.sent.single()) as Outcome.Success).value
        )
    }

    @Test
    fun longTextIsCutToTheWireBound() = runTest {
        val transport = FakeOverlay()
        val live = live(transport)
        assertEquals(TextSend.Sent, live.text.send("x".repeat(1_000)))
        assertEquals(OverlayCodec.TEXT_MAX_SIZE, transport.sent.single().size)
        assertTrue(transport.sent.single().size <= OverlayTransport.OVERLAY_PAYLOAD_MAX)
    }

    @Test
    fun theSenderHoldsToOneEveryTwoSecondsWithABurstOfThree() = runTest {
        val transport = FakeOverlay()
        val live = live(transport)
        val results = (0 until 20).map { live.text.send("hi $it") }
        assertEquals(LiveText.SEND_BURST, results.count { it == TextSend.Sent })
        assertEquals(TextSend.Throttled, results.last())
        clock.advanceMillis(LiveText.SEND_INTERVAL_MILLIS - 1)
        assertEquals("not yet", TextSend.Throttled, live.text.send("again"))
        clock.advanceMillis(1)
        assertEquals(TextSend.Sent, live.text.send("again"))
        assertEquals(TextSend.Throttled, live.text.send("and again"))
        assertEquals(LiveText.SEND_BURST + 1, transport.sent.size)
        assertEquals("only what left shows here", transport.sent.size, live.seen.size)
        assertTrue(
            "the sender stays below the receiver's limit",
            LiveText.SEND_RATE_PER_SECOND < LiveText.RECEIVE_RATE_PER_SECOND &&
                LiveText.SEND_BURST < LiveText.RECEIVE_BURST,
        )
    }

    @Test
    fun aBusyChannelIsThrottledAndShowsNothing() = runTest {
        val transport = FakeOverlay()
        val live = live(transport)
        transport.answer = ChatSend.Busy
        assertEquals(TextSend.Throttled, live.text.send("hi"))
        transport.answer = ChatSend.Closed
        assertEquals(TextSend.Unavailable, live.text.send("hi"))
        assertTrue(live.seen.isEmpty())
    }

    @Test
    fun thePartnersLineShowsWhenTheyAnnouncedBit32() = runTest {
        val transport = FakeOverlay()
        val live = live(transport)
        val item = inbound(textPayload("we should pause"))
        assertTrue(live.reactions.accept(item))
        runCurrent()
        assertEquals(listOf(OnScreenText("we should pause", mine = false)), live.seen)
        assertTrue("the plaintext copy is zeroed once read", item.payload.all { it.toInt() == 0 })
    }

    @Test
    fun aLineFromAPartnerThatDidNotAnnounceBit32TurnsTheOverlayOff() = runTest {
        val transport = FakeOverlay(features = ProtocolFeatures.OVERLAY)
        val live = live(transport)
        assertFalse(live.reactions.accept(inbound(textPayload("sneaky"))))
        runCurrent()
        assertTrue(live.seen.isEmpty())
        assertFalse("malformed: reactions go too, for this session", live.reactions.available.value)
        assertEquals(ReactionSend.Unavailable, live.reactions.send(ReactionKind.Heart))
    }

    @Test
    fun aFloodIsCutToTheReceiverBucketAndTheVisibleQueue() = runTest {
        val transport = FakeOverlay()
        val live = live(transport)
        val shown = (0 until 100).count { live.text.accept(InboundText(EPOCH, "line $it")) }
        assertEquals(LiveText.RECEIVE_BURST, shown)
        clock.advanceMillis(1_000)
        assertEquals(1, (0 until 100).count { live.text.accept(InboundText(EPOCH, "more $it")) })
        // Through the overlay: whatever the flood, at most VISIBLE wait for the screen.
        repeat(50) { live.reactions.accept(inbound(textPayload("flood $it"))) }
        assertTrue(live.seen.size <= LiveText.RECEIVE_BURST + 1 + LiveText.VISIBLE)
    }

    @Test
    fun aQueuedLineIsDroppedOnceItsSessionIsNoLongerUsable() = runTest {
        val transport = FakeOverlay()
        val live = live(transport)
        val queued = InboundText(EPOCH, "from the last session")
        transport.link.value = ChatLink(EPOCH + 1, offerer = true, partnerMinor = 2, call = true)
        transport.partnerFeatures.value = PartnerFeatures(EPOCH + 1, BOTH)
        assertFalse("another session is current", live.text.accept(queued))
        transport.link.value = null
        assertFalse("no session at all", live.text.accept(queued))
        transport.link.value = ChatLink(EPOCH, offerer = true, partnerMinor = 2, call = true)
        transport.partnerFeatures.value = PartnerFeatures(EPOCH, BOTH)
        transport.overlayClosed.value = EPOCH
        assertFalse("the overlay closed for that session", live.text.accept(queued))
        transport.overlayClosed.value = null
        transport.partnerFeatures.value = PartnerFeatures(EPOCH, ProtocolFeatures.OVERLAY)
        assertFalse("bit 32 no longer announced", live.text.accept(queued))
        transport.partnerFeatures.value = PartnerFeatures(EPOCH, BOTH)
        assertTrue("the control: the same line shows while its session is usable", live.text.accept(queued))
        runCurrent()
        assertEquals(listOf(OnScreenText("from the last session", mine = false)), live.seen)
    }

    @Test
    fun theLongestLineFitsTheSessionsPayloadBound() {
        assertTrue(OverlayCodec.TEXT_MAX_SIZE <= OverlayTransport.OVERLAY_PAYLOAD_MAX)
        assertEquals(OverlayText.MAX_BYTES + 2, OverlayCodec.TEXT_MAX_SIZE)
    }

    @Test
    fun aLineNeverShowsItsTextInALogLine() {
        assertFalse(OnScreenText("meet me later", mine = true).toString().contains("meet"))
    }

    private companion object {
        const val EPOCH = 7
        const val BOTH = ProtocolFeatures.OVERLAY or ProtocolFeatures.OVERLAY_TEXT
    }
}
