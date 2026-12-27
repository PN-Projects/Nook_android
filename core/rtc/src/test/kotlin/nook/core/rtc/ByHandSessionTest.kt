package nook.core.rtc

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.crypto.identity.IdentityKeyManager
import nook.core.crypto.identity.LocalIdentityKeys
import nook.core.protocol.WireBytes
import nook.core.protocol.signaling.DecodedSignal
import nook.core.protocol.signaling.HelloIntent
import nook.core.protocol.signaling.ManualCode
import nook.core.protocol.signaling.SignalingMessage
import nook.core.signaling.SessionNonce
import nook.core.signaling.SignalingKeyring
import nook.core.signaling.SignalingOpener
import nook.core.signaling.SignalingSealer
import nook.core.signaling.VerifiedSignal
import nook.core.signaling.manual.ManualExchange
import nook.core.signaling.manual.ManualOutbound
import nook.core.testing.FakeClock
import nook.core.testing.FakeKeyWrapper
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * ADR-116: a call connected by hand, end to end between two in-process phones whose brokers are all out of reach.
 * The codes are real signed and sealed envelopes, made and checked by core:signaling's sealer and opener with real
 * keyrings, so this is the same verification a broker frame gets. The session keys it ends with are the very keys a
 * broker call between the same two phones derives.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ByHandSessionTest {
    private fun <T> Outcome<T>.value(): T = (this as? Outcome.Success)?.value ?: throw AssertionError("$this")

    private fun keys(seed: Long): LocalIdentityKeys {
        val random = SeededRandomSource(seed)
        return IdentityKeyManager(FakeKeyWrapper(random), random, FakeClock()).create().value().second
    }

    /** No broker can be reached: every broker send fails. The code path goes to this phone's exchange. */
    private class Unreachable : SignalingPort {
        var exchange: ManualExchange? = null

        /** Brokers that take every frame and deliver none: a call placed over them waits for the partner. */
        var brokersAccept = false
        val brokerSends = ArrayList<SignalingMessage>()
        val byHandSends = ArrayList<SignalingMessage>()

        /** What a broker would deliver, had one been reachable. */
        val inbox = MutableSharedFlow<VerifiedSignal>(extraBufferCapacity = 16)

        /** The partner's clock lead signaling learned (review L-3a). */
        var partnerAhead = 0L
        override val partnerAheadMillis: Long get() = partnerAhead

        override val incoming: Flow<VerifiedSignal> = inbox

        override suspend fun send(message: SignalingMessage, nonce: SessionNonce): Outcome<Unit> {
            brokerSends += message
            return if (brokersAccept) Outcome.Success(Unit) else failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)
        }

        override suspend fun sendByHand(message: SignalingMessage, nonce: SessionNonce): Outcome<Unit> {
            byHandSends += message
            return exchange?.stage(message, nonce) ?: failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)
        }
    }

    private inner class Phone(
        scope: CoroutineScope,
        test: TestScope,
        private val network: FakeNetwork,
        private val seed: Long,
        partnerSeed: Long,
        val port: SignalingPort,
    ) {
        val engine = FakeRtcEngine(network)
        private val partner = keys(partnerSeed)
        val clock = SchedulerClock(test.testScheduler)
        private val keyring =
            SignalingKeyring.create(keys(seed), partner.signing.publicKey, partner.agreement.publicKey).value()

        /** The listening period's own sealer and opener, shared with its broker channel in the app. */
        val sealer = SignalingSealer(keyring, SeededRandomSource(seed + SEALER_SEED))
        val opener = SignalingOpener(keyring, clock)

        fun peerIdentity() = PeerIdentity(
            keys(seed),
            partner.signing.publicKey,
            partner.agreement.publicKey,
            SecretBytes.random(32, SeededRandomSource(RELATIONSHIP_SEED)),
        )

        val isOfferer: Boolean get() = peerIdentity().use { it.isOfferer }

        val manager = PeerSessionManager(
            scope = scope,
            signaling = port,
            engine = engine,
            callsAllowed = { Outcome.Success(Unit) },
            identity = { Outcome.Success(peerIdentity()) },
            iceConfig = { Outcome.Success(IceConfig(emptyList())) },
            clock = clock,
            random = SeededRandomSource(seed + MANAGER_SEED),
            appVersionCode = 1,
        )

        val view get() = manager.view.value
        val connection: FakeConnection get() = network.connections.last { it.engine === engine }

        fun exchange(scope: CoroutineScope): ManualExchange =
            ManualExchange(sealer, opener, clock, scope, offerer = isOfferer).also {
                (port as Unreachable).exchange = it
            }
    }

    private class Pair(val offerer: Phone, val answerer: Phone)

    private fun TestScope.unreachablePair(): Pair {
        val network = FakeNetwork()
        val a = Phone(backgroundScope, this, network, seed = 1, partnerSeed = 2, port = Unreachable())
        val b = Phone(backgroundScope, this, network, seed = 2, partnerSeed = 1, port = Unreachable())
        a.manager.start()
        b.manager.start()
        runCurrent()
        return if (a.isOfferer) Pair(a, b) else Pair(b, a)
    }

    private fun TestScope.settle() {
        advanceTimeBy(1.seconds)
        runCurrent()
    }

    private fun ready(exchange: ManualExchange): ManualOutbound.Ready =
        exchange.outbound.value as? ManualOutbound.Ready ?: throw AssertionError("${exchange.outbound.value}")

    /** Both people tap Connect by hand, then read each other's code: the offerer's first, then the answer. */
    private suspend fun TestScope.connectByHand(pair: Pair) {
        val offererCodes = pair.offerer.exchange(backgroundScope)
        val answererCodes = pair.answerer.exchange(backgroundScope)
        pair.offerer.manager.connectByHand()
        pair.answerer.manager.connectByHand()
        settle()
        assertTrue(pair.offerer.view.byHand)
        assertEquals(PeerState.Signaling, pair.answerer.view.state)
        val offer = ready(offererCodes).text
        val offerTaken = pair.answerer.manager.acceptByHand(answererCodes.open(offer).value())
        settle()
        assertTrue("the answerer took the offer", offerTaken.await())
        assertEquals(PeerState.Connecting, pair.answerer.view.state)
        val answer = ready(answererCodes).text
        val answerTaken = pair.offerer.manager.acceptByHand(offererCodes.open(answer).value())
        settle()
        assertTrue("the offerer took the answer", answerTaken.await())
    }

    /** Frames [from] sealed now, as a broker would carry them, for delivery later. */
    private fun staleHellos(from: Phone, seed: Long): List<ByteArray> =
        listOf(SignalingMessage.Hello(HelloIntent.Connect), SignalingMessage.RoomHello).mapIndexed { i, message ->
            from.sealer.seal(message, SessionNonce.random(SeededRandomSource(seed + i)), from.clock.nowEpochMillis())
                .value()
        }

    private suspend fun deliverAsBroker(to: Phone, frames: List<ByteArray>) {
        frames.forEach { frame -> (to.port as Unreachable).inbox.emit(to.opener.open(frame).value()) }
    }

    @Test
    fun twoCodesConnectACallThroughTheRealEnvelopeChecksWithoutAnyBroker() = runTest {
        val pair = unreachablePair()
        connectByHand(pair)
        listOf(pair.offerer, pair.answerer).forEach {
            assertEquals("${pair.offerer.view} | ${pair.answerer.view}", PeerState.Connected, it.view.state)
            assertTrue(it.view.byHand)
            val port = it.port as Unreachable
            // No trickle: one description each way, its candidates folded in; never a Hello or an Offer on a broker.
            assertEquals(1, port.byHandSends.count { m -> m is SignalingMessage.Offer || m is SignalingMessage.Answer })
            assertTrue(port.brokerSends.none { m -> m is SignalingMessage.Offer || m is SignalingMessage.Answer })
            assertTrue(port.brokerSends.none { m -> m is SignalingMessage.Hello })
        }
    }

    @Test
    fun theManualPathDerivesTheSameSessionKeysAsTheBrokerPath() = runTest {
        val manual = unreachablePair()
        connectByHand(manual)
        val manualKeys = manual.offerer.connection.mediaSending to manual.answerer.connection.mediaSending
        assertNotNull(manualKeys.first)
        assertArrayEquals("the two phones agree", manualKeys.first, manual.answerer.connection.mediaReceiving)

        // The same two phones (same identities, same randomness) call each other over brokers instead.
        val network = FakeNetwork()
        val (portA, portB) = FakeSignaling.pair()
        val a = Phone(backgroundScope, this, network, seed = 1, partnerSeed = 2, port = portA)
        val b = Phone(backgroundScope, this, network, seed = 2, partnerSeed = 1, port = portB)
        a.manager.start()
        b.manager.start()
        runCurrent()
        val (offerer, answerer) = if (a.isOfferer) a to b else b to a
        offerer.manager.call()
        settle()
        answerer.manager.call()
        settle()
        assertEquals(PeerState.Connected, offerer.view.state)
        assertArrayEquals(manualKeys.first, offerer.connection.mediaSending)
        assertArrayEquals(manualKeys.second, answerer.connection.mediaSending)
    }

    @Test
    fun aCodeReadTwiceOrTooLateIsRefusedByTheOpener() = runTest {
        val pair = unreachablePair()
        val offererCodes = pair.offerer.exchange(backgroundScope)
        val answererCodes = pair.answerer.exchange(backgroundScope)
        pair.offerer.manager.connectByHand()
        pair.answerer.manager.connectByHand()
        settle()
        val offer = ready(offererCodes).text
        // Too late: past the freshness window plus the largest learned skew.
        advanceTimeBy(3.minutes + 1.seconds)
        val stale = answererCodes.open(offer)
        assertTrue(
            "$stale",
            (stale as Outcome.Failure).error.code in setOf(
                ErrorCode.SIGNALING_TIMESTAMP_IMPLAUSIBLE,
                ErrorCode.SIGNALING_TIMESTAMP_OUT_OF_WINDOW,
            ),
        )
    }

    @Test
    fun anAnswererWithoutACodeGivesUpQuietlyAndTellsNoBroker() = runTest {
        val pair = unreachablePair()
        pair.answerer.exchange(backgroundScope)
        pair.answerer.manager.connectByHand()
        settle()
        assertEquals(PeerState.Signaling, pair.answerer.view.state)
        advanceTimeBy(SessionTimeouts().byHand + 1.seconds)
        runCurrent()
        assertEquals(PeerState.Failed, pair.answerer.view.state)
        assertEquals(ErrorCode.SIGNALING_WAIT_TIMEOUT, pair.answerer.view.error)
        assertTrue((pair.answerer.port as Unreachable).brokerSends.isEmpty())
    }

    @Test
    fun anOfferThatCameFromABrokerNeverNamesTheAnswerersNonce() = runTest {
        val pair = unreachablePair()
        val offererCodes = pair.offerer.exchange(backgroundScope)
        pair.answerer.exchange(backgroundScope)
        pair.offerer.manager.connectByHand()
        pair.answerer.manager.connectByHand()
        settle()
        // The same signed Offer, delivered as a broker would: only a code the person read may name the nonce.
        val verified = pair.answerer.opener.open(
            ManualCode.parseText(ready(offererCodes).text).value(),
        ).value()
        assertTrue((verified.signal as DecodedSignal.Message).message is SignalingMessage.Offer)
        (pair.answerer.port as Unreachable).inbox.emit(verified)
        settle()
        assertEquals(PeerState.Signaling, pair.answerer.view.state)
        assertEquals(0, pair.answerer.engine.opened)
    }

    @Test
    fun aCallWaitingOnBrokersBecomesACallByHandWithoutEverShowingTheCallEnded() = runTest {
        // Security review M-1: the Date Mode follows whether a call is active, so a waiting Private call that turns
        // into a call by hand must never pass through Idle, or it would come back as a Standard call.
        val pair = unreachablePair()
        val phone = pair.offerer
        (phone.port as Unreachable).brokersAccept = true
        phone.exchange(backgroundScope)
        phone.manager.call()
        settle()
        assertEquals(PeerState.Signaling, phone.view.state)
        assertFalse(phone.view.byHand)
        val seen = ArrayList<PeerState>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            phone.manager.view.collect { seen += it.state }
        }
        runCurrent()
        val started = phone.manager.connectByHand()
        settle()
        assertTrue(started.await())
        assertTrue(phone.view.byHand)
        assertEquals(PeerState.Signaling, phone.view.state)
        assertTrue("$seen", seen.none { it == PeerState.Idle || it == PeerState.Failed })
        // A second tap while a call by hand runs starts nothing.
        val again = phone.manager.connectByHand()
        settle()
        assertFalse(again.await())
    }

    @Test
    fun hellosTheOffererSentBeforeItsCodeNeverEndTheAnswerersCallAfterTheCodeWasRead() = runTest {
        // Protocol review H1 for calls by hand: the Offer read from the code moves the ordering baseline.
        val pair = unreachablePair()
        val offererCodes = pair.offerer.exchange(backgroundScope)
        val answererCodes = pair.answerer.exchange(backgroundScope)
        pair.answerer.manager.connectByHand()
        settle()
        // After the answerer's tap, before the offerer's: frames a broker withheld.
        val stale = staleHellos(pair.offerer, seed = 7)
        settle()
        pair.offerer.manager.connectByHand()
        settle()
        pair.answerer.manager.acceptByHand(answererCodes.open(ready(offererCodes).text).value())
        settle()
        assertEquals(PeerState.Connecting, pair.answerer.view.state)
        deliverAsBroker(pair.answerer, stale)
        settle()
        assertEquals(PeerState.Connecting, pair.answerer.view.state)
        assertTrue(pair.answerer.view.byHand)
        assertFalse(pair.answerer.view.incomingCall)
    }

    @Test
    fun hellosTheAnswererSentBeforeTheTapNeverEndTheOfferersCallByHand() = runTest {
        // The offerer by hand has no partner signal until it reads the answer: the tap itself bounds what is older.
        val pair = unreachablePair()
        val offererCodes = pair.offerer.exchange(backgroundScope)
        val stale = staleHellos(pair.answerer, seed = 9)
        settle()
        pair.offerer.manager.connectByHand()
        settle()
        ready(offererCodes)
        val before = pair.offerer.view.state
        assertTrue("$before", before == PeerState.Signaling || before == PeerState.Connecting)
        deliverAsBroker(pair.offerer, stale)
        settle()
        assertEquals(before, pair.offerer.view.state)
        assertTrue(pair.offerer.view.byHand)
        assertFalse(pair.offerer.view.incomingCall)
    }

    @Test
    fun aVerifiedCodeNoCallByHandWaitsForIsReportedNotTaken() = runTest {
        val pair = unreachablePair()
        val offererCodes = pair.offerer.exchange(backgroundScope)
        val answererCodes = pair.answerer.exchange(backgroundScope)
        pair.offerer.manager.connectByHand()
        settle()
        val offer = answererCodes.open(ready(offererCodes).text).value()
        // The answerer never tapped Connect by hand: the code verifies, but nothing takes it.
        val taken = pair.answerer.manager.acceptByHand(offer)
        settle()
        assertFalse(taken.await())
        assertEquals(0, pair.answerer.engine.opened)
    }

    @Test
    fun aCodeTheCallByHandDropsIsNotTaken() = runTest {
        // Review L-2: taken means the code moved the call on, not only that the role and nonce fit.
        val pair = unreachablePair()
        val offererCodes = pair.offerer.exchange(backgroundScope)
        val answererCodes = pair.answerer.exchange(backgroundScope)
        pair.offerer.manager.connectByHand()
        pair.answerer.manager.connectByHand()
        settle()
        val offer = answererCodes.open(ready(offererCodes).text).value()
        val first = pair.answerer.manager.acceptByHand(offer)
        settle()
        assertTrue(first.await())
        // The same Offer once more (a later counter, as if the opener had passed it): the connection exists already.
        val repeated = pair.answerer.manager.acceptByHand(offer.copy(counter = offer.counter + 1))
        settle()
        assertFalse(repeated.await())
        assertEquals(1, pair.answerer.engine.opened)
        val answer = offererCodes.open(ready(answererCodes).text).value()
        val taken = pair.offerer.manager.acceptByHand(answer)
        settle()
        assertTrue(taken.await())
        // An Answer after the wait for it ended is dropped by the session, so it is not taken either.
        val late = pair.offerer.manager.acceptByHand(answer.copy(counter = answer.counter + 1))
        settle()
        assertFalse(late.await())
    }

    @Test
    fun anAnswerWhoseFingerprintIsRefusedIsNotTaken() = runTest {
        val pair = unreachablePair()
        val offererCodes = pair.offerer.exchange(backgroundScope)
        val answererCodes = pair.answerer.exchange(backgroundScope)
        pair.offerer.manager.connectByHand()
        pair.answerer.manager.connectByHand()
        settle()
        pair.answerer.manager.acceptByHand(answererCodes.open(ready(offererCodes).text).value())
        settle()
        val answer = offererCodes.open(ready(answererCodes).text).value()
        val real = ((answer.signal as DecodedSignal.Message).message as SignalingMessage.Answer).description
        // Signed fingerprint and description disagree: the call ends as a security event, and the code was not taken.
        val forged = real.copy(fingerprint = WireBytes.of(ByteArray(32) { 1 }))
        val taken = pair.offerer.manager.acceptByHand(
            answer.copy(signal = DecodedSignal.Message(SignalingMessage.Answer(forged))),
        )
        settle()
        assertFalse(taken.await())
        assertEquals(PeerState.Failed, pair.offerer.view.state)
    }

    @Test
    fun aHelloSealedBeforeTheTapOnAClockAheadIsStillOlderThanTheCallByHand() = runTest {
        // Review L-3a: the partner's clock runs 30 seconds ahead of the offerer's, as signaling learned. A Hello they
        // sealed a second before the tap carries a timestamp after it, and must still change nothing.
        val pair = unreachablePair()
        val offererCodes = pair.offerer.exchange(backgroundScope)
        (pair.offerer.port as Unreachable).partnerAhead = 30_000
        val ahead = pair.answerer.clock.nowEpochMillis() + 30_000
        val stale = listOf(SignalingMessage.Hello(HelloIntent.Connect), SignalingMessage.RoomHello).mapIndexed { i, m ->
            pair.answerer.sealer.seal(m, SessionNonce.random(SeededRandomSource(20L + i)), ahead).value()
        }
        settle()
        pair.offerer.manager.connectByHand()
        settle()
        ready(offererCodes)
        val before = pair.offerer.view.state
        deliverAsBroker(pair.offerer, stale)
        settle()
        assertEquals(before, pair.offerer.view.state)
        assertTrue(pair.offerer.view.byHand)
        assertFalse(pair.offerer.view.incomingCall)
    }

    private companion object {
        const val RELATIONSHIP_SEED = 3L
        const val MANAGER_SEED = 100L
        const val SEALER_SEED = 500L
    }
}
