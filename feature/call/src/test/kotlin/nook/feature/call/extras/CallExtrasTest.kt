package nook.feature.call.extras

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.overlay.CallExtrasCodec
import nook.core.protocol.overlay.CallExtrasMessage
import nook.core.protocol.overlay.SnapshotReply
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.rtc.ChatLink
import nook.core.rtc.ChatSend
import nook.core.rtc.OverlayInbound
import nook.core.rtc.OverlayTransport
import nook.core.rtc.PartnerFeatures
import nook.core.rtc.overlay.LiveReactions
import nook.core.rtc.overlay.OverlayRefusal
import nook.core.rtc.webrtc.LocalStill
import nook.core.rtc.webrtc.LocalStillSource
import nook.core.stickers.OverlaySticker
import nook.core.stickers.OverlayStickerSource
import nook.core.stickers.StickerHash
import nook.core.testing.FakeClock
import nook.core.testing.SeededRandomSource
import nook.feature.call.mode.CallMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-119: the consented snapshot, stickers over video and hold hands, end to end over a fake overlay. */
@OptIn(ExperimentalCoroutinesApi::class)
class CallExtrasTest {
    private class FakeOverlay(features: Long = CallExtras.EXTRAS) : OverlayTransport {
        override val link = MutableStateFlow<ChatLink?>(ChatLink(EPOCH, offerer = true, partnerMinor = 2, call = true))
        override val partnerFeatures = MutableStateFlow<PartnerFeatures?>(PartnerFeatures(EPOCH, features))
        val inbound = Channel<OverlayInbound>(Channel.UNLIMITED)
        override val overlayInbound: Flow<OverlayInbound> = inbound.receiveAsFlow()
        override val overlayClosed = MutableStateFlow<Int?>(null)
        val payloads = ArrayList<ByteArray>()

        override suspend fun sendOverlay(epoch: Int, payload: ByteArray): ChatSend {
            payloads += payload.copyOf()
            return ChatSend.Sent
        }

        fun messages(): List<CallExtrasMessage> =
            payloads.map { (CallExtrasCodec.decode(it) as Outcome.Success).value }
    }

    private class FakeStills : LocalStillSource {
        var calls = 0
        var fail = false
        val handed = ArrayList<LocalStill>()

        override suspend fun captureLocalStill(timeoutMillis: Long): Outcome<LocalStill> {
            calls++
            if (fail) return failure(ErrorCode.MEDIA_FILE_UNAVAILABLE)
            return Outcome.Success(LocalStill(ByteArray(STILL_SIZE) { 9 }, 90).also { handed += it })
        }
    }

    private class FakeOutbox : SnapshotOutbox {
        var seen = true
        val kept = ArrayList<Pair<ByteArray, Int>>()

        override suspend fun introSeen(): Boolean = seen

        override suspend fun markIntroSeen() {
            seen = true
        }

        override suspend fun send(jpeg: ByteArray, rotationDegrees: Int): Outcome<Unit> {
            kept += jpeg.copyOf() to rotationDegrees
            jpeg.fill(0)
            return Outcome.Unit
        }
    }

    /** [allowed] hashes may float; any other hash is not held, sensitive or in a locked pack. */
    private class FakeStickers(private val allowed: Set<StickerHash>) : OverlayStickerSource {
        var lookups = 0

        override suspend fun eligible(limit: Int): Outcome<List<OverlaySticker>> =
            Outcome.Success(allowed.map { OverlaySticker(it, animated = false) })

        override suspend fun showable(hash: StickerHash): Outcome<OverlaySticker?> {
            lookups++
            return Outcome.Success(if (hash in allowed) OverlaySticker(hash, animated = false) else null)
        }
    }

    private val clock = FakeClock()
    private val stills = FakeStills()
    private val outbox = FakeOutbox()
    private val held = StickerHash(ByteArray(StickerHash.SIZE) { 1 })
    private val sensitive = StickerHash(ByteArray(StickerHash.SIZE) { 2 })
    private val stickers = FakeStickers(setOf(held))
    private val fit = CallExtrasGate(inCall = true, mode = CallMode.Standard, covered = false, cameraOn = true)
    private val gate = MutableStateFlow(fit)

    /** The call screen is in front unless a test says otherwise (security review M1). */
    private fun TestScope.extras(transport: OverlayTransport, refusal: OverlayRefusal = OverlayRefusal()): CallExtras =
        CallExtras(transport, refusal, gate, stills, outbox, stickers, clock, SeededRandomSource(), backgroundScope)
            .also {
                it.screenVisible(true)
                runCurrent()
            }

    /** The person reads the question before tapping Accept (security review L1). */
    private fun CallExtras.acceptAfterReading(request: Long) {
        clock.advanceMillis(SnapshotMachine.ARM_MILLIS)
        acceptSnapshot(request)
    }

    private fun CallExtras.receive(message: CallExtrasMessage): Boolean = accept(EPOCH, CallExtrasCodec.encode(message))

    private fun TestScope.notices(extras: CallExtras): List<SnapshotNotice> {
        val seen = ArrayList<SnapshotNotice>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { extras.notices.collect { seen += it } }
        return seen
    }

    // ---- Consented snapshot ----------------------------------------------------------------------------------------

    @Test
    fun theAskerTakesItsOwnStillOnlyAfterThePartnersAcceptOfThatAsk() = runTest {
        val transport = FakeOverlay()
        val extras = extras(transport)
        extras.ask()
        runCurrent()
        val ask = transport.messages().single() as CallExtrasMessage.SnapshotAsk
        clock.advanceMillis(10_000)
        extras.tick()
        runCurrent()
        assertEquals("no still while only asking", 0, stills.calls)
        assertTrue(extras.receive(CallExtrasMessage.SnapshotAnswer(ask.request + 1, SnapshotReply.Accept)))
        assertTrue("another request's answer counts for nothing", extras.snapshot.value is SnapshotStage.Asking)
        assertTrue(extras.receive(CallExtrasMessage.SnapshotAnswer(ask.request, SnapshotReply.Accept)))
        assertTrue(extras.snapshot.value is SnapshotStage.Countdown)
        clock.advanceMillis(SnapshotMachine.COUNTDOWN_MILLIS)
        extras.tick()
        runCurrent()
        assertEquals(1, stills.calls)
        assertEquals(1, outbox.kept.size)
        assertEquals("the rotation travels with it", 90, outbox.kept.single().second)
        assertTrue("the still is zeroed once handed on", stills.handed.single().jpeg.all { it == 0.toByte() })
        assertEquals(SnapshotStage.Idle, extras.snapshot.value)
    }

    @Test
    fun theAskedPhoneShowsADialogAndCapturesOnlyAfterItsOwnAccept() = runTest {
        val transport = FakeOverlay()
        val extras = extras(transport)
        extras.receive(CallExtrasMessage.SnapshotAsk(42))
        assertEquals(SnapshotStage.Asked(42, clock.monotonicNanos(), EPOCH), extras.snapshot.value)
        clock.advanceMillis(20_000)
        extras.tick()
        runCurrent()
        assertEquals(0, stills.calls)
        extras.acceptSnapshot(42)
        runCurrent()
        assertEquals(CallExtrasMessage.SnapshotAnswer(42, SnapshotReply.Accept), transport.messages().first())
        clock.advanceMillis(SnapshotMachine.COUNTDOWN_MILLIS)
        extras.tick()
        runCurrent()
        assertEquals(1, stills.calls)
        assertEquals(1, outbox.kept.size)
    }

    @Test
    fun theFirstMediaNoticeComesFirstAndNothingIsAskedUntilItIsRead() = runTest {
        val transport = FakeOverlay()
        val extras = extras(transport)
        outbox.seen = false
        extras.ask()
        runCurrent()
        assertEquals(IntroFor.Ask, extras.intro.value)
        assertTrue(transport.payloads.isEmpty())
        extras.introAcknowledged()
        runCurrent()
        assertTrue(outbox.seen)
        assertTrue(transport.messages().single() is CallExtrasMessage.SnapshotAsk)
    }

    @Test
    fun aSnapshotIsRefusedInAPrivateOrSleepCallAndWhileCovered() = runTest {
        val unfit = listOf(
            fit.copy(mode = CallMode.Private),
            fit.copy(mode = CallMode.Sleep),
            fit.copy(covered = true),
            fit.copy(cameraOn = false),
        )
        for (state in unfit) {
            val transport = FakeOverlay()
            gate.value = state
            val extras = extras(transport)
            val notices = notices(extras)
            assertFalse(state.snapshotAllowed)
            extras.ask()
            runCurrent()
            assertTrue("$state: nothing asked", transport.payloads.isEmpty())
            assertEquals(listOf(SnapshotNotice.NotNow), notices)
            extras.receive(CallExtrasMessage.SnapshotAsk(7))
            runCurrent()
            assertEquals("$state: no dialog", SnapshotStage.Idle, extras.snapshot.value)
            assertEquals(CallExtrasMessage.SnapshotAnswer(7, SnapshotReply.Unavailable), transport.messages().first())
            extras.acceptSnapshot(7)
            clock.advanceMillis(10_000)
            extras.tick()
            runCurrent()
            assertEquals("$state: no still", 0, stills.calls)
        }
        assertFalse("ADR-096 policy agrees", fit.copy(mode = CallMode.Private).snapshotOffered)
    }

    @Test
    fun coveringDuringTheCountdownStopsItBeforeAnyStill() = runTest {
        val transport = FakeOverlay()
        val extras = extras(transport)
        extras.receive(CallExtrasMessage.SnapshotAsk(5))
        extras.acceptAfterReading(5)
        runCurrent()
        assertTrue(extras.snapshot.value is SnapshotStage.Countdown)
        gate.value = fit.copy(covered = true)
        runCurrent()
        assertEquals(SnapshotStage.Idle, extras.snapshot.value)
        assertTrue(transport.messages().contains(CallExtrasMessage.SnapshotCancel(5)))
        clock.advanceMillis(10_000)
        extras.tick()
        runCurrent()
        assertEquals(0, stills.calls)
        assertTrue(outbox.kept.isEmpty())
    }

    @Test
    fun theStillGoesToTheOutboxOnlyAndNeverOntoTheOverlay() = runTest {
        val transport = FakeOverlay()
        val extras = extras(transport)
        extras.receive(CallExtrasMessage.SnapshotAsk(11))
        extras.acceptAfterReading(11)
        runCurrent()
        clock.advanceMillis(SnapshotMachine.COUNTDOWN_MILLIS)
        extras.tick()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(1, outbox.kept.size)
        assertTrue(outbox.kept.single().first.all { it == 9.toByte() })
        assertTrue(
            "only padded snapshot messages went on the overlay",
            transport.payloads.all { it.size == CallExtrasCodec.PADDED_SIZE },
        )
        assertTrue(transport.messages().all { it is CallExtrasMessage.SnapshotAnswer })
    }

    @Test
    fun aFailedCaptureKeepsNothingAndSaysSo() = runTest {
        val transport = FakeOverlay()
        val extras = extras(transport)
        val notices = notices(extras)
        stills.fail = true
        extras.receive(CallExtrasMessage.SnapshotAsk(3))
        extras.acceptAfterReading(3)
        runCurrent()
        clock.advanceMillis(SnapshotMachine.COUNTDOWN_MILLIS)
        extras.tick()
        runCurrent()
        assertTrue(outbox.kept.isEmpty())
        assertEquals(listOf(SnapshotNotice.Failed), notices)
    }

    // ---- Gating ----------------------------------------------------------------------------------------------------

    @Test
    fun aPartnerWithoutBit35IsNeverSentType3Or4() = runTest {
        for (features in listOf(ProtocolFeatures.OVERLAY, ProtocolFeatures.CALL_EXTRAS, 0L)) {
            val transport = FakeOverlay(features)
            val extras = extras(transport)
            assertFalse(extras.available.value)
            extras.ask()
            extras.pressHeart()
            assertEquals(StickerSend.Unavailable, extras.sendSticker(OverlaySticker(held, animated = false)))
            extras.receive(CallExtrasMessage.SnapshotAsk(1))
            advanceTimeBy(5_000)
            runCurrent()
            assertTrue("features $features: nothing sent", transport.payloads.isEmpty())
        }
    }

    @Test
    fun type3Or4FromAPartnerWithoutBit35IsMalformed() = runTest {
        val extras = extras(FakeOverlay(ProtocolFeatures.OVERLAY))
        assertFalse(extras.receive(CallExtrasMessage.Hold(true)))
        assertFalse(extras.receive(CallExtrasMessage.SnapshotAsk(1)))
        assertFalse(extras.receive(CallExtrasMessage.Sticker(held.bytes)))
        val other = extras(FakeOverlay())
        val hold = CallExtrasCodec.encode(CallExtrasMessage.Hold(true))
        assertFalse("bits of another session do not count", other.accept(EPOCH + 1, hold))
        assertFalse("garbage is malformed", other.accept(EPOCH, byteArrayOf(3, 9)))
    }

    /**
     * Security review M3: one refusal record. A malformed reaction or an ungated text, refused by the overlay's reader
     * (LiveReactions, the real one here), turns the extras off too: nothing more is sent, a snapshot under way ends.
     */
    @Test
    fun aRefusalOnAnyOverlayPathStopsEveryExtra() = runTest {
        val payloads = listOf(
            byteArrayOf(1, 9, 0), // a malformed reaction
            ByteArray(CallExtrasCodec.PADDED_SIZE).also {
                it[0] = 2
                it[1] = 1
                it[2] = 'a'.code.toByte()
            }, // a text from a partner that never announced bit 32
        )
        for (payload in payloads) {
            val transport = FakeOverlay()
            val refusal = OverlayRefusal()
            val extras = extras(transport, refusal)
            LiveReactions(transport, clock, SeededRandomSource(), backgroundScope, setOf(extras), refusal)
            extras.ask()
            runCurrent()
            assertTrue(extras.snapshot.value is SnapshotStage.Asking)
            transport.payloads.clear()
            transport.inbound.trySend(OverlayInbound(EPOCH, payload, clock.monotonicNanos()))
            runCurrent()
            assertEquals(EPOCH, refusal.refusedEpoch.value)
            assertFalse(extras.available.value)
            assertEquals("the ask ends", SnapshotStage.Idle, extras.snapshot.value)
            assertEquals(StickerSend.Unavailable, extras.sendSticker(OverlaySticker(held, animated = false)))
            extras.pressHeart()
            advanceTimeBy(5_000)
            runCurrent()
            assertTrue("nothing more on a refused overlay", transport.payloads.isEmpty())
        }
    }

    // ---- Only in sight of the person (security review M1) ----------------------------------------------------------

    @Test
    fun hidingTheScreenWhileAskingCancelsAndALaterAcceptNeverCaptures() = runTest {
        val transport = FakeOverlay()
        val extras = extras(transport)
        extras.ask()
        runCurrent()
        val ask = transport.messages().single() as CallExtrasMessage.SnapshotAsk
        extras.screenVisible(false)
        assertEquals("ends at once, not at the next tick", SnapshotStage.Idle, extras.snapshot.value)
        runCurrent()
        assertTrue(transport.messages().contains(CallExtrasMessage.SnapshotCancel(ask.request)))
        // The partner accepts 20 seconds later, while this phone shows another screen.
        clock.advanceMillis(20_000)
        extras.receive(CallExtrasMessage.SnapshotAnswer(ask.request, SnapshotReply.Accept))
        clock.advanceMillis(10_000)
        extras.tick()
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(SnapshotStage.Idle, extras.snapshot.value)
        assertEquals("no still without the countdown in sight", 0, stills.calls)
    }

    @Test
    fun hidingTheScreenDuringTheCountdownCancelsBeforeAnyStill() = runTest {
        val transport = FakeOverlay()
        val extras = extras(transport)
        extras.receive(CallExtrasMessage.SnapshotAsk(21))
        extras.acceptAfterReading(21)
        runCurrent()
        assertTrue(extras.snapshot.value is SnapshotStage.Countdown)
        extras.screenVisible(false)
        assertEquals(SnapshotStage.Idle, extras.snapshot.value)
        runCurrent()
        assertTrue(transport.messages().contains(CallExtrasMessage.SnapshotCancel(21)))
        clock.advanceMillis(10_000)
        extras.tick()
        runCurrent()
        assertEquals(0, stills.calls)
        assertTrue(outbox.kept.isEmpty())
    }

    @Test
    fun aQuestionToAHiddenScreenIsAnsweredUnavailableWithoutADialog() = runTest {
        val transport = FakeOverlay()
        val extras = extras(transport)
        extras.screenVisible(false)
        extras.receive(CallExtrasMessage.SnapshotAsk(31))
        runCurrent()
        assertEquals(SnapshotStage.Idle, extras.snapshot.value)
        assertEquals(CallExtrasMessage.SnapshotAnswer(31, SnapshotReply.Unavailable), transport.messages().first())
        assertFalse(extras.conditions.value.snapshotAllowed)
        extras.screenVisible(true)
        runCurrent()
        assertTrue(extras.conditions.value.snapshotAllowed)
    }

    @Test
    fun anAcceptTheMomentTheQuestionAppearsDoesNothing() = runTest {
        val transport = FakeOverlay()
        val extras = extras(transport)
        extras.receive(CallExtrasMessage.SnapshotAsk(41))
        extras.acceptSnapshot(41)
        runCurrent()
        assertTrue("the question stays open", extras.snapshot.value is SnapshotStage.Asked)
        assertTrue("nothing answered", transport.payloads.isEmpty())
    }

    // ---- One session per request (security review L2) --------------------------------------------------------------

    @Test
    fun aQuickReconnectEndsTheRequestAndAnAnswerInTheNewSessionMatchesNothing() = runTest {
        val transport = FakeOverlay()
        val extras = extras(transport)
        extras.ask()
        runCurrent()
        val ask = transport.messages().single() as CallExtrasMessage.SnapshotAsk
        // Epoch N to N + 1 with no "unavailable" in between.
        transport.partnerFeatures.value = PartnerFeatures(EPOCH + 1, CallExtras.EXTRAS)
        transport.link.value = ChatLink(EPOCH + 1, offerer = true, partnerMinor = 2, call = true)
        runCurrent()
        assertEquals(SnapshotStage.Idle, extras.snapshot.value)
        val answer = CallExtrasCodec.encode(CallExtrasMessage.SnapshotAnswer(ask.request, SnapshotReply.Accept))
        assertTrue(extras.accept(EPOCH + 1, answer))
        clock.advanceMillis(10_000)
        extras.tick()
        runCurrent()
        assertEquals(SnapshotStage.Idle, extras.snapshot.value)
        assertEquals(0, stills.calls)
    }

    // ---- Stickers over video ---------------------------------------------------------------------------------------

    @Test
    fun onlyAllowedStickersGoAndOnlyTheirIdentity() = runTest {
        val transport = FakeOverlay()
        val extras = extras(transport)
        assertEquals(StickerSend.Refused, extras.sendSticker(OverlaySticker(sensitive, animated = false)))
        assertTrue("a sensitive or locked-pack sticker never goes", transport.payloads.isEmpty())
        assertEquals(StickerSend.Sent, extras.sendSticker(OverlaySticker(held, animated = false)))
        val sent = transport.messages().single() as CallExtrasMessage.Sticker
        assertTrue(sent.hash.contentEquals(held.bytes))
        assertEquals(CallExtrasCodec.PADDED_SIZE, transport.payloads.single().size)
    }

    @Test
    fun theReceiverShowsOnlyStickersItHoldsAndMayShow() = runTest {
        val extras = extras(FakeOverlay())
        val shown = ArrayList<LiveSticker>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { extras.stickers.collect { shown += it } }
        assertTrue(extras.receive(CallExtrasMessage.Sticker(sensitive.bytes)))
        runCurrent()
        assertTrue("not held, sensitive or locked: nothing shows", shown.isEmpty())
        clock.advanceMillis(1_000)
        assertTrue(extras.receive(CallExtrasMessage.Sticker(held.bytes)))
        runCurrent()
        assertEquals(held, shown.single().sticker.hash)
        assertFalse(shown.single().mine)
    }

    @Test
    fun stickersAreRateLimitedBothWays() = runTest {
        val transport = FakeOverlay()
        val extras = extras(transport)
        val results = (0 until 20).map { extras.sendSticker(OverlaySticker(held, animated = false)) }
        assertEquals(CallExtras.STICKER_SEND_BURST, results.count { it == StickerSend.Sent })
        assertEquals(StickerSend.Throttled, results.last())
        clock.advanceMillis(1_000)
        assertEquals(StickerSend.Sent, extras.sendSticker(OverlaySticker(held, animated = false)))
        assertTrue(
            "the sender stays below the receiver",
            CallExtras.STICKER_SEND_RATE < CallExtras.STICKER_RECEIVE_RATE &&
                CallExtras.STICKER_SEND_BURST <= CallExtras.STICKER_RECEIVE_BURST,
        )
        val receiver = extras(FakeOverlay())
        stickers.lookups = 0
        repeat(1_000) { receiver.receive(CallExtrasMessage.Sticker(held.bytes)) }
        runCurrent()
        assertTrue("a flood costs at most the burst in look-ups", stickers.lookups <= CallExtras.STICKER_RECEIVE_BURST)
    }

    // ---- Hold hands ------------------------------------------------------------------------------------------------

    @Test
    fun bothHoldingJoinsAndLettingGoStopsAtOnce() = runTest {
        val transport = FakeOverlay()
        val extras = extras(transport)
        extras.pressHeart()
        runCurrent()
        assertEquals(CallExtrasMessage.Hold(true), transport.messages().single())
        assertFalse(extras.hold.value.joined)
        extras.receive(CallExtrasMessage.Hold(true))
        assertTrue(extras.hold.value.joined)
        extras.releaseHeart()
        assertFalse("stops in the same event", extras.hold.value.joined)
        runCurrent()
        assertEquals(CallExtrasMessage.Hold(false), transport.messages().last())
        extras.pressHeart()
        extras.receive(CallExtrasMessage.Hold(false))
        assertFalse("the partner's release ends it here at once", extras.hold.value.joined)
    }

    @Test
    fun aSilentPartnerLapsesAndPingsStayAtTwoAHertz() = runTest {
        val transport = FakeOverlay()
        val extras = extras(transport)
        extras.pressHeart()
        extras.receive(CallExtrasMessage.Hold(true))
        repeat(30) {
            clock.advanceMillis(100)
            extras.holdTick()
        }
        runCurrent()
        assertFalse("no ping from the partner for 3 s", extras.hold.value.partner)
        val pings = transport.messages().count { it == CallExtrasMessage.Hold(true) }
        assertTrue("at most 2 a second over 3 s, plus the first: $pings", pings in 2..7)
    }

    @Test
    fun noHoldWithoutACallOrInASleepCall() = runTest {
        val transport = FakeOverlay()
        gate.value = fit.copy(mode = CallMode.Sleep)
        val extras = extras(transport)
        extras.pressHeart()
        runCurrent()
        assertTrue(transport.payloads.isEmpty())
        assertNull(extras.intro.value)
        assertFalse(extras.hold.value.mine)
    }

    private companion object {
        const val EPOCH = 4
        const val STILL_SIZE = 64
    }
}
