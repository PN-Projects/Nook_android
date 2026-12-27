package nook.core.rtc

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.crypto.identity.IdentityKeyManager
import nook.core.crypto.identity.LocalIdentityKeys
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.WireBytes
import nook.core.protocol.session.ChannelFrames
import nook.core.protocol.session.ControlCodec
import nook.core.protocol.session.SessionChannel
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.protocol.signaling.DecodedSignal
import nook.core.protocol.signaling.FingerprintAlgorithm
import nook.core.protocol.signaling.HelloIntent
import nook.core.protocol.signaling.SessionDescription
import nook.core.protocol.signaling.SignalingMessage
import nook.core.rtc.quality.AudioProfile
import nook.core.rtc.quality.CodecSupport
import nook.core.rtc.quality.DeviceState
import nook.core.rtc.quality.NetworkKind
import nook.core.rtc.quality.Thermal
import nook.core.rtc.quality.VideoCodec
import nook.core.rtc.quality.VideoPreset
import nook.core.rtc.quality.VideoStep
import nook.core.rtc.session.MailboxSeedMaterial
import nook.core.signaling.SessionNonce
import nook.core.testing.FakeClock
import nook.core.testing.FakeKeyWrapper
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The peer session state machine end to end between two in-process phones over a fake engine and fake signaling
 * (TESTING_STRATEGY.md, M4 acceptance): consent and trust, glare, reordering and replay of signaling, binding of
 * fingerprints, the application handshake, media gating, timeouts, reconnect and fail-closed behaviour. Each finding
 * of the M4 protocol and security reviews has a test here.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@Suppress("LargeClass") // One scenario per test over a shared two-phone fixture.
class PeerSessionManagerTest {

    private fun <T> Outcome<T>.value(): T = (this as? Outcome.Success)?.value ?: throw AssertionError("$this")

    private fun keys(seed: Long): LocalIdentityKeys {
        val random = SeededRandomSource(seed)
        return IdentityKeyManager(FakeKeyWrapper(random), random, FakeClock()).create().value().second
    }

    private inner class Phone(
        scope: CoroutineScope,
        test: TestScope,
        val signaling: FakeSignaling,
        private val network: FakeNetwork,
        private val seed: Long,
        partnerSeed: Long,
        private val relationshipSeed: Long = RELATIONSHIP_SEED,
        features: Long = 0,
        announced: Long? = null,
        minor: Int = ProtocolVersion.MINOR,
    ) {
        val engine = FakeRtcEngine(network)
        val device = MutableStateFlow(DeviceState(network = NetworkKind.Wifi))
        var locked = false
        var allowed = true

        /** The trust check suspends, as a real one may: intermediate view states become observable. */
        var slowTrust = false
        var ice: () -> Outcome<IceConfig> = { Outcome.Success(IceConfig(emptyList())) }
        private val partner = keys(partnerSeed)
        val mailboxSeeds = ArrayList<MailboxSeedMaterial>()
        val placedCalls = ArrayList<SessionNonce>()
        val cancelledInvitations = ArrayList<SessionNonce>()

        fun peerIdentity() = PeerIdentity(
            keys(seed),
            partner.signing.publicKey,
            partner.agreement.publicKey,
            SecretBytes.random(32, SeededRandomSource(relationshipSeed)),
        )

        val manager = PeerSessionManager(
            scope = scope,
            signaling = signaling,
            engine = engine,
            callsAllowed = {
                if (slowTrust) delay(1)
                if (allowed) Outcome.Success(Unit) else failure(ErrorCode.PEER_UNVERIFIED)
            },
            identity = { if (locked) failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE) else Outcome.Success(peerIdentity()) },
            iceConfig = { ice() },
            clock = SchedulerClock(test.testScheduler),
            random = SeededRandomSource(seed + 100),
            appVersionCode = 1,
            device = device,
            localFeatures = features,
            announcedFeatures = announced ?: features,
            mailboxSeeds = { mailboxSeeds += it },
            placedCalls = { placedCalls += it },
            cancelledInvitations = { cancelledInvitations += it },
            protocolMinor = minor,
        )

        val view get() = manager.view.value
        val isOfferer: Boolean get() = peerIdentity().use { it.isOfferer }
        val connection: FakeConnection get() = network.connections.last { it.engine === engine }
    }

    private class World(val a: Phone, val b: Phone, val network: FakeNetwork) {
        val offerer get() = if (a.isOfferer) a else b
        val answerer get() = if (a.isOfferer) b else a
        val both get() = listOf(a, b)
    }

    private fun TestScope.world(
        bRelationshipSeed: Long = RELATIONSHIP_SEED,
        aFeatures: Long = 0,
        bFeatures: Long = 0,
        bAnnounced: Long? = null,
        aAnnounced: Long? = null,
        bMinor: Int = ProtocolVersion.MINOR,
    ): World {
        val network = FakeNetwork()
        val (sa, sb) = FakeSignaling.pair()
        sa.clock = SchedulerClock(testScheduler)
        sb.clock = SchedulerClock(testScheduler)
        val a = Phone(
            backgroundScope,
            this,
            sa,
            network,
            seed = 1,
            partnerSeed = 2,
            features = aFeatures,
            announced = aAnnounced,
        )
        val b = Phone(
            backgroundScope,
            this,
            sb,
            network,
            2,
            partnerSeed = 1,
            relationshipSeed = bRelationshipSeed,
            features = bFeatures,
            announced = bAnnounced,
            minor = bMinor,
        )
        a.manager.start()
        b.manager.start()
        runCurrent()
        return World(a, b, network)
    }

    private fun TestScope.settle() {
        advanceTimeBy(1.seconds)
        runCurrent()
    }

    private fun TestScope.connect(world: World, caller: Phone, callee: Phone) {
        caller.manager.call()
        settle()
        assertTrue("callee rings", callee.view.incomingCall)
        assertEquals(PeerState.Signaling, caller.view.state)
        callee.manager.call()
        settle()
        assertConnected(world)
    }

    private fun TestScope.callBoth(world: World) {
        world.a.manager.call()
        settle()
        world.b.manager.call()
        settle()
    }

    private fun assertConnected(world: World) {
        world.both.forEach {
            assertEquals("${world.a.view} | ${world.b.view}", PeerState.Connected, it.view.state)
        }
    }

    private fun isHello(message: SignalingMessage) = message is SignalingMessage.Hello

    // ---- Calls that work ------------------------------------------------------------------------------------------

    @Test
    fun confirmedSessionsSeedTheMailboxAndPlacedCallsInviteThroughIt() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        assertEquals(1, world.a.placedCalls.size)
        assertTrue("answering is not placing a call", world.b.placedCalls.isEmpty())
        val (seedA, seedB) = world.a.mailboxSeeds.single() to world.b.mailboxSeeds.single()
        assertEquals(seedA.generation, seedB.generation)
        assertTrue(seedA.seed.contentEquals(seedB.seed))
        assertTrue(seedA.initiator != seedB.initiator)
    }

    @Test
    fun aMailboxInvitationRingsUnderTheCallersNonceAndAnsweringJoinsThatCall() = runTest {
        val world = world()
        // Bob's Nook is closed: the caller's Hello reaches no one.
        var dropped = 0
        world.a.signaling.tamper = { message -> if (isHello(message) && dropped++ == 0) null else message }
        world.a.manager.call()
        settle()
        assertFalse(world.b.view.incomingCall)
        val nonce = world.a.placedCalls.single()
        // The invitation arrives through the mailbox; Bob opens Nook and answers.
        world.b.manager.ringFromMailbox(nonce, 45.seconds, SENT_AT)
        settle()
        assertTrue(world.b.view.incomingCall)
        world.b.manager.call()
        settle()
        assertConnected(world)
        // A second invitation for a call already running changes nothing.
        world.b.manager.ringFromMailbox(nonce, 45.seconds, SENT_AT)
        settle()
        assertConnected(world)
        assertFalse(world.b.view.incomingCall)
    }

    /**
     * Protocol review H2: once its invitation went out, a call waits for a partner who has to unlock and open Nook,
     * and repeats its signaling Hello, so that partner hears the live call (and, later, its end) on room signaling.
     */
    @Test
    fun anInvitedCallWaitsLongerAndRepeatsItsHelloForAPartnerWhoOpensNook() = runTest {
        val world = world()
        var closed = true
        world.a.signaling.tamper = { message -> if (isHello(message) && closed) null else message }
        world.a.manager.call()
        settle()
        world.a.manager.invitationSent(world.a.placedCalls.single(), 89.seconds)
        advanceTimeBy(50.seconds)
        assertEquals("past the plain signaling wait", PeerState.Signaling, world.a.view.state)
        // Bob opens Nook: the next repeated Hello rings there.
        closed = false
        advanceTimeBy(11.seconds)
        assertTrue(world.b.view.incomingCall)
        world.b.manager.call()
        settle()
        assertConnected(world)
    }

    /** Protocol review M-B: the caller waits what is left of the invitation (capped), then cancels it. */
    @Test
    fun anInvitedCallEndsUnansweredWhenItsInvitationEndsAndCancelsIt() = runTest {
        val world = world()
        world.a.signaling.tamper = { message -> if (isHello(message)) null else message }
        world.a.manager.call()
        settle()
        val nonce = world.a.placedCalls.single()
        world.a.manager.invitationSent(nonce, 60.seconds)
        advanceTimeBy(59.seconds)
        assertEquals(PeerState.Signaling, world.a.view.state)
        assertTrue(world.a.cancelledInvitations.isEmpty())
        advanceTimeBy(2.seconds)
        assertEquals(CallEnd.NoAnswer, world.a.view.lastEnd)
        assertEquals(PeerState.Idle, world.a.view.state)
        assertEquals(listOf(nonce), world.a.cancelledInvitations)
        // A wait past the cap is capped.
        world.a.manager.call()
        settle()
        world.a.manager.invitationSent(world.a.placedCalls.last(), 10.minutes)
        advanceTimeBy(SessionTimeouts().invitedWait + 1.seconds)
        assertEquals(PeerState.Idle, world.a.view.state)
    }

    /** Protocol review M-B: a hang-up before the partner joined cancels the invitation; their ring stops for good. */
    @Test
    fun aCallerCancelStopsTheMailboxRingAndOnlyCallsGivenUpHereAreCancelled() = runTest {
        val world = world()
        world.a.signaling.tamper = { null } // Bob's Nook is closed: not even the Bye reaches it.
        world.a.manager.call()
        settle()
        val nonce = world.a.placedCalls.single()
        world.a.manager.invitationSent(nonce, 80.seconds)
        world.b.manager.ringFromMailbox(nonce, 80.seconds, SENT_AT)
        settle()
        assertTrue(world.b.view.incomingCall)
        world.a.manager.hangup()
        settle()
        assertEquals(listOf(nonce), world.a.cancelledInvitations)
        world.b.manager.cancelMailboxRing(nonce)
        settle()
        assertFalse(world.b.view.incomingCall)
        world.b.manager.ringFromMailbox(nonce, 70.seconds, SENT_AT)
        settle()
        assertFalse("a cancelled call never rings again", world.b.view.incomingCall)
        // A cancel that arrives before its invitation keeps the invitation from ringing.
        val early = SessionNonce.random(SeededRandomSource(81))
        world.b.manager.cancelMailboxRing(early)
        world.b.manager.ringFromMailbox(early, 70.seconds, SENT_AT)
        settle()
        assertFalse(world.b.view.incomingCall)
        assertTrue(world.b.manager.hasEnded(early))
        // A call the partner declined, or one that connected, is never cancelled.
        world.a.signaling.tamper = { it }
        world.a.manager.call()
        settle()
        assertTrue(world.b.view.incomingCall)
        world.b.manager.decline()
        settle()
        assertEquals(CallEnd.PartnerDeclined, world.a.view.lastEnd)
        connect(world, world.a, world.b)
        world.a.manager.hangup()
        settle()
        assertEquals(listOf(nonce), world.a.cancelledInvitations)
    }

    /** Protocol review M1: a call given up before its invitation reached a broker still cancels it. */
    @Test
    fun aHangUpBeforeTheInvitationWasTakenStillCancelsIt() = runTest {
        val world = world()
        world.a.signaling.tamper = { null }
        world.a.manager.call()
        settle()
        val nonce = world.a.placedCalls.single()
        world.a.manager.hangup()
        settle()
        world.a.manager.invitationSent(nonce, 80.seconds) // The broker took it only now.
        settle()
        assertEquals(listOf(nonce), world.a.cancelledInvitations)
        assertEquals(PeerState.Idle, world.a.view.state)
    }

    /** Protocol review M2: replacing a mailbox ring never shows "not ringing" in between. */
    @Test
    fun aReplacedMailboxRingNeverStopsRingingInBetween() = runTest {
        val world = world()
        world.b.slowTrust = true
        world.b.manager.ringFromMailbox(SessionNonce.random(SeededRandomSource(85)), 80.seconds, SENT_AT)
        settle()
        val seen = ArrayList<Boolean>()
        val watch = backgroundScope.launch { world.b.manager.view.collect { seen += it.incomingCall } }
        world.b.manager.ringFromMailbox(SessionNonce.random(SeededRandomSource(86)), 80.seconds, SENT_AT + 1)
        settle()
        watch.cancel()
        assertTrue("$seen", seen.all { it })
    }

    /** Protocol review L1 and L2: repeats of the ringing Hello keep the mailbox ring's end; a ring is capped. */
    @Test
    fun aMailboxRingKeepsItsEndWhenTheCallersHelloRepeats() = runTest {
        val world = world()
        world.a.signaling.tamper = { message -> if (isHello(message)) null else message }
        world.a.manager.call()
        settle()
        val nonce = world.a.placedCalls.single()
        world.b.manager.ringFromMailbox(nonce, 20.seconds, SENT_AT)
        world.a.manager.invitationSent(nonce, 85.seconds)
        settle()
        world.a.signaling.tamper = { it } // Bob opened Nook: Alice's repeats reach him now.
        advanceTimeBy(15.seconds)
        assertTrue(world.b.view.incomingCall)
        advanceTimeBy(6.seconds)
        assertFalse("the ring ends with its invitation", world.b.view.incomingCall)
        // A claimed lifetime past the cap rings only for the cap.
        world.b.manager.ringFromMailbox(SessionNonce.random(SeededRandomSource(87)), 10.minutes, SENT_AT + 2)
        settle()
        assertTrue(world.b.view.incomingCall)
        advanceTimeBy(SessionTimeouts().invitedWait)
        assertFalse(world.b.view.incomingCall)
    }

    /**
     * Protocol review H1: the invited caller is the offerer and the partner calls back between its Hello repeats,
     * after the glare window. The offerer says Hello again, so the partner adopts its call and both connect.
     */
    @Test
    fun anInvitedOffererResolvesACallBackBetweenItsRepeats() = runTest {
        val world = world()
        val (caller, callee) = world.offerer to world.answerer
        var closed = true
        caller.signaling.tamper = { message -> if (isHello(message) && closed) null else message }
        caller.manager.call()
        settle()
        caller.manager.invitationSent(caller.placedCalls.single(), 85.seconds)
        advanceTimeBy(44.seconds)
        closed = false
        callee.manager.call() // Between the repeats at about 41 s and 51 s.
        advanceTimeBy(5.seconds)
        runCurrent()
        assertConnected(world)
    }

    /** Protocol review L-A: a newer mailbox invitation replaces an older one still ringing; an older one never does. */
    @Test
    fun aNewerMailboxInvitationReplacesAnOlderOne() = runTest {
        val world = world()
        val first = SessionNonce.random(SeededRandomSource(82))
        val second = SessionNonce.random(SeededRandomSource(83))
        val stale = SessionNonce.random(SeededRandomSource(84))
        world.b.manager.ringFromMailbox(first, 80.seconds, SENT_AT)
        settle()
        world.b.manager.ringFromMailbox(second, 80.seconds, SENT_AT + 5_000)
        settle()
        world.b.manager.ringFromMailbox(stale, 80.seconds, SENT_AT + 1_000)
        settle()
        world.b.manager.cancelMailboxRing(first)
        world.b.manager.cancelMailboxRing(stale)
        settle()
        assertTrue("the newest still rings", world.b.view.incomingCall)
        world.b.manager.cancelMailboxRing(second)
        settle()
        assertFalse(world.b.view.incomingCall)
    }

    /**
     * Protocol review M-A: the partner calls back while an invited call still repeats its Hello, later than the glare
     * window. Both phones see a current call from the other and resolve glare the same way, so they connect.
     */
    @Test
    fun aCallBackDuringAnInvitedWaitResolvesAsGlareOnBothPhones() = runTest {
        val world = world()
        var closed = true
        world.a.signaling.tamper = { message -> if (isHello(message) && closed) null else message }
        world.a.manager.call()
        settle()
        world.a.manager.invitationSent(world.a.placedCalls.single(), 85.seconds)
        advanceTimeBy(40.seconds)
        // Bob opens Nook and calls before Alice's next repeat reaches him.
        closed = false
        world.b.manager.call()
        advanceTimeBy(20.seconds)
        runCurrent()
        assertConnected(world)
    }

    /**
     * Protocol review L3: an invited answerer adopts the partner's later call, which then ends before connecting. It
     * returns to its own invitation's deadline (not the glare's 45 s), ends unanswered there and cancels it.
     */
    @Test
    fun aWithdrawnGlareReturnsToTheInvitationsDeadline() = runTest {
        val world = world()
        val (caller, partner) = world.answerer to world.offerer
        caller.signaling.tamper = { null } // Nothing from the caller reaches the partner.
        caller.manager.call()
        settle()
        val nonce = caller.placedCalls.single()
        caller.manager.invitationSent(nonce, 60.seconds)
        advanceTimeBy(40.seconds)
        partner.manager.call() // Later than the glare window: the invited caller adopts it.
        advanceTimeBy(3.seconds)
        partner.manager.hangup() // Its Bye withdraws the adoption.
        advanceTimeBy(10.seconds)
        assertEquals(PeerState.Signaling, caller.view.state)
        advanceTimeBy(10.seconds)
        assertEquals(CallEnd.NoAnswer, caller.view.lastEnd)
        assertEquals(listOf(nonce), caller.cancelledInvitations)
    }

    /** Protocol review L-I: an answerer whose join Hello was lost sends it again when the caller repeats its own. */
    @Test
    fun aLostJoinIsSentAgainWhenTheInvitedCallerRepeatsItsHello() = runTest {
        val world = world()
        // The caller offers once it hears the join, so only a lost join leaves the call stuck.
        val (caller, callee) = world.offerer to world.answerer
        var closed = true
        caller.signaling.tamper = { message -> if (isHello(message) && closed) null else message }
        caller.manager.call()
        settle()
        val nonce = caller.placedCalls.single()
        caller.manager.invitationSent(nonce, 85.seconds)
        callee.manager.ringFromMailbox(nonce, 80.seconds, SENT_AT)
        settle()
        var lost = 0
        callee.signaling.tamper = { message -> if (isHello(message) && lost++ == 0) null else message }
        callee.manager.call()
        settle()
        assertEquals(PeerState.Signaling, caller.view.state)
        closed = false
        advanceTimeBy(15.seconds)
        runCurrent()
        assertConnected(world)
    }

    @Test
    fun anInvitationWithNoTimeLeftNeverRings() = runTest {
        val world = world()
        world.b.manager.ringFromMailbox(SessionNonce.random(SeededRandomSource(78)), Duration.ZERO, SENT_AT)
        settle()
        assertFalse(world.b.view.incomingCall)
        // And one with little left rings only for that long.
        world.b.manager.ringFromMailbox(SessionNonce.random(SeededRandomSource(79)), 5.seconds, SENT_AT)
        settle()
        assertTrue(world.b.view.incomingCall)
        advanceTimeBy(6.seconds)
        assertFalse(world.b.view.incomingCall)
    }

    /** Protocol review M2: a quiet session gives way to a mailbox invitation, which then rings for its own time. */
    @Test
    fun aQuietSessionGivesWayToAMailboxInvitation() = runTest {
        val world = world()
        world.a.signaling.tamper = { null } // Bob's Nook is closed.
        world.a.manager.connectRoom()
        settle()
        assertEquals(PeerState.Signaling, world.a.manager.room.value.state)
        world.a.manager.ringFromMailbox(SessionNonce.random(SeededRandomSource(80)), 45.seconds, SENT_AT)
        settle()
        assertTrue(world.a.view.incomingCall)
        assertEquals(PeerState.Idle, world.a.manager.room.value.state)
        advanceTimeBy(46.seconds)
        assertFalse("the ring ends on time", world.a.view.incomingCall)
    }

    @Test
    fun aMailboxInvitationNeverRingsWhenCallsAreNotAllowed() = runTest {
        val world = world()
        world.b.allowed = false
        world.b.manager.ringFromMailbox(SessionNonce.random(SeededRandomSource(77)), 45.seconds, SENT_AT)
        settle()
        assertFalse(world.b.view.incomingCall)
    }

    @Test
    fun eitherPhoneCanCallAndBothConnectThenHangUp() {
        for (callerIsA in listOf(true, false)) {
            runTest {
                val world = world()
                val (caller, callee) = if (callerIsA) world.a to world.b else world.b to world.a
                connect(world, caller, callee)
                world.both.forEach { phone ->
                    assertFalse(phone.view.incomingCall)
                    assertEquals(PathKind.Direct, phone.view.path)
                    assertNotNull(phone.view.connectedAtMillis)
                    assertEquals(true, phone.view.partner?.microphoneOn)
                    assertFalse(phone.view.securityAlert)
                    assertEquals(1, phone.engine.opened)
                    assertTrue(phone.connection.receivingOn)
                    assertTrue(phone.connection.microphone)
                }
                // No stray timer may end a healthy call.
                advanceTimeBy(10.minutes)
                runCurrent()
                assertConnected(world)

                caller.manager.hangup()
                settle()
                assertEquals(PeerState.Idle, caller.view.state)
                assertEquals(CallEnd.YouHungUp, caller.view.lastEnd)
                assertEquals(PeerState.Idle, callee.view.state)
                assertEquals(CallEnd.PartnerHungUp, callee.view.lastEnd)
                assertTrue(world.network.connections.all { it.closed })
            }
        }
    }

    @Test
    fun eachPhoneSeesOnlyTheFeatureBitsThePartnerAnnouncedForThatSession() = runTest {
        val world = world(aFeatures = ProtocolFeatures.SHARED_SYNC)
        assertNull(world.b.manager.partnerFeatures.value)
        connect(world, world.a, world.b)
        val seenByB = checkNotNull(world.b.manager.partnerFeatures.value)
        val seenByA = checkNotNull(world.a.manager.partnerFeatures.value)
        assertTrue(ProtocolFeatures.has(seenByB.features, ProtocolFeatures.SHARED_SYNC))
        assertFalse(ProtocolFeatures.has(seenByA.features, ProtocolFeatures.SHARED_SYNC))
        assertEquals(world.b.manager.link.value?.epoch, seenByB.epoch)

        world.a.manager.hangup()
        settle()
        // The bits belong to the session: a later session must announce them again.
        world.both.forEach { assertNull(it.manager.partnerFeatures.value) }
    }

    @Test
    fun aMinorOnePartnerNeverReceivesTheLongCapsAndAMinorTwoPairExchangesBits32To63() = runTest {
        // ADR-107: bit 40 stands for a future extension feature; both phones claim it in their local bits.
        val extension = 1L shl EXTENSION_SAMPLE_BIT
        val features = ProtocolFeatures.SHARED_SYNC or extension
        for (bMinor in listOf(1, ProtocolVersion.MINOR)) {
            val world = world(aFeatures = features, bFeatures = features, bMinor = bMinor)
            val sealed = recordSealedControl(world)
            connect(world, world.a, world.b)
            val caps = { phone: Phone -> capsPlaintextSize(sealed.getValue(phone.engine)) }
            val seenByA = checkNotNull(world.a.manager.partnerFeatures.value).features
            val seenByB = checkNotNull(world.b.manager.partnerFeatures.value).features
            assertEquals(bMinor, checkNotNull(world.a.manager.link.value).partnerMinor)
            assertTrue("bits 0 to 31 always arrive", ProtocolFeatures.has(seenByA, ProtocolFeatures.SHARED_SYNC))
            assertTrue("bits 0 to 31 always arrive", ProtocolFeatures.has(seenByB, ProtocolFeatures.SHARED_SYNC))
            if (bMinor == 1) {
                // The minor-1 phone sees exactly the short form on the wire, and nothing of bits 32 to 63.
                assertEquals(ControlCodec.CAPS_SIZE, caps(world.a))
                assertEquals(ControlCodec.CAPS_SIZE, caps(world.b))
                assertFalse(ProtocolFeatures.has(seenByB, extension))
                assertFalse(ProtocolFeatures.has(seenByA, extension))
            } else {
                assertEquals(ControlCodec.CAPS_EXTENDED_SIZE, caps(world.a))
                assertEquals(ControlCodec.CAPS_EXTENDED_SIZE, caps(world.b))
                assertTrue(ProtocolFeatures.has(seenByB, extension))
                assertTrue(ProtocolFeatures.has(seenByA, extension))
            }
            world.a.manager.hangup()
            settle()
        }
    }

    @Test
    fun aMinorAboveThisBuildsOrBelowZeroIsRefusedWhenTheManagerIsBuilt() = runTest {
        // ADR-107 item 7: the minor seam only ever models an older build; a misconfiguration fails at wiring time,
        // not halfway through a handshake on the session loop.
        val (signaling, _) = FakeSignaling.pair()
        listOf(-1, ProtocolVersion.MINOR + 1).forEach { minor ->
            val refused = runCatching { Phone(backgroundScope, this, signaling, FakeNetwork(), 1, 2, minor = minor) }
            assertTrue("minor $minor", refused.exceptionOrNull() is IllegalArgumentException)
        }
        (0..ProtocolVersion.MINOR).forEach { minor ->
            assertNotNull(Phone(backgroundScope, this, signaling, FakeNetwork(), 1, 2, minor = minor).manager)
        }
    }

    /** The sizes of each sender's sealed control frames, in order; frames pass unchanged. */
    private fun recordSealedControl(world: World): Map<FakeRtcEngine, List<Int>> {
        val sealed = HashMap<FakeRtcEngine, MutableList<Int>>()
        world.network.onFrame = { from, channel, frame ->
            if (channel == SessionChannel.Control && frame[0].toInt() and LOW_NIBBLE == SEALED) {
                sealed.getOrPut(from.engine) { ArrayList() } += frame.size
            }
            frame
        }
        return sealed
    }

    /**
     * The plaintext size of a sender's Caps, its second sealed control frame after Ready. Ready's plaintext is one
     * byte, so the sealing overhead is Ready's frame size less one.
     */
    private fun capsPlaintextSize(sizes: List<Int>): Int = sizes[1] - (sizes[0] - 1)

    @Test
    fun watchPayloadsFlowBetweenPhonesThatBothAnnouncedWatch() = runTest {
        val world = world(aFeatures = ProtocolFeatures.WATCH, bFeatures = ProtocolFeatures.WATCH)
        val toB = mutableListOf<WatchInbound>()
        backgroundScope.launch { world.b.manager.watchInbound.collect { toB += it } }
        openRoom(world)
        val epoch = world.a.epoch()
        assertEquals(ChatSend.Sent, world.a.manager.sendWatch(epoch, byteArrayOf(9, 8)))
        runCurrent()
        assertEquals(listOf(listOf<Byte>(9, 8)), toB.map { it.payload.toList() })
        assertEquals(world.b.epoch(), toB.single().epoch)
        assertEquals("payloads are redacted", "WatchInbound(${world.b.epoch()}, size=2)", toB.single().toString())
        assertEquals(ChatSend.Closed, world.a.manager.sendWatch(epoch, ByteArray(0)))
        assertEquals(ChatSend.Closed, world.a.manager.sendWatch(epoch, ByteArray(WatchTransport.WATCH_PAYLOAD_MAX + 1)))
        assertEquals(ChatSend.Closed, world.a.manager.sendWatch(epoch + 1, byteArrayOf(1)))
    }

    @Test
    fun watchIsNeverSentToAPartnerThatDidNotAnnounceIt() = runTest {
        val world = world(aFeatures = ProtocolFeatures.WATCH)
        openRoom(world)
        assertEquals(ChatSend.Closed, world.a.manager.sendWatch(world.a.epoch(), byteArrayOf(1)))
        assertEquals(ChatSend.Closed, world.b.manager.sendWatch(world.b.epoch(), byteArrayOf(1)))
        world.both.forEach { assertNotNull("the session stays up", it.manager.link.value) }
    }

    @Test
    fun overlayPayloadsFlowBetweenPhonesThatBothAnnouncedTheOverlay() = runTest {
        // ADR-090: live reactions ride the overlay channel, opened under its own keys and sliding window.
        val world = world(aFeatures = ProtocolFeatures.OVERLAY, bFeatures = ProtocolFeatures.OVERLAY)
        val toB = mutableListOf<OverlayInbound>()
        backgroundScope.launch { world.b.manager.overlayInbound.collect { toB += it } }
        openRoom(world)
        val epoch = world.a.epoch()
        assertEquals(ChatSend.Sent, world.a.manager.sendOverlay(epoch, byteArrayOf(1, 1, 50)))
        runCurrent()
        assertEquals(listOf(listOf<Byte>(1, 1, 50)), toB.map { it.payload.toList() })
        assertEquals(world.b.epoch(), toB.single().epoch)
        assertEquals("payloads are redacted", "OverlayInbound(${world.b.epoch()}, size=3)", toB.single().toString())
        assertEquals(ChatSend.Closed, world.a.manager.sendOverlay(epoch, ByteArray(0)))
        assertEquals(
            ChatSend.Closed,
            world.a.manager.sendOverlay(epoch, ByteArray(OverlayTransport.OVERLAY_PAYLOAD_MAX + 1)),
        )
        assertEquals(ChatSend.Closed, world.a.manager.sendOverlay(epoch + 1, byteArrayOf(1)))
        world.both.forEach { assertNotNull("the session stays up", it.manager.link.value) }
    }

    @Test
    fun theLongestOnScreenLineCrossesTheOverlayAndBit32ReachesThePartner() = runTest {
        // ADR-113: bit 32 rides the minor-2 Caps extension, and a 122-byte line fits the session's payload bound.
        val features = ProtocolFeatures.OVERLAY or ProtocolFeatures.OVERLAY_TEXT
        val world = world(aFeatures = features, bFeatures = features)
        val toB = mutableListOf<OverlayInbound>()
        backgroundScope.launch { world.b.manager.overlayInbound.collect { toB += it } }
        openRoom(world)
        val announced = checkNotNull(world.b.manager.partnerFeatures.value).features
        assertTrue("bit 32 arrived", ProtocolFeatures.has(announced, ProtocolFeatures.OVERLAY_TEXT))
        val line = byteArrayOf(2, 120) + ByteArray(120) { 'a'.code.toByte() }
        assertEquals(ChatSend.Sent, world.a.manager.sendOverlay(world.a.epoch(), line))
        runCurrent()
        assertEquals(line.toList(), toB.single().payload.toList())
        world.both.forEach { assertNotNull("the session stays up", it.manager.link.value) }
    }

    @Test
    fun theOverlayIsNeverSentToAPartnerThatDidNotAnnounceIt() = runTest {
        val world = world(aFeatures = ProtocolFeatures.OVERLAY)
        openRoom(world)
        assertEquals(ChatSend.Closed, world.a.manager.sendOverlay(world.a.epoch(), byteArrayOf(1, 1, 0)))
        assertEquals(ChatSend.Closed, world.b.manager.sendOverlay(world.b.epoch(), byteArrayOf(1, 1, 0)))
        world.both.forEach { assertNotNull("the session stays up", it.manager.link.value) }
    }

    @Test
    fun overlayFromAPartnerThatNeverAnnouncedItIsASecurityFailure() = runTest {
        // As for Watch and Stream mode: B speaks the overlay but its Caps leave the bit out; A must not take it.
        val world = world(
            aFeatures = ProtocolFeatures.OVERLAY,
            bFeatures = ProtocolFeatures.OVERLAY,
            bAnnounced = 0,
        )
        openRoom(world)
        assertEquals(ChatSend.Sent, world.b.manager.sendOverlay(world.b.epoch(), byteArrayOf(1, 1, 0)))
        settle()
        assertTrue(world.a.manager.room.value.securityAlert)
        assertNull(world.a.manager.link.value)
    }

    @Test
    fun theSessionCapsOverlayFramesWhateverItsCallersAsk() = runTest {
        // ADR-090: a flood from this phone's own code stops at the session's bucket, never at the partner.
        val world = world(aFeatures = ProtocolFeatures.OVERLAY, bFeatures = ProtocolFeatures.OVERLAY)
        val toB = mutableListOf<OverlayInbound>()
        backgroundScope.launch { world.b.manager.overlayInbound.collect { toB += it } }
        openRoom(world)
        val epoch = world.a.epoch()
        val sent = (0 until 100).count { world.a.manager.sendOverlay(epoch, byteArrayOf(1, 1, 0)) == ChatSend.Sent }
        runCurrent()
        assertEquals(OverlayTransport.OVERLAY_BURST, sent)
        assertTrue("the partner's queue is bounded", toB.size <= OverlayTransport.OVERLAY_INBOUND_CAPACITY)
        world.both.forEach { assertNotNull("the session stays up", it.manager.link.value) }
    }

    @Test
    fun aClosedOverlayChannelStopsReactionsButNeitherChatNorTheSession() = runTest {
        val world = world(aFeatures = ProtocolFeatures.OVERLAY, bFeatures = ProtocolFeatures.OVERLAY)
        openRoom(world)
        val epoch = world.a.epoch()
        world.a.connection.closeChannel(SessionChannel.Overlay)
        runCurrent()
        assertEquals("the reactions layer is told", epoch, world.a.manager.overlayClosed.value)
        assertEquals(ChatSend.Closed, world.a.manager.sendOverlay(epoch, byteArrayOf(1, 1, 0)))
        assertEquals(ChatSend.Sent, world.a.manager.sendChat(epoch, byteArrayOf(1)))
        assertEquals(PeerState.Connected, world.a.manager.room.value.state)
        assertNotNull(world.a.manager.link.value)
    }

    @Test
    fun aForgedOverlayFrameEndsTheSessionAsASecurityFailure() = runTest {
        // Fail closed (ADR-090 item 3): the lossy channel is authenticated like every other.
        val world = world(aFeatures = ProtocolFeatures.OVERLAY, bFeatures = ProtocolFeatures.OVERLAY)
        openRoom(world)
        world.network.inject(world.b.engine, SessionChannel.Overlay, ByteArray(64) { 1 })
        settle()
        assertTrue(world.b.manager.room.value.securityAlert)
        assertNull(world.b.manager.link.value)
    }

    @Test
    fun aReplayedOverlayFrameEndsTheSessionAsASecurityFailure() = runTest {
        // ADR-090 item 3: the overlay's sliding window refuses a frame it has already opened.
        val world = world(aFeatures = ProtocolFeatures.OVERLAY, bFeatures = ProtocolFeatures.OVERLAY)
        val toB = mutableListOf<OverlayInbound>()
        backgroundScope.launch { world.b.manager.overlayInbound.collect { toB += it } }
        var captured: ByteArray? = null
        world.network.onFrame = { _, channel, frame ->
            if (channel == SessionChannel.Overlay) captured = frame.copyOf()
            frame
        }
        openRoom(world)
        assertEquals(ChatSend.Sent, world.a.manager.sendOverlay(world.a.epoch(), byteArrayOf(1, 1, 0)))
        runCurrent()
        assertEquals(1, toB.size)
        world.network.inject(world.b.engine, SessionChannel.Overlay, checkNotNull(captured))
        settle()
        assertEquals(1, toB.size)
        assertTrue(world.b.manager.room.value.securityAlert)
        assertNull(world.b.manager.link.value)
    }

    @Test
    fun overlayFramesOutOfOrderInsideTheWindowAreAccepted() = runTest {
        // The channel is unordered: a later frame may overtake an earlier one, and both still open.
        val world = world(aFeatures = ProtocolFeatures.OVERLAY, bFeatures = ProtocolFeatures.OVERLAY)
        val toB = mutableListOf<OverlayInbound>()
        backgroundScope.launch { world.b.manager.overlayInbound.collect { toB += it } }
        val held = ArrayList<ByteArray>()
        world.network.onFrame = { _, channel, frame ->
            if (channel == SessionChannel.Overlay) {
                held += frame
                null
            } else {
                frame
            }
        }
        openRoom(world)
        val epoch = world.a.epoch()
        assertEquals(ChatSend.Sent, world.a.manager.sendOverlay(epoch, byteArrayOf(1, 1, 1)))
        assertEquals(ChatSend.Sent, world.a.manager.sendOverlay(epoch, byteArrayOf(1, 2, 2)))
        runCurrent()
        assertEquals(2, held.size)
        held.reversed().forEach { world.network.inject(world.b.engine, SessionChannel.Overlay, it) }
        runCurrent()
        assertEquals(listOf(listOf<Byte>(1, 2, 2), listOf<Byte>(1, 1, 1)), toB.map { it.payload.toList() })
        assertFalse(world.b.manager.room.value.securityAlert)
        assertNotNull(world.b.manager.link.value)
    }

    @Test
    fun overlayToAPhoneThatDoesNotSpeakItIsASecurityFailure() = runTest {
        // The second half of the agreement: A's Caps claim the bit but A itself has no overlay; B's frame is refused.
        val world = world(aFeatures = 0, aAnnounced = ProtocolFeatures.OVERLAY, bFeatures = ProtocolFeatures.OVERLAY)
        openRoom(world)
        assertEquals(ChatSend.Sent, world.b.manager.sendOverlay(world.b.epoch(), byteArrayOf(1, 1, 0)))
        settle()
        assertTrue(world.a.manager.room.value.securityAlert)
        assertNull(world.a.manager.link.value)
    }

    @Test
    fun aClosedOverlayNeverHidesAFrameThePartnerHadNoRightToSend() = runTest {
        // Security review L1: agreement first, as for the stream channel; closing never turns an attack into a drop.
        val world = world(aFeatures = ProtocolFeatures.OVERLAY, bFeatures = ProtocolFeatures.OVERLAY, bAnnounced = 0)
        openRoom(world)
        world.a.connection.closeChannel(SessionChannel.Overlay)
        runCurrent()
        assertFalse(world.a.manager.room.value.securityAlert)
        world.network.inject(world.a.engine, SessionChannel.Overlay, ByteArray(64) { 1 })
        settle()
        assertTrue(world.a.manager.room.value.securityAlert)
        assertNull(world.a.manager.link.value)
    }

    @Test
    fun anOverlayFrameBeforeCapsIsDroppedUnopenedAndLaterFramesStillOpen() = runTest {
        // ADR-090: nothing is kept before Caps and no counter moves, so the next frame is inside the window.
        val world = world(aFeatures = ProtocolFeatures.OVERLAY, bFeatures = ProtocolFeatures.OVERLAY)
        val toA = mutableListOf<OverlayInbound>()
        backgroundScope.launch { world.a.manager.overlayInbound.collect { toA += it } }
        val held = holdCapsFrom(world, world.b)
        wantRooms(world.b)
        world.a.manager.connectRoom()
        settle()
        assertNotNull("A has B's Ready", world.a.manager.link.value)
        assertEquals(ChatSend.Sent, world.b.manager.sendOverlay(world.b.epoch(), byteArrayOf(1, 1, 1)))
        runCurrent()
        assertTrue("dropped while Caps is unknown", toA.isEmpty())
        world.network.onFrame = { _, _, frame -> frame }
        held.toList().forEach { world.network.inject(world.a.engine, SessionChannel.Control, it) }
        runCurrent()
        assertEquals(ChatSend.Sent, world.b.manager.sendOverlay(world.b.epoch(), byteArrayOf(1, 2, 2)))
        runCurrent()
        assertEquals(listOf(listOf<Byte>(1, 2, 2)), toA.map { it.payload.toList() })
        assertFalse(world.a.manager.room.value.securityAlert)
        world.both.forEach { assertNotNull("the session stays up", it.manager.link.value) }
    }

    @Test
    fun overlayBeforeCapsFromAPartnerWhoseCapsLackItIsASecurityFailure() = runTest {
        // Security review L1: the early frames are judged when Caps arrives, as kept stream frames are.
        val world = world(aFeatures = ProtocolFeatures.OVERLAY, bFeatures = ProtocolFeatures.OVERLAY, bAnnounced = 0)
        val held = holdCapsFrom(world, world.b)
        wantRooms(world.b)
        world.a.manager.connectRoom()
        settle()
        assertEquals(ChatSend.Sent, world.b.manager.sendOverlay(world.b.epoch(), byteArrayOf(1, 1, 0)))
        runCurrent()
        assertFalse("not judged while Caps is unknown", world.a.manager.room.value.securityAlert)
        world.network.onFrame = { _, _, frame -> frame }
        held.toList().forEach { world.network.inject(world.a.engine, SessionChannel.Control, it) }
        settle()
        assertTrue(world.a.manager.room.value.securityAlert)
        assertNull(world.a.manager.link.value)
    }

    @Test
    fun locationPayloadsFlowBetweenPhonesThatBothAnnouncedLocation() = runTest {
        // ADR-106: the location channel carries traffic, sealed under its own keys and sliding window.
        val world = world(aFeatures = ProtocolFeatures.LOCATION, bFeatures = ProtocolFeatures.LOCATION)
        val toB = mutableListOf<LocationInbound>()
        backgroundScope.launch { world.b.manager.locationInbound.collect { toB += it } }
        openRoom(world)
        val epoch = world.a.epoch()
        val payload = ByteArray(LocationTransport.LOCATION_PAYLOAD_SIZE) { it.toByte() }
        assertEquals(ChatSend.Sent, world.a.manager.sendLocation(epoch, payload))
        runCurrent()
        assertArrayEquals(payload, toB.single().payload)
        assertEquals("payloads are redacted", "LocationInbound(${world.b.epoch()}, size=64)", toB.single().toString())
        assertEquals("one size only", ChatSend.Closed, world.a.manager.sendLocation(epoch, ByteArray(63)))
        assertEquals(ChatSend.Closed, world.a.manager.sendLocation(epoch + 1, payload))
        world.both.forEach { assertNotNull("the session stays up", it.manager.link.value) }
    }

    @Test
    fun locationIsNeverSentToAnOlderPartnerWithoutTheBit() = runTest {
        // ADR-106: a partner that did not announce bit 31 never receives a location message, either way.
        val world = world(aFeatures = ProtocolFeatures.LOCATION)
        var frames = 0
        world.network.onFrame = { _, channel, frame ->
            if (channel == SessionChannel.Location) frames++
            frame
        }
        openRoom(world)
        val payload = ByteArray(LocationTransport.LOCATION_PAYLOAD_SIZE)
        assertEquals(ChatSend.Closed, world.a.manager.sendLocation(world.a.epoch(), payload))
        assertEquals(ChatSend.Closed, world.b.manager.sendLocation(world.b.epoch(), payload))
        runCurrent()
        assertEquals("nothing crossed the location channel", 0, frames)
        world.both.forEach { assertNotNull("the session stays up", it.manager.link.value) }
    }

    @Test
    fun locationFromAPartnerThatNeverAnnouncedItIsASecurityFailure() = runTest {
        val world = world(
            aFeatures = ProtocolFeatures.LOCATION,
            bFeatures = ProtocolFeatures.LOCATION,
            bAnnounced = 0,
        )
        openRoom(world)
        val payload = ByteArray(LocationTransport.LOCATION_PAYLOAD_SIZE)
        assertEquals(ChatSend.Sent, world.b.manager.sendLocation(world.b.epoch(), payload))
        settle()
        assertTrue(world.a.manager.room.value.securityAlert)
        assertNull(world.a.manager.link.value)
    }

    @Test
    fun aReplayedLocationFrameEndsTheSessionAsASecurityFailure() = runTest {
        // PROTOCOL.md section 4 (ADR-106 item 6): a replay on the location channel is an attack, as on the overlay.
        val world = world(aFeatures = ProtocolFeatures.LOCATION, bFeatures = ProtocolFeatures.LOCATION)
        val toB = mutableListOf<LocationInbound>()
        backgroundScope.launch { world.b.manager.locationInbound.collect { toB += it } }
        var captured: ByteArray? = null
        world.network.onFrame = { _, channel, frame ->
            if (channel == SessionChannel.Location) captured = frame.copyOf()
            frame
        }
        openRoom(world)
        val payload = ByteArray(LocationTransport.LOCATION_PAYLOAD_SIZE)
        assertEquals(ChatSend.Sent, world.a.manager.sendLocation(world.a.epoch(), payload))
        runCurrent()
        assertEquals(1, toB.size)
        world.network.inject(world.b.engine, SessionChannel.Location, checkNotNull(captured))
        settle()
        assertEquals(1, toB.size)
        assertTrue(world.b.manager.room.value.securityAlert)
        assertNull(world.b.manager.link.value)
    }

    @Test
    fun theSessionCapsLocationFramesAndAClosedChannelStopsOnlyLocation() = runTest {
        val world = world(aFeatures = ProtocolFeatures.LOCATION, bFeatures = ProtocolFeatures.LOCATION)
        openRoom(world)
        val epoch = world.a.epoch()
        val payload = ByteArray(LocationTransport.LOCATION_PAYLOAD_SIZE)
        val sent = (0 until 50).count { world.a.manager.sendLocation(epoch, payload) == ChatSend.Sent }
        assertEquals(LocationTransport.LOCATION_BURST, sent)
        world.a.connection.closeChannel(SessionChannel.Location)
        runCurrent()
        assertEquals("the location layer is told", epoch, world.a.manager.locationClosed.value)
        assertEquals(ChatSend.Closed, world.a.manager.sendLocation(epoch, payload))
        assertEquals(ChatSend.Sent, world.a.manager.sendChat(epoch, byteArrayOf(1)))
        assertNotNull(world.a.manager.link.value)
    }

    /** Lets [sender]'s Ready pass and holds its later sealed control frames (Caps first) until the test injects. */
    private fun holdCapsFrom(world: World, sender: Phone): ArrayList<ByteArray> {
        val held = ArrayList<ByteArray>()
        var sealed = 0
        world.network.onFrame = { from, channel, frame ->
            val sealedControl = channel == SessionChannel.Control && frame[0].toInt() and LOW_NIBBLE == SEALED
            if (from.engine === sender.engine && sealedControl && sealed++ > 0) {
                held += frame
                null
            } else {
                frame
            }
        }
        return held
    }

    @Test
    fun streamPayloadsFlowBetweenPhonesThatBothAnnouncedStreamMode() = runTest {
        val both = ProtocolFeatures.WATCH or ProtocolFeatures.WATCH_STREAM
        val world = world(aFeatures = both, bFeatures = both)
        val toB = mutableListOf<StreamInbound>()
        backgroundScope.launch { world.b.manager.streamInbound.collect { toB += it } }
        openRoom(world)
        val epoch = world.a.epoch()
        val largest = ByteArray(WatchTransport.STREAM_PAYLOAD_MAX) { it.toByte() }
        assertEquals(ChatSend.Sent, world.a.manager.sendStream(epoch, byteArrayOf(4, 2)))
        advanceTimeBy(1.seconds) // The pacing refills (ADR-080).
        runCurrent()
        assertEquals(ChatSend.Sent, world.a.manager.sendStream(epoch, largest))
        runCurrent()
        assertEquals(listOf(listOf<Byte>(4, 2), largest.toList()), toB.map { it.plaintext.toList() })
        assertEquals("payloads are redacted", "StreamInbound(${world.b.epoch()}, size=2)", toB.first().toString())
        assertEquals(ChatSend.Closed, world.a.manager.sendStream(epoch, ByteArray(0)))
        assertEquals(
            ChatSend.Closed,
            world.a.manager.sendStream(epoch, ByteArray(WatchTransport.STREAM_PAYLOAD_MAX + 1))
        )
        assertEquals(ChatSend.Closed, world.a.manager.sendStream(epoch + 1, byteArrayOf(1)))
        world.both.forEach { assertNotNull("the session stays up", it.manager.link.value) }
    }

    @Test
    fun aQuietSessionPacesTheFilmBelowThePath() = runTest {
        // ADR-080: without a call, the film is still paced, so the watch messages and ICE consent checks that share
        // the path are never stuck behind it. Before any statistics, the quiet floor: one full frame a burst.
        val both = ProtocolFeatures.WATCH or ProtocolFeatures.WATCH_STREAM
        val world = world(aFeatures = both, bFeatures = both)
        openRoom(world)
        world.a.manager.setStreaming(true)
        runCurrent()
        val epoch = world.a.epoch()
        val frame = ByteArray(WatchTransport.STREAM_PAYLOAD_MAX)
        var sent = 0
        while (sent < 10 && world.a.manager.sendStream(epoch, frame) == ChatSend.Sent) sent++
        assertEquals("one full frame, then the pacing holds the rest back", 1, sent)
        assertEquals(ChatSend.Busy, world.a.manager.sendStream(epoch, frame))
        assertEquals("the watch pipe is not paced", ChatSend.Sent, world.a.manager.sendWatch(epoch, byteArrayOf(1)))
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(ChatSend.Sent, world.a.manager.sendStream(epoch, frame))
        world.both.forEach { assertNotNull("the session stays up", it.manager.link.value) }
    }

    @Test
    fun theQuietBudgetFollowsTheConsentCounter() = runTest {
        // Protocol re-review: the wiring from the statistics to the film's budget (ADR-080). A fresh answer each
        // second grows it; a counter that stops backs it off; a missing counter holds the floor.
        val both = ProtocolFeatures.WATCH or ProtocolFeatures.WATCH_STREAM
        val world = world(aFeatures = both, bFeatures = both)
        world.network.pairResponses = 0
        openRoom(world)
        world.a.manager.setStreaming(true)
        runCurrent()
        val epoch = world.a.epoch()
        advanceTimeBy(20.seconds)
        runCurrent()
        val grown = framesPerSecond(world.a, epoch)
        assertTrue("fresh answers grow the budget: $grown frames/s", grown > 20)
        world.network.responsesAdvance = false
        advanceTimeBy(20.seconds)
        runCurrent()
        val stuck = framesPerSecond(world.a, epoch)
        assertTrue("no fresh answer backs it off below the floor: $stuck frames/s", stuck <= 2)
        world.network.responsesAdvance = true
        world.network.pairResponses = null
        advanceTimeBy(5.seconds)
        runCurrent()
        val missing = framesPerSecond(world.a, epoch)
        assertTrue("a missing counter never grows it: $missing frames/s", missing <= 2)
        world.both.forEach { assertNotNull("the session stays up", it.manager.link.value) }
    }

    /** Film frames this phone may send over the next second, at full size. */
    private suspend fun TestScope.framesPerSecond(phone: Phone, epoch: Int): Int {
        val frame = ByteArray(WatchTransport.STREAM_PAYLOAD_MAX)
        var sent = 0
        repeat(10) {
            while (sent < MAX_FRAMES_MEASURED && phone.manager.sendStream(epoch, frame) == ChatSend.Sent) sent++
            advanceTimeBy(100.milliseconds)
            runCurrent()
        }
        return sent
    }

    @Test
    fun streamThatOvertakesThePartnersCapsWaitsForThem() = runTest {
        // Protocol review H2: Caps rides the control stream, film bytes their own, so they may arrive first.
        val both = ProtocolFeatures.WATCH or ProtocolFeatures.WATCH_STREAM
        val world = world(aFeatures = both, bFeatures = both)
        val toA = mutableListOf<StreamInbound>()
        backgroundScope.launch { world.a.manager.streamInbound.collect { toA += it } }
        val held = ArrayList<ByteArray>()
        var sealed = 0
        // B's Ready passes; its later sealed control frames (Caps first) are held back.
        world.network.onFrame = { from, channel, frame ->
            val sealedControl = channel == SessionChannel.Control && frame[0].toInt() and LOW_NIBBLE == SEALED
            if (from.engine === world.b.engine && sealedControl && sealed++ > 0) {
                held += frame
                null
            } else {
                frame
            }
        }
        wantRooms(world.b)
        world.a.manager.connectRoom()
        settle()
        assertNotNull("A has B's Ready", world.a.manager.link.value)
        assertEquals(ChatSend.Sent, world.b.manager.sendStream(world.b.epoch(), byteArrayOf(7)))
        runCurrent()
        assertTrue("kept, not delivered", toA.isEmpty())
        assertNotNull("and not a failure", world.a.manager.link.value)
        world.network.onFrame = { _, _, frame -> frame }
        held.toList().forEach { world.network.inject(world.a.engine, SessionChannel.Control, it) }
        runCurrent()
        assertEquals(listOf<Byte>(7), toA.map { it.plaintext.single() })
        world.both.forEach { assertNotNull("the session stays up", it.manager.link.value) }
    }

    @Test
    fun streamFromAPartnerThatNeverAnnouncedStreamModeIsASecurityFailure() = runTest {
        // Security re-review M3: B implements Stream mode but its Caps leave the bit out; A must not take its frames.
        val both = ProtocolFeatures.WATCH or ProtocolFeatures.WATCH_STREAM
        val world = world(aFeatures = both, bFeatures = both, bAnnounced = ProtocolFeatures.WATCH)
        openRoom(world)
        assertEquals(ChatSend.Sent, world.b.manager.sendStream(world.b.epoch(), byteArrayOf(1)))
        settle()
        assertTrue(world.a.manager.room.value.securityAlert)
        assertNull(world.a.manager.link.value)
    }

    @Test
    fun streamFromAPartnerWhoseLateCapsLackStreamModeIsASecurityFailure() = runTest {
        // The kept frames are judged when Caps arrives (security re-review L1): without the bit, an attack.
        val both = ProtocolFeatures.WATCH or ProtocolFeatures.WATCH_STREAM
        val world = world(aFeatures = both, bFeatures = both, bAnnounced = ProtocolFeatures.WATCH)
        val held = ArrayList<ByteArray>()
        var sealed = 0
        world.network.onFrame = { from, channel, frame ->
            val sealedControl = channel == SessionChannel.Control && frame[0].toInt() and LOW_NIBBLE == SEALED
            if (from.engine === world.b.engine && sealedControl && sealed++ > 0) {
                held += frame
                null
            } else {
                frame
            }
        }
        wantRooms(world.b)
        world.a.manager.connectRoom()
        settle()
        assertEquals(ChatSend.Sent, world.b.manager.sendStream(world.b.epoch(), byteArrayOf(7)))
        runCurrent()
        assertFalse("kept while Caps is unknown", world.a.manager.room.value.securityAlert)
        world.network.onFrame = { _, _, frame -> frame }
        held.toList().forEach { world.network.inject(world.a.engine, SessionChannel.Control, it) }
        settle()
        assertTrue(world.a.manager.room.value.securityAlert)
    }

    @Test
    fun tooManyStreamFramesBeforeCapsCloseTheStreamNotTheSession() = runTest {
        // Protocol re-review M-C: a stream problem never ends the call or the session.
        val both = ProtocolFeatures.WATCH or ProtocolFeatures.WATCH_STREAM
        val world = world(aFeatures = both, bFeatures = both)
        val held = ArrayList<ByteArray>()
        var sealed = 0
        world.network.onFrame = { from, channel, frame ->
            val sealedControl = channel == SessionChannel.Control && frame[0].toInt() and LOW_NIBBLE == SEALED
            if (from.engine === world.b.engine && sealedControl && sealed++ > 0) {
                held += frame
                null
            } else {
                frame
            }
        }
        wantRooms(world.b)
        world.a.manager.connectRoom()
        settle()
        repeat(WatchTransport.MAX_EARLY_STREAM + 1) {
            assertEquals(ChatSend.Sent, world.b.manager.sendStream(world.b.epoch(), byteArrayOf(it.toByte())))
        }
        runCurrent()
        world.network.onFrame = { _, _, frame -> frame }
        held.toList().forEach { world.network.inject(world.a.engine, SessionChannel.Control, it) }
        settle()
        assertEquals(world.a.epoch(), world.a.manager.streamClosed.value)
        assertFalse(world.a.manager.room.value.securityAlert)
        world.both.forEach { assertNotNull("the session stays up", it.manager.link.value) }
        assertEquals(ChatSend.Closed, world.a.manager.sendStream(world.a.epoch(), byteArrayOf(1)))
    }

    @Test
    fun streamIsNeverSentToAPartnerThatDidNotAnnounceStreamMode() = runTest {
        val world = world(
            aFeatures = ProtocolFeatures.WATCH or ProtocolFeatures.WATCH_STREAM,
            bFeatures = ProtocolFeatures.WATCH,
        )
        openRoom(world)
        assertEquals(ChatSend.Closed, world.a.manager.sendStream(world.a.epoch(), byteArrayOf(1)))
        assertEquals(ChatSend.Closed, world.b.manager.sendStream(world.b.epoch(), byteArrayOf(1)))
        world.both.forEach { assertNotNull("the session stays up", it.manager.link.value) }
    }

    @Test
    fun servingAStreamCapsTheCallVideo() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.a.manager.setStreaming(true)
        settle()
        val capped = checkNotNull(world.a.connection.quality).videoStep
        // CALL_QUALITY.md section 4.4: the host's call video stays at step 4 or below while the film streams.
        assertTrue("$capped", capped.ordinal >= VideoStep.Sd.ordinal)
        world.a.manager.setStreaming(false)
        settle()
        assertConnected(world)
    }

    @Test
    fun mediaControlsReachTheEngineAndThePartner() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        val connection = world.a.connection
        world.a.manager.setMicrophone(false)
        world.a.manager.setCamera(false)
        world.a.manager.switchCamera()
        world.a.manager.setSpeakerphone(false)
        world.a.manager.setLowData(true)
        settle()
        assertFalse(connection.microphone)
        assertFalse(connection.camera)
        assertFalse(connection.speaker)
        assertTrue(connection.lowDataOn)
        assertEquals(VideoStep.Tiny, connection.quality?.videoStep) // Low data: the smallest rung (FR-CALL-2).
        assertEquals(1, connection.cameraSwitches)
        assertEquals(false, world.b.view.partner?.microphoneOn)
        assertEquals(false, world.b.view.partner?.cameraOn)
        assertConnected(world)
    }

    @Test
    fun coverBlanksAndMutesUntilUncovered() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.a.manager.setCamera(true)
        settle()
        world.a.manager.setCovered(true)
        settle()
        assertTrue(world.a.view.covered)
        assertFalse(world.a.connection.microphone)
        assertFalse(world.a.connection.camera)
        assertEquals(false, world.b.view.partner?.microphoneOn)
        assertEquals(false, world.b.view.partner?.cameraOn)
        world.a.manager.setCovered(false)
        settle()
        assertTrue(world.a.connection.microphone)
        assertEquals(true, world.b.view.partner?.cameraOn)
    }

    @Test
    fun declineEndsTheCallersAttempt() = runTest {
        val world = world()
        world.a.manager.call()
        settle()
        world.b.manager.decline()
        settle()
        assertEquals(CallEnd.PartnerDeclined, world.a.view.lastEnd)
        assertEquals(PeerState.Idle, world.a.view.state)
        assertFalse(world.b.view.incomingCall)
        assertEquals(0, world.b.engine.opened)
    }

    @Test
    fun unansweredCallStopsAfterTheSignalingTimeoutAndStopsRinging() = runTest {
        val world = world()
        world.a.manager.call()
        settle()
        assertTrue(world.b.view.incomingCall)
        advanceTimeBy(46.seconds)
        runCurrent()
        assertEquals(CallEnd.NoAnswer, world.a.view.lastEnd)
        assertFalse(world.b.view.incomingCall)
    }

    @Test
    fun cancellingBeforeAnswerStopsTheRing() = runTest {
        val world = world()
        world.a.manager.call()
        settle()
        world.a.manager.hangup()
        settle()
        assertFalse(world.b.view.incomingCall)
        assertEquals(CallEnd.YouHungUp, world.a.view.lastEnd)
    }

    @Test
    fun simultaneousCallsResolveToOneSession() = runTest {
        val world = world()
        world.a.manager.call()
        world.b.manager.call()
        settle()
        advanceTimeBy(5.seconds)
        runCurrent()
        assertConnected(world)
        assertEquals(1, world.a.engine.opened)
        assertEquals(1, world.b.engine.opened)
        val offers = (world.a.signaling.sent + world.b.signaling.sent).count { it is SignalingMessage.Offer }
        assertEquals(1, offers)
    }

    @Test
    fun glareStillConnectsWhenTheOfferersHelloIsLate() = runTest {
        val world = world()
        world.offerer.signaling.hold = ::isHello
        world.a.manager.call()
        world.b.manager.call()
        settle()
        world.offerer.signaling.hold = { false }
        world.offerer.signaling.release()
        // The offerer sees the answerer's adopting Hello and no answer, and sends its Offer again.
        advanceTimeBy(5.seconds)
        runCurrent()
        assertConnected(world)
        val offers = world.offerer.signaling.sent.count { it is SignalingMessage.Offer }
        assertEquals(2, offers)
    }

    @Test
    fun aWithheldHelloFromAnAbandonedGlareCannotTakeOverTheNextCall() = runTest {
        val world = world()
        val x = world.offerer
        val y = world.answerer
        // X's Hello and Offer are withheld by a broker; Y gives up; later Y calls again and X joins.
        x.signaling.hold = { it is SignalingMessage.Hello || it is SignalingMessage.Offer }
        x.manager.call()
        y.manager.call()
        settle()
        y.manager.hangup()
        settle()
        advanceTimeBy(40.seconds)
        runCurrent()
        y.manager.call()
        settle()
        x.signaling.hold = { false }
        x.signaling.release()
        settle()
        assertTrue(x.view.incomingCall)
        x.manager.call()
        settle()
        advanceTimeBy(5.seconds)
        runCurrent()
        assertConnected(world)
    }

    @Test
    fun aStaleGlareHelloCannotBreakTheCallbackThatFollows() = runTest {
        // Protocol review M1: X calls and cancels, but its Hello (and Bye) are withheld; Y calls back within the glare
        // window and X joins. The withheld Hello reaches Y late: Y must still answer under X's join, not a dead nonce.
        val world = world()
        val x = world.offerer
        val y = world.answerer
        x.signaling.hold = { it is SignalingMessage.Hello || it is SignalingMessage.Bye }
        x.manager.call()
        settle()
        x.manager.hangup()
        settle()
        x.signaling.hold = { false }
        x.signaling.tamper = { if (it is SignalingMessage.Bye) null else it }
        advanceTimeBy(5.seconds)
        y.manager.call()
        settle()
        assertTrue(x.view.incomingCall)
        x.signaling.release()
        settle()
        x.manager.call()
        settle()
        advanceTimeBy(10.seconds)
        runCurrent()
        assertConnected(world)
    }

    @Test
    fun aLateByeForTheNonceTheAnswererLeftCannotEndTheLiveCall() = runTest {
        // Protocol review N1: Y adopted X's withheld Nx, then X joined Y's Ny and offered under it (Y re-points).
        // X's Bye for Nx arrives only after the call connected: it must not end it.
        val world = world()
        val x = world.offerer
        val y = world.answerer
        x.signaling.hold = ::isHello
        x.manager.call()
        settle()
        x.signaling.hold = { it is SignalingMessage.Hello || it is SignalingMessage.Bye }
        x.manager.hangup()
        settle()
        advanceTimeBy(5.seconds)
        y.manager.call()
        settle()
        assertTrue(x.view.incomingCall)
        // Only Hello(Nx) reaches Y now; the Bye stays withheld.
        x.signaling.hold = { it is SignalingMessage.Bye }
        x.signaling.release(::isHello)
        settle()
        x.manager.call()
        settle()
        advanceTimeBy(5.seconds)
        runCurrent()
        assertConnected(world)
        x.signaling.hold = { false }
        x.signaling.release()
        settle()
        advanceTimeBy(5.seconds)
        runCurrent()
        assertConnected(world)
    }

    @Test
    fun hangingUpAGlareCallTellsThePartnerUnderBothNonces() = runTest {
        // Protocol review N4: X hangs up after a genuine glare, before Y has a connection; Y must not keep calling.
        val world = world()
        val x = world.offerer
        val y = world.answerer
        // Both Hellos cross (a real glare: X merges Y's nonce, Y adopts X's); X's Offer is still on its way.
        x.signaling.hold = { it is SignalingMessage.Offer }
        x.manager.call()
        y.manager.call()
        settle()
        x.manager.hangup()
        settle()
        assertEquals(PeerState.Idle, y.view.state)
        assertEquals(CallEnd.PartnerHungUp, y.view.lastEnd)
    }

    @Test
    fun aCallBackAfterTheGlareWindowRingsInsteadOfDeadlocking() = runTest {
        // Protocol review M2: X's Hello is delayed, Y calls 35 s later. Both phones apply the same rule: Y's newer
        // call wins, X's quietly ends and rings for it.
        val world = world()
        val x = world.offerer
        val y = world.answerer
        x.signaling.hold = ::isHello
        x.manager.call()
        settle()
        advanceTimeBy(34.seconds)
        y.manager.call()
        settle()
        assertTrue(x.view.incomingCall)
        assertEquals(CallEnd.None, x.view.lastEnd)
        x.signaling.hold = { false }
        x.signaling.release()
        settle()
        x.manager.call()
        settle()
        advanceTimeBy(5.seconds)
        runCurrent()
        assertConnected(world)
    }

    @Test
    fun aLostOfferResendIsRepeatedUpToTheLimit() = runTest {
        // Protocol review L1: the offerer's Hello is late, so the answerer drops the first Offer; the first re-send
        // is lost too. The re-send repeats until answered.
        val world = world()
        val x = world.offerer
        var offers = 0
        x.signaling.hold = ::isHello
        x.signaling.tamper = { if (it is SignalingMessage.Offer && ++offers == 2) null else it }
        world.a.manager.call()
        world.b.manager.call()
        settle()
        x.signaling.hold = { false }
        x.signaling.release()
        advanceTimeBy(10.seconds)
        runCurrent()
        assertConnected(world)
        assertEquals(3, x.signaling.sent.count { it is SignalingMessage.Offer })
        advanceTimeBy(1.minutes)
        runCurrent()
        assertEquals(3, x.signaling.sent.count { it is SignalingMessage.Offer })
    }

    @Test
    fun relayOnlyThatCannotBeHonouredFailsInsteadOfGoingDirect() = runTest {
        // Security review H1: the ICE settings could not be read (or relay-only has no usable relay): no connection
        // is opened at all, so no candidate and no STUN request ever leaves the phone.
        val world = world()
        world.a.ice = { failure(ErrorCode.NETWORK_EGRESS_DENIED) }
        world.b.manager.call()
        settle()
        world.a.manager.call()
        settle()
        assertEquals(PeerState.Failed, world.a.view.state)
        assertEquals(ErrorCode.NETWORK_EGRESS_DENIED, world.a.view.error)
        assertEquals(0, world.a.engine.opened)
    }

    @Test
    fun coverAndMuteOutliveAFailedCall() = runTest {
        // Security review M3: a person who covered mid-call stays covered on the next call.
        val world = world()
        connect(world, world.a, world.b)
        world.a.manager.setMicrophone(false)
        world.a.manager.setCovered(true)
        settle()
        world.network.connectable = false
        world.network.breakLink()
        advanceTimeBy(10.minutes)
        runCurrent()
        assertEquals(PeerState.Failed, world.a.view.state)
        assertTrue(world.a.view.covered)
        assertFalse(world.a.view.local.microphoneOn)
        world.network.connectable = true
        connect(world, world.a, world.b)
        assertFalse(world.a.connection.microphone)
        assertFalse(world.a.connection.camera)
        assertEquals(false, world.b.view.partner?.microphoneOn)
    }

    @Test
    fun theCameraStartsOffAndCanBeTurnedOnMidCall() = runTest {
        // Protocol review N3 (and security L-12): video is negotiated always, capture starts only when asked.
        val world = world()
        connect(world, world.a, world.b)
        assertFalse(world.a.connection.camera)
        assertEquals(false, world.b.view.partner?.cameraOn)
        world.a.manager.setCamera(true)
        settle()
        assertTrue(world.a.connection.camera)
        assertEquals(true, world.b.view.partner?.cameraOn)
    }

    @Test
    fun candidatesOfAnOlderIceGenerationNeverCrowdOutTheNextOne() = runTest {
        // Protocol review N8: delayed candidate batches of generation 0 arrive after a restart. They must be dropped,
        // not buffered: otherwise they fill the 64-entry buffer and the next restart's early candidates are lost.
        val world = world()
        connect(world, world.a, world.b)
        val old = world.offerer.signaling.delivered.first {
            (it.signal as? DecodedSignal.Message)?.message is SignalingMessage.Candidates
        }
        world.network.breakLink()
        advanceTimeBy(5.seconds)
        runCurrent()
        assertConnected(world)
        repeat(STALE_REPLAYS) { world.offerer.signaling.replay(old) }
        settle()
        // The next restart's Offer is late, so its candidates arrive first and must wait in the buffer.
        world.offerer.signaling.hold = { it is SignalingMessage.Offer }
        world.network.breakLink()
        advanceTimeBy(5.seconds)
        runCurrent()
        world.offerer.signaling.hold = { false }
        world.offerer.signaling.release()
        settle()
        assertConnected(world)
        assertTrue(world.answerer.connection.remoteCandidates.any { "ufrag g2" in it.line })
    }

    @Test
    fun anOversizeControlFrameEndsTheSessionAsASecurityEvent() = runTest {
        // Protocol review N11.
        val world = world()
        connect(world, world.a, world.b)
        world.network.inject(world.b.engine, SessionChannel.Control, ByteArray(SessionChannel.Control.maxFrame + 1))
        settle()
        assertEquals(PeerState.Failed, world.b.view.state)
        assertEquals(ErrorCode.PROTOCOL_OVERSIZE, world.b.view.error)
        assertTrue(world.b.view.securityAlert)
    }

    // ---- Media frame encryption (ADR-062) -------------------------------------------------------------------------

    @Test
    fun everyCallEncryptsMediaUnderFreshMirroredKeys() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        val firstA = world.a.connection
        val firstB = world.b.connection
        assertArrayEquals(firstA.mediaSending, firstB.mediaReceiving)
        assertArrayEquals(firstB.mediaSending, firstA.mediaReceiving)
        assertFalse(firstA.mediaSending.contentEquals(firstA.mediaReceiving))
        world.a.manager.hangup()
        settle()
        advanceTimeBy(10.seconds)
        runCurrent()
        connect(world, world.a, world.b)
        assertTrue(world.a.connection !== firstA)
        val fresh = world.a.connection.mediaSending
        assertFalse("a new call never reuses frame keys", fresh.contentEquals(firstA.mediaSending))
        assertArrayEquals(world.a.connection.mediaSending, world.b.connection.mediaReceiving)
    }

    @Test
    fun theEncryptionClaimFollowsThePartnersFramesAndEndsWithTheCall() = runTest {
        val world = world()
        world.a.engine.autoAuthentic = false
        connect(world, world.a, world.b)
        assertFalse("nothing is claimed before a partner frame decrypts", world.a.view.mediaVerified)
        assertTrue(world.b.view.mediaVerified)
        world.a.connection.partnerFrames(authentic = true)
        settle()
        assertTrue(world.a.view.mediaVerified)
        world.a.connection.partnerFrames(authentic = false)
        settle()
        assertFalse("the claim is withdrawn while frames fail", world.a.view.mediaVerified)
        world.a.connection.partnerFrames(authentic = true)
        settle()
        advanceTimeBy(30.seconds)
        runCurrent()
        assertEquals("recovered frames keep the call", PeerState.Connected, world.a.view.state)
        world.a.manager.hangup()
        settle()
        assertFalse(world.a.view.mediaVerified)
    }

    @Test
    fun partnerFramesThatNeverDecryptEndTheCall() = runTest {
        val world = world()
        world.b.engine.autoAuthentic = false
        connect(world, world.a, world.b)
        advanceTimeBy(14.seconds)
        runCurrent()
        assertEquals(PeerState.Connected, world.b.view.state)
        // 15 s deadline, then a 2 s packet sample: packets arrive and none authenticate.
        advanceTimeBy(5.seconds)
        runCurrent()
        assertEquals(PeerState.Failed, world.b.view.state)
        assertEquals(ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED, world.b.view.error)
        assertTrue(world.b.view.securityAlert)
        assertTrue(world.b.connection.closed)
    }

    @Test
    fun partnerFramesThatStopDecryptingEndTheCallAfterAShortGrace() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.b.connection.partnerFrames(authentic = false)
        runCurrent()
        advanceTimeBy(4.seconds)
        runCurrent()
        assertEquals("a short glitch is tolerated", PeerState.Connected, world.b.view.state)
        advanceTimeBy(4.seconds)
        runCurrent()
        assertEquals(PeerState.Failed, world.b.view.state)
        assertEquals(ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED, world.b.view.error)
        assertTrue(world.b.view.securityAlert)
    }

    @Test
    fun aSilentPartnerIsNeverASecurityEvent() = runTest {
        // Security re-review N1: no packets at all (a partner whose microphone produces nothing) is not tampering.
        val world = world()
        world.b.engine.autoAuthentic = false
        connect(world, world.a, world.b)
        world.b.connection.mediaFlowing = false
        advanceTimeBy(2.minutes)
        runCurrent()
        assertEquals(PeerState.Connected, world.b.view.state)
        assertFalse("nothing is claimed either", world.b.view.mediaVerified)
        world.b.connection.partnerFrames(authentic = true)
        settle()
        assertTrue(world.b.view.mediaVerified)
    }

    @Test
    fun theMediaCheckWaitsWhileThePathIsDown() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.b.connection.partnerFrames(authentic = false)
        world.b.connection.mediaFlowing = false // A broken link delivers no packets.
        world.network.breakLink()
        advanceTimeBy(8.seconds)
        runCurrent()
        assertTrue(world.both.none { it.view.error == ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED })
    }

    @Test
    fun mediaThatKeepsFlippingEndsTheCall() = runTest {
        // Security re-review N3: forged frames mixed into real ones flip the state; the grace would never expire.
        val world = world()
        connect(world, world.a, world.b)
        repeat(9) {
            world.b.connection.partnerFrames(authentic = false)
            world.b.connection.partnerFrames(authentic = true)
        }
        settle()
        assertEquals(PeerState.Failed, world.b.view.state)
        assertEquals(ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED, world.b.view.error)
        assertTrue(world.b.view.securityAlert)
    }

    @Test
    fun aRefusedDescriptionFailsTheCallAsASecurityEvent() = runTest {
        val world = world()
        world.offerer.engine.refuseDescriptionsNext = true
        callBoth(world)
        assertTrue(world.both.none { it.view.state == PeerState.Connected })
        assertEquals(ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED, world.offerer.view.error)
        assertTrue(world.offerer.view.securityAlert)
    }

    @Test
    fun aPreviousCallsFrameEventsCannotTouchTheNextCall() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        val old = world.b.connection
        world.a.manager.hangup()
        settle()
        advanceTimeBy(10.seconds)
        runCurrent()
        connect(world, world.a, world.b)
        old.partnerFrames(authentic = false)
        old.failMediaProtection()
        advanceTimeBy(20.seconds)
        runCurrent()
        assertConnected(world)
        assertTrue(world.b.view.mediaVerified)
    }

    @Test
    fun callsEndBeforeTheirFrameKeysCouldRepeatAnIv() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        advanceTimeBy(11.hours)
        runCurrent()
        assertConnected(world)
        advanceTimeBy(1.hours)
        runCurrent()
        assertTrue(world.both.all { it.view.state == PeerState.Idle })
        assertTrue(world.both.any { it.view.lastEnd == CallEnd.TimeLimit })
        assertTrue(world.both.all { it.connection.closed })
    }

    @Test
    fun aCallWhoseMediaCannotBeEncryptedNeverConnects() = runTest {
        val world = world()
        world.b.engine.refuseMediaKeys = true
        callBoth(world)
        assertEquals(PeerState.Failed, world.b.view.state)
        assertEquals(ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED, world.b.view.error)
        assertTrue(world.b.view.securityAlert)
        assertTrue(world.both.none { it.view.state == PeerState.Connected })
    }

    @Test
    fun anOffererThatCannotEncryptNeverLetsThePartnerConnect() = runTest {
        // Protocol review L2: the frame keys go in before Finish leaves, so a refusing initiator sends no Finish.
        val world = world()
        world.offerer.engine.refuseMediaKeys = true
        callBoth(world)
        advanceTimeBy(15.seconds)
        runCurrent()
        assertTrue(world.both.none { it.view.state == PeerState.Connected })
        assertEquals(ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED, world.offerer.view.error)
        // No Finish, so the responder never derived or installed keys.
        assertNull(world.answerer.connection.mediaSending)
    }

    @Test
    fun aFrameEncryptionFailureEndsTheCall() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.b.connection.failMediaProtection()
        settle()
        assertEquals(PeerState.Failed, world.b.view.state)
        assertEquals(ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED, world.b.view.error)
        assertTrue(world.b.view.securityAlert)
        assertTrue(world.b.connection.closed)
    }

    // ---- Consent, trust and stale signals -------------------------------------------------------------------------

    @Test
    fun anOfferWithoutConsentIsIgnored() = runTest {
        val world = world()
        val description = SessionDescription(
            iceRestart = false,
            fingerprintAlgorithm = FingerprintAlgorithm.Sha256,
            fingerprint = WireBytes.of(ByteArray(32) { 1 }),
            sdp = "a=fingerprint:sha-256 " + List(32) { "01" }.joinToString(":"),
        )
        world.offerer.signaling.send(SignalingMessage.Offer(description), SessionNonce.random(SeededRandomSource(9)))
        settle()
        assertEquals(PeerState.Idle, world.answerer.view.state)
        assertFalse(world.answerer.view.incomingCall)
        assertEquals(0, world.answerer.engine.opened)
    }

    @Test
    fun anUnverifiedPartnerNeverRingsAndCannotBeCalled() = runTest {
        val world = world()
        world.b.allowed = false
        world.a.manager.call()
        settle()
        assertFalse(world.b.view.incomingCall)
        world.b.manager.call()
        settle()
        assertEquals(PeerState.Failed, world.b.view.state)
        assertEquals(ErrorCode.PEER_UNVERIFIED, world.b.view.error)
        assertEquals(0, world.b.engine.opened)
    }

    @Test
    fun anOfferThatOvertakesTheJoinIsAnImplicitJoin() = runTest {
        val world = world()
        // The answerer calls; the offerer joins, but its Hello takes a slower broker than its Offer.
        world.offerer.signaling.hold = ::isHello
        world.answerer.manager.call()
        settle()
        world.offerer.manager.call()
        settle()
        assertConnected(world)
        world.offerer.signaling.hold = { false }
        world.offerer.signaling.release()
        settle()
        assertConnected(world)
    }

    @Test
    fun aByeThatOvertakesItsHelloDoesNotRing() = runTest {
        val world = world()
        world.a.signaling.hold = ::isHello
        world.a.manager.call()
        settle()
        world.a.manager.hangup()
        settle()
        world.a.signaling.hold = { false }
        world.a.signaling.release()
        settle()
        assertFalse(world.b.view.incomingCall)
    }

    @Test
    fun aReplayedHelloFromAnEndedCallDoesNotRing() = runTest {
        val world = world()
        world.a.manager.call()
        settle()
        val hello = world.a.signaling.delivered.first {
            (it.signal as? DecodedSignal.Message)?.message is SignalingMessage.Hello
        }
        world.b.manager.decline()
        settle()
        world.a.signaling.replay(hello)
        settle()
        assertFalse(world.b.view.incomingCall)
    }

    @Test
    fun aStaleHelloDuringACallDoesNotEndIt() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        // A Hello under a new nonce arrives late (or is replayed) while the call is healthy: the probe answers it.
        world.b.signaling.send(SignalingMessage.Hello(HelloIntent.Connect), SessionNonce.random(SeededRandomSource(5)))
        settle()
        advanceTimeBy(10.seconds)
        runCurrent()
        assertConnected(world)
        assertFalse(world.a.view.incomingCall)
    }

    @Test
    fun aPartnerWhoLostTheCallCanCallAgain() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        // B's session is gone (nothing it sends arrives any more), and B calls again: the probe goes unanswered.
        world.network.onFrame = { from, _, frame -> if (from.engine === world.b.engine) null else frame }
        world.b.signaling.send(SignalingMessage.Hello(HelloIntent.Connect), SessionNonce.random(SeededRandomSource(5)))
        settle()
        advanceTimeBy(5.seconds)
        runCurrent()
        assertTrue(world.a.view.incomingCall)
        assertTrue(world.a.view.state == PeerState.Idle || world.a.view.state == PeerState.Failed)
    }

    @Test
    fun aProbeRingsForTheNewestCallNotForACancelledOne() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.network.onFrame = { from, _, frame -> if (from.engine === world.b.engine) null else frame }
        val n2 = SessionNonce.random(SeededRandomSource(21))
        val n3 = SessionNonce.random(SeededRandomSource(22))
        world.b.signaling.send(SignalingMessage.Hello(HelloIntent.Connect), n2)
        world.b.signaling.send(SignalingMessage.Bye(nook.core.protocol.signaling.ByeReason.Hangup), n2)
        world.b.signaling.send(SignalingMessage.Hello(HelloIntent.Connect), n3)
        runCurrent()
        advanceTimeBy(4.seconds)
        runCurrent()
        assertTrue(world.a.view.incomingCall)
        // Joining reaches B's live call under n3 (B's phone, not the dead session, answers it).
        val joined = world.a.signaling.sent.size
        world.a.manager.call()
        runCurrent()
        val hello = world.a.signaling.sent.drop(joined).first { it is SignalingMessage.Hello }
        assertNotNull(hello)
    }

    @Test
    fun theCameraIsNeverReportedOnWhenThisPhoneCannotCapture() = runTest {
        val world = world()
        world.a.engine.cameraAvailable = false
        world.a.manager.call()
        settle()
        world.b.manager.call()
        settle()
        assertConnected(world)
        assertEquals(false, world.b.view.partner?.cameraOn)
        assertEquals(true, world.b.view.partner?.microphoneOn)
    }

    @Test
    fun closingTheManagerMidCallReleasesEverything() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        val connection = world.a.connection
        world.a.manager.close()
        runCurrent()
        assertTrue(connection.closed)
        assertFalse(connection.microphone)
    }

    @Test
    fun aThrowingSignalingPortFailsTheAttemptButNotTheManager() = runTest {
        val world = world()
        world.a.signaling.throwOnSend = true
        world.a.manager.call()
        settle()
        assertEquals(PeerState.Failed, world.a.view.state)
        world.a.signaling.throwOnSend = false
        world.a.manager.call()
        settle()
        assertTrue(world.b.view.incomingCall)
    }

    @Test
    fun oneOutageCountsAsOneReconnect() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.network.silentRestart = true
        world.both.forEach { it.connection.disconnect() }
        runCurrent()
        // The Degraded grace expires first, then the stack reports Failed for the same outage.
        advanceTimeBy(6.seconds)
        runCurrent()
        world.both.forEach { it.connection.failNow() }
        runCurrent()
        advanceTimeBy(3.seconds)
        runCurrent()
        assertEquals(1, world.offerer.connection.restartOffers)
    }

    @Test
    fun aLockedIdentityFailsWithoutSignaling() = runTest {
        val world = world()
        world.a.locked = true
        world.a.manager.call()
        settle()
        assertEquals(PeerState.Failed, world.a.view.state)
        assertEquals(ErrorCode.CRYPTO_KEY_UNAVAILABLE, world.a.view.error)
        assertTrue(world.a.signaling.sent.isEmpty())
        assertFalse(world.b.view.incomingCall)
    }

    // ---- Binding and the handshake --------------------------------------------------------------------------------

    @Test
    fun aDescriptionWhoseSdpFingerprintDiffersFromTheSignedOneIsRejected() = runTest {
        val world = world()
        world.offerer.signaling.tamper = { message ->
            if (message is SignalingMessage.Offer) {
                val d = message.description
                // Same signed fingerprint, but the SDP names another certificate (first byte changed).
                val sdp = d.sdp.replace(Regex("(a=fingerprint:sha-256 )[0-9A-F]{2}"), "\$1EE")
                SignalingMessage.Offer(d.copy(sdp = sdp))
            } else {
                message
            }
        }
        callBoth(world)
        assertEquals(PeerState.Failed, world.answerer.view.state)
        assertEquals(ErrorCode.CRYPTO_FINGERPRINT_MISMATCH, world.answerer.view.error)
        assertTrue(world.answerer.view.securityAlert)
        // The partner is told and stops waiting.
        assertEquals(PeerState.Failed, world.offerer.view.state)
    }

    @Test
    fun aConsistentlySubstitutedFingerprintIsCaughtByTheHandshake() = runTest {
        // A forger able to replace both the signed fingerprint and the SDP (signatures make this impossible) still
        // cannot complete the session: the handshake binds the fingerprints each phone actually uses.
        val world = world()
        val forged = ByteArray(32) { 0x77 }
        world.answerer.signaling.tamper = { message ->
            if (message is SignalingMessage.Answer) {
                val d = message.description
                val hex = forged.joinToString(":") { "%02X".format(it) }
                val sdp = d.sdp.lines().joinToString("\n") {
                    if (it.startsWith("a=fingerprint:")) "a=fingerprint:sha-256 $hex" else it
                }
                SignalingMessage.Answer(d.copy(fingerprint = WireBytes.of(forged), sdp = sdp))
            } else {
                message
            }
        }
        callBoth(world)
        advanceTimeBy(15.seconds)
        runCurrent()
        assertTrue(world.offerer.view.securityAlert || world.answerer.view.securityAlert)
        world.both.forEach { assertEquals(PeerState.Failed, it.view.state) }
    }

    @Test
    fun aDtlsCertificateMismatchIsASecurityEvent() = runTest {
        val world = world()
        world.network.dtlsAttack = true
        callBoth(world)
        world.both.forEach { assertEquals(PeerState.Failed, it.view.state) }
        assertTrue(world.both.any { it.view.securityAlert && it.view.error == ErrorCode.CRYPTO_FINGERPRINT_MISMATCH })
    }

    @Test
    fun aDifferentRelationshipSecretNeverConnects() = runTest {
        val world = world(bRelationshipSeed = 99)
        callBoth(world)
        advanceTimeBy(15.seconds)
        runCurrent()
        world.both.forEach { assertEquals(PeerState.Failed, it.view.state) }
        assertTrue(world.a.view.securityAlert || world.b.view.securityAlert)
    }

    @Test
    fun noMediaFlowsOrPlaysBeforeMutualKeyConfirmation() = runTest {
        val world = world()
        // Handshake frames pass but every sealed frame (Ready first) is lost: keys exist, confirmation never comes.
        world.network.onFrame = { _, _, frame -> if (frame[0].toInt() and LOW_NIBBLE == SEALED) null else frame }
        callBoth(world)
        world.both.forEach { phone ->
            assertFalse(phone.connection.microphone)
            assertFalse(phone.connection.camera)
            assertFalse(phone.connection.receivingOn)
            assertEquals(PeerState.Connecting, phone.view.state)
        }
        advanceTimeBy(11.seconds)
        runCurrent()
        world.both.forEach {
            assertEquals(PeerState.Failed, it.view.state)
            assertFalse(it.connection.microphone)
        }
        assertTrue(world.both.any { it.view.error == ErrorCode.CRYPTO_HANDSHAKE_TIMEOUT })
    }

    @Test
    fun aDifferentMajorVersionIsReportedOnBothPhonesWithoutASecurityAlert() = runTest {
        val world = world()
        // The first handshake frame (Init) claims major 1, as a phone still on the pre-post-quantum handshake would
        // (ADR-062): type byte, then major, after the 12-byte header. Both phones say "update", neither downgrades.
        var first = true
        world.network.onFrame = { _, _, frame ->
            if (first && frame[0].toInt() and LOW_NIBBLE == HANDSHAKE) {
                first = false
                frame.also { it[ChannelFrames.HEADER_SIZE + 1] = 1 }
            } else {
                frame
            }
        }
        callBoth(world)
        world.both.forEach {
            assertEquals("${world.a.view} | ${world.b.view}", PeerState.Failed, it.view.state)
            assertEquals(ErrorCode.PEER_INCOMPATIBLE_VERSION, it.view.error)
            assertEquals(CallEnd.Incompatible, it.view.lastEnd)
            assertFalse(it.view.securityAlert)
        }
    }

    @Test
    fun aDuplicateControlChannelOpenAfterConfirmationIsHarmless() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.both.forEach { it.connection.reopenControl() }
        settle()
        advanceTimeBy(30.seconds)
        runCurrent()
        assertConnected(world)
    }

    // ---- Paths, timeouts and reconnect ----------------------------------------------------------------------------

    @Test
    fun noUsablePathFailsWithTheIceTimeout() = runTest {
        val world = world()
        world.network.connectable = false
        callBoth(world)
        assertEquals(PeerState.Connecting, world.a.view.state)
        advanceTimeBy(31.seconds)
        runCurrent()
        world.both.forEach {
            assertEquals(PeerState.Failed, it.view.state)
            assertFalse(it.view.securityAlert)
        }
        assertTrue(world.both.any { it.view.error == ErrorCode.PEER_ICE_TIMEOUT })
    }

    @Test
    fun linkDegradedFollowsTheRestartAndClearsWhenTheSessionEnds() = runTest {
        // ADR-081: the watch layer suspends its silence rule only while this is true; it must never stay stuck.
        val world = world()
        connect(world, world.a, world.b)
        world.both.forEach { assertFalse(it.manager.linkDegraded.value) }
        world.network.breakLink()
        runCurrent()
        assertTrue("restarting", world.offerer.manager.linkDegraded.value)
        advanceTimeBy(5.seconds)
        runCurrent()
        assertConnected(world)
        world.both.forEach { assertFalse("back", it.manager.linkDegraded.value) }
        world.network.breakLink()
        runCurrent()
        assertTrue(world.offerer.manager.linkDegraded.value)
        world.offerer.manager.hangup()
        runCurrent()
        world.both.forEach { assertFalse("ended", it.manager.linkDegraded.value) }
    }

    @Test
    fun aLostPathIsRestoredWithAnIceRestart() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        val since = world.a.view.connectedAtMillis
        world.network.breakLink()
        runCurrent()
        assertEquals(PeerState.Reconnecting, world.offerer.view.state)
        advanceTimeBy(5.seconds)
        runCurrent()
        assertConnected(world)
        assertEquals(since, world.a.view.connectedAtMillis)
        assertEquals(1, world.offerer.connection.restartOffers)
    }

    @Test
    fun aNetworkChangeRestartsIceAtOnceOnTheOffererOnly() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.answerer.manager.onNetworkChanged()
        runCurrent()
        assertEquals(0, world.offerer.connection.restartOffers)
        world.offerer.manager.onNetworkChanged()
        world.offerer.manager.onNetworkChanged() // A flapping network: the restart in flight is not repeated.
        runCurrent()
        assertEquals(1, world.offerer.connection.restartOffers)
        settle()
        assertConnected(world)
    }

    private fun isRestartOffer(message: SignalingMessage) =
        message is SignalingMessage.Offer && message.description.iceRestart

    /** Protocol review H1: at a network change every broker may be reconnecting; that must not end the call. */
    @Test
    fun aHandoverOfferThatCannotBeSentNeverEndsTheCall() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.offerer.signaling.refuse = { if (isRestartOffer(it)) ErrorCode.SIGNALING_ALL_BROKERS_DOWN else null }
        world.offerer.manager.onNetworkChanged()
        runCurrent()
        assertConnected(world) // The old path is still up: nothing to show.
        advanceTimeBy(15.seconds)
        runCurrent()
        assertConnected(world)
    }

    /** Protocol review H1: a lost handover offer is recovered by the ordinary reconnect within seconds, not 30 s. */
    @Test
    fun aLostHandoverOfferIsRecoveredQuickly() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        var dropped = 0
        world.offerer.signaling.tamper = { if (isRestartOffer(it) && dropped++ == 0) null else it }
        world.network.breakLink()
        world.offerer.manager.onNetworkChanged()
        runCurrent()
        assertEquals(PeerState.Reconnecting, world.offerer.view.state)
        advanceTimeBy(14.seconds)
        runCurrent()
        assertConnected(world)
    }

    /** Protocol review H2: when the old path stays up (make-before-break), the call never leaves Connected. */
    @Test
    fun aHandoverOverAPathThatStaysUpStaysConnected() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.network.silentRestart = true
        world.offerer.manager.onNetworkChanged()
        runCurrent()
        assertConnected(world)
        settle()
        settle()
        assertEquals(1, world.offerer.connection.restartOffers)
        assertConnected(world)
        advanceTimeBy(40.seconds)
        runCurrent()
        assertConnected(world)
    }

    /** Protocol re-review 1: the fallback restart's offer cannot be sent either; the reconnect budget bounds it. */
    @Test
    fun brokersDownThroughEveryRestartSpendTheBudgetNotTheCall() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.offerer.signaling.refuse = { if (isRestartOffer(it)) ErrorCode.SIGNALING_ALL_BROKERS_DOWN else null }
        world.network.breakLink()
        world.offerer.manager.onNetworkChanged()
        advanceTimeBy(10.seconds)
        runCurrent()
        assertEquals(PeerState.Reconnecting, world.offerer.view.state) // Not failed after two unsent offers.
        world.offerer.signaling.refuse = { null } // The brokers are back.
        advanceTimeBy(40.seconds)
        runCurrent()
        assertConnected(world)
    }

    /** Protocol re-review (round 3): a restart answer that cannot be sent never ends the answerer's call. */
    @Test
    fun aRestartAnswerThatCannotBeSentNeverEndsTheCall() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        val restartAnswer = { m: SignalingMessage -> m is SignalingMessage.Answer && m.description.iceRestart }
        world.answerer.signaling.refuse = { if (restartAnswer(it)) ErrorCode.SIGNALING_ALL_BROKERS_DOWN else null }
        world.network.silentRestart = true
        world.offerer.manager.onNetworkChanged()
        advanceTimeBy(12.seconds)
        runCurrent()
        assertConnected(world) // The old path stayed up; neither phone failed.
    }

    /** Protocol re-review 3: the path dies during a handover; no second offer races the first one's answer. */
    @Test
    fun aPathThatDiesDuringAHandoverWaitsForItsAnswer() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.offerer.signaling.hold = { isRestartOffer(it) }
        world.offerer.manager.onNetworkChanged()
        runCurrent()
        world.network.breakLink()
        advanceTimeBy(7.seconds) // Past the Degraded grace: still the one offer.
        runCurrent()
        assertEquals(1, world.offerer.connection.restartOffers)
        world.offerer.signaling.release()
        settle()
        settle()
        assertConnected(world)
    }

    /** Protocol re-review 4: a lost handover offer over a path that stays up leaves trickle working. */
    @Test
    fun aLostHandoverOfferOverALivePathKeepsAcceptingCandidates() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.offerer.signaling.tamper = { if (isRestartOffer(it)) null else it }
        world.offerer.manager.onNetworkChanged()
        advanceTimeBy(11.seconds)
        runCurrent()
        assertConnected(world)
        val before = world.offerer.connection.remoteCandidates.size
        world.answerer.connection.trickle()
        settle()
        assertTrue(world.offerer.connection.remoteCandidates.size > before)
    }

    /** Protocol review M1: a flapping network is paced (5 s, 10 s, 20 s ...) instead of restarting every time. */
    @Test
    fun aFlappingNetworkRestartsAtAPacedRate() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        repeat(60) {
            world.offerer.manager.onNetworkChanged()
            settle()
        }
        // At 0 s, then 5, 15 and 35 s: four restarts in a minute, not sixty.
        assertEquals(4, world.offerer.connection.restartOffers)
        assertConnected(world)
    }

    // ---- Call quality (M4A) ---------------------------------------------------------------------------------------

    /** Protocol re-review 2: a phone that falls back to a software encoder leaves 1080p at once. */
    @Test
    fun aSoftwareEncoderFallbackLeaves1080p() = runTest {
        val world = world()
        world.both.forEach { it.engine.codecSupport = mapOf(VideoCodec.Vp9 to CodecSupport(true, true)) }
        connect(world, world.a, world.b)
        val connection = world.a.connection
        advanceTimeBy(15.seconds)
        runCurrent()
        assertEquals(VideoStep.Fhd, connection.quality?.videoStep)
        world.network.hardwareEncoder = false
        settle()
        settle()
        assertEquals(VideoStep.Hd, connection.quality?.videoStep)
    }

    /** Protocol review L6: settings the library refused are applied again with the next sample. */
    @Test
    fun refusedQualitySettingsAreAppliedAgain() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        val connection = world.a.connection
        connection.refuseQuality = true
        world.a.manager.setPreset(VideoPreset.DataSaver)
        runCurrent()
        val refused = connection.qualities.size
        advanceTimeBy(3.seconds)
        runCurrent()
        assertTrue(connection.qualities.size >= refused + 2)
        connection.refuseQuality = false
        settle()
        val accepted = connection.qualities.size
        advanceTimeBy(5.seconds)
        runCurrent()
        assertEquals(accepted, connection.qualities.size)
        assertEquals(VideoStep.Sd, connection.quality?.videoStep)
    }

    /** Security review L3: a new call never shows the last call's numbers as live. */
    @Test
    fun aNewCallStartsWithAnEmptyQualityView() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        advanceTimeBy(3.seconds)
        runCurrent()
        assertNotNull(world.a.manager.quality.value)
        world.a.manager.hangup()
        settle()
        world.a.manager.call()
        runCurrent()
        assertNull(world.a.manager.quality.value)
    }

    @Test
    fun theCallAdaptsToTheUplinkOnceASecond() = runTest {
        val world = world()
        // 1080p needs this phone's encoder and the partner's decoder in hardware (section 4.2).
        world.both.forEach { it.engine.codecSupport = mapOf(VideoCodec.Vp9 to CodecSupport(true, true)) }
        connect(world, world.a, world.b)
        val connection = world.a.connection
        assertEquals(VideoStep.Hd, connection.quality?.videoStep)
        advanceTimeBy(15.seconds)
        runCurrent()
        assertEquals(VideoStep.Fhd, connection.quality?.videoStep) // Wi-Fi, 10 Mbps: up after the hold.
        world.network.uplinkBps = 100_000.0
        advanceTimeBy(8.seconds) // Past the up-step's warm-up, then two congested seconds.
        runCurrent()
        assertEquals(VideoStep.Paused, connection.quality?.videoStep) // Not even 180p fits: audio only.
        val view = world.a.manager.quality.value
        assertNotNull(view)
        assertTrue(view!!.samples.size in 15..QUALITY_RING)
        assertEquals(100_000, view.samples.last().availableOutgoingBps)
        assertConnected(world)
    }

    @Test
    fun heatAndChoicesApplyAtOnce() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        val connection = world.a.connection
        world.a.device.value = DeviceState(network = NetworkKind.Wifi, thermal = Thermal.Severe)
        runCurrent()
        assertEquals(VideoStep.Sd, connection.quality?.videoStep)
        world.a.device.value = DeviceState(network = NetworkKind.Wifi)
        world.a.manager.setPreset(VideoPreset.DataSaver)
        world.a.manager.setAudioProfile(AudioProfile.HighFidelity)
        runCurrent()
        assertEquals(VideoStep.Sd, connection.quality?.videoStep)
        assertEquals(AudioProfile.HighFidelity.minBps, connection.quality?.audioBps)
        assertEquals(VideoPreset.DataSaver, world.a.view.preset)
        // Stereo and packet time are in the description: the profile reaches the engine from the next call.
        world.a.manager.hangup()
        settle()
        connect(world, world.a, world.b)
        assertEquals(AudioProfile.HighFidelity, world.a.engine.lastMedia?.audioProfile)
        assertEquals(VideoPreset.DataSaver, world.a.view.preset)
    }

    @Test
    fun theBestHardwareCodecIsPreferredOnceThePartnersSupportIsKnown() = runTest {
        val world = world()
        val hardware = VideoCodec.entries.associateWith { CodecSupport(hardwareEncode = true, hardwareDecode = true) }
        world.both.forEach { it.engine.codecSupport = hardware }
        connect(world, world.a, world.b)
        // The first call: the partner's support is still unknown, so VP8 first.
        assertEquals(VideoCodec.Vp8, world.a.engine.lastMedia?.videoCodecs?.first())
        world.a.manager.hangup()
        settle()
        connect(world, world.a, world.b)
        world.both.forEach { assertEquals(VideoCodec.Vp9, it.engine.lastMedia?.videoCodecs?.first()) }
        world.both.forEach { assertFalse(VideoCodec.Av1 in it.engine.lastMedia?.videoCodecs.orEmpty()) }
    }

    @Test
    fun aShortBlipRecoversWithoutARestart() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.both.forEach { it.connection.blip() }
        settle()
        advanceTimeBy(2.minutes)
        runCurrent()
        assertConnected(world)
        assertEquals(0, world.offerer.connection.restartOffers)
    }

    @Test
    fun aRestartAnswerAfterThePathRecoveredDoesNotCycle() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.network.silentRestart = true
        world.answerer.signaling.hold = { it is SignalingMessage.Answer }
        world.network.breakLink()
        advanceTimeBy(5.seconds)
        runCurrent()
        assertEquals(1, world.offerer.connection.restartOffers)
        // The path comes back by itself before the restart answer arrives.
        world.network.recover()
        runCurrent()
        world.answerer.signaling.hold = { false }
        world.answerer.signaling.release()
        settle()
        advanceTimeBy(3.minutes)
        runCurrent()
        assertConnected(world)
        assertEquals(1, world.offerer.connection.restartOffers)
    }

    @Test
    fun reconnectGivesUpAfterTheLimit() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.network.connectable = false
        world.network.breakLink()
        advanceTimeBy(10.minutes)
        runCurrent()
        world.both.forEach { assertEquals(PeerState.Failed, it.view.state) }
        assertEquals(SessionTimeouts().maxReconnects, world.offerer.connection.restartOffers)
    }

    @Test
    fun aJoinJustBeforeTheSignalingTimeoutStillConnects() = runTest {
        val world = world()
        world.answerer.manager.call()
        advanceTimeBy(44_000.milliseconds)
        runCurrent()
        world.offerer.manager.call()
        settle()
        advanceTimeBy(10.seconds)
        runCurrent()
        assertConnected(world)
    }

    // ---- Fail-closed frames, back-pressure, overflow and hang-up --------------------------------------------------

    @Test
    fun aTamperedControlFrameEndsTheSessionWithASecurityAlert() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.network.onFrame = { from, _, frame ->
            if (from.engine === world.a.engine) {
                frame.also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
            } else {
                frame
            }
        }
        world.a.manager.setMicrophone(false)
        settle()
        assertEquals(PeerState.Failed, world.b.view.state)
        assertEquals(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, world.b.view.error)
        assertTrue(world.b.view.securityAlert)
    }

    @Test
    fun aReplayedControlFrameEndsTheSession() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        var captured: ByteArray? = null
        world.network.onFrame = { from, _, frame ->
            if (from.engine === world.a.engine) captured = frame.copyOf()
            frame
        }
        world.a.manager.setMicrophone(false)
        settle()
        assertEquals(PeerState.Connected, world.b.view.state)
        world.network.inject(world.b.engine, SessionChannel.Control, checkNotNull(captured))
        settle()
        assertEquals(PeerState.Failed, world.b.view.state)
        assertEquals(ErrorCode.SIGNALING_REPLAY_REJECTED, world.b.view.error)
    }

    @Test
    fun aFullControlBufferSkipsInformationalMessagesWithoutEndingTheCall() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.a.connection.canSendControl = false
        world.a.manager.setMicrophone(false)
        settle()
        assertConnected(world)
        assertEquals(true, world.b.view.partner?.microphoneOn)
        world.a.connection.canSendControl = true
        world.a.manager.setMicrophone(true)
        world.a.manager.setCamera(false)
        settle()
        assertConnected(world)
        assertEquals(false, world.b.view.partner?.cameraOn)
    }

    @Test
    fun aFloodThatOverflowsTheQueueFailsTheAttemptInsteadOfLosingEvents() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        repeat(FLOOD) { world.network.inject(world.b.engine, SessionChannel.Control, ByteArray(20)) }
        settle()
        assertEquals(PeerState.Failed, world.b.view.state)
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, world.b.view.error)
        assertTrue(world.b.connection.closed)
    }

    @Test
    fun hangUpTearsDownAtOnceEvenWhenSignalingIsSlow() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.a.signaling.delayMillis = 10_000
        world.a.manager.hangup()
        runCurrent()
        assertEquals(PeerState.Idle, world.a.view.state)
        assertTrue(world.a.connection.closed)
        advanceTimeBy(11.seconds)
        runCurrent()
        assertEquals(CallEnd.PartnerHungUp, world.b.view.lastEnd)
    }

    @Test
    fun iceGenerationsAreToldApartByUfrag() {
        assertEquals("abcd", IceUfrag.ofSdp("v=0\r\na=ice-ufrag:abcd\r\na=ice-pwd:x\r\n"))
        assertNull(IceUfrag.ofSdp("v=0\r\n"))
        assertNull(IceUfrag.ofSdp("a=ice-ufrag:\r\n"))
        assertEquals("Wq3z", IceUfrag.ofCandidate("candidate:1 1 udp 2122 192.0.2.1 4000 typ host ufrag Wq3z"))
        assertNull(IceUfrag.ofCandidate("candidate:1 1 udp 2122 192.0.2.1 4000 typ host"))
        assertNull(IceUfrag.ofCandidate("candidate:1 1 udp ufrag"))
    }

    // ---- Quiet chat sessions and the chat pipe (M5, ADR-065) -----------------------------------------------------

    private fun TestScope.inbound(phone: Phone): MutableList<ChatInbound> {
        val received = ArrayList<ChatInbound>()
        backgroundScope.launch { phone.manager.chatInbound.collect { received += it } }
        runCurrent()
        return received
    }

    /**
     * As in the app: the joining phone wants quiet sessions too (Nook is open there), but its own announcement went
     * unanswered and ended; then [announcer] announces and the other phone joins without ringing.
     */
    private fun TestScope.wantRooms(joiner: Phone) {
        joiner.manager.connectRoom()
        advanceTimeBy(SessionTimeouts().roomWait + 1.seconds)
        runCurrent()
        assertTrue("the unanswered announcement ended", joiner.manager.room.value.unanswered)
    }

    private fun TestScope.openRoom(world: World, announcer: Phone = world.a) {
        wantRooms(if (announcer === world.a) world.b else world.a)
        announcer.manager.connectRoom()
        settle()
        world.both.forEach { phone ->
            val rooms = "${world.a.manager.room.value} | ${world.b.manager.room.value}"
            assertEquals(rooms, PeerState.Connected, phone.manager.room.value.state)
        }
    }

    @Test
    fun aRoomConnectsWhicheverPhoneAnnouncesIt() = runTest {
        // Protocol review H1: the offerer's own announcement used to drop the partner's join as stale.
        for (first in listOf("offerer", "answerer")) {
            val world = world()
            openRoom(world, if (first == "offerer") world.offerer else world.answerer)
            world.both.forEach { assertFalse(it.view.incomingCall) }
            world.both.forEach { it.manager.leaveRoom() }
            settle()
        }
    }

    @Test
    fun aPhoneThatLeftQuietSessionsNeverJoinsOne() = runTest {
        // Protocol review M7: leaving (background) means no join, even while signaling still listens.
        val world = world()
        world.b.manager.connectRoom()
        advanceTimeBy(SessionTimeouts().roomWait + 1.seconds)
        runCurrent()
        world.b.manager.leaveRoom()
        settle()
        world.a.manager.connectRoom()
        settle()
        assertEquals(PeerState.Idle, world.b.manager.room.value.state)
        assertNull(world.b.manager.link.value)
        assertEquals(PeerState.Signaling, world.a.manager.room.value.state)
    }

    @Test
    fun abortingChatEndsTheQuietSessionAsASecurityFailure() = runTest {
        val world = world()
        openRoom(world)
        world.a.manager.abortChat(world.a.epoch() + 1, security = true) // Another session: nothing happens.
        settle()
        assertEquals(PeerState.Connected, world.a.manager.room.value.state)
        world.a.manager.abortChat(world.a.epoch(), security = true)
        settle()
        assertEquals(PeerState.Failed, world.a.manager.room.value.state)
        assertTrue(world.a.manager.room.value.securityAlert)
        assertNull(world.a.manager.link.value)
        // Security review M1: the partner announcing again is not joined, and the notice stays.
        world.b.manager.connectRoom()
        advanceTimeBy(SessionTimeouts().roomWait + 1.seconds)
        runCurrent()
        assertTrue(world.b.manager.room.value.unanswered)
        assertEquals(PeerState.Failed, world.a.manager.room.value.state)
        assertTrue(world.a.manager.room.value.securityAlert)
    }

    @Test
    fun aChatSendTheBlockedLoopCannotTakeIsBusyWhileTheSessionLasts() = runTest {
        // Protocol review N-H1: Closed here made the sender start a new envelope over a half-sent one.
        val world = world()
        callBoth(world)
        val offerer = world.offerer
        val epoch = offerer.epoch()
        offerer.engine.restartOfferDelayMillis = SLOW_OFFER_MILLIS
        offerer.manager.onNetworkChanged()
        runCurrent()
        val pending = async { offerer.manager.sendChat(epoch, byteArrayOf(1)) }
        advanceTimeBy(6.seconds)
        runCurrent()
        assertTrue(pending.isCompleted)
        assertEquals(ChatSend.Busy, pending.await())
        offerer.engine.restartOfferDelayMillis = 0
        settle()
        assertEquals(epoch, offerer.epoch())
        assertEquals(ChatSend.Sent, offerer.manager.sendChat(epoch, byteArrayOf(2)))
    }

    @Test
    fun aChatSendThatThrowsStillGetsAnAnswer() = runTest {
        // Security review M2: the reply was never completed, so the chat engine waited forever.
        val world = world()
        openRoom(world)
        world.network.onFrame = { _, channel, frame ->
            check(channel != SessionChannel.Chat) { "a broken channel" }
            frame
        }
        val pending = async { world.a.manager.sendChat(world.a.epoch(), byteArrayOf(1)) }
        runCurrent()
        assertTrue(pending.isCompleted)
        assertEquals(ChatSend.Closed, pending.await())
    }

    @Test
    fun theCallScreensCommandsNeverReachAQuietSession() = runTest {
        // Protocol review L3: a stale hang-up or a speaker change must not touch a data-only session.
        val world = world()
        openRoom(world)
        world.a.manager.hangup()
        world.a.manager.setSpeakerphone(true)
        world.a.manager.switchCamera()
        settle()
        assertEquals(PeerState.Connected, world.a.manager.room.value.state)
    }

    private fun Phone.epoch(): Int = checkNotNull(manager.link.value).epoch

    @Test
    fun quietSessionJoinsWithoutRingingAndCarriesChatBothWays() = runTest {
        val world = world()
        val toA = inbound(world.a)
        val toB = inbound(world.b)
        openRoom(world)
        world.both.forEach { phone ->
            assertFalse("a quiet session never rings", phone.view.incomingCall)
            assertEquals("the call view stays idle", PeerState.Idle, phone.view.state)
            assertEquals(MediaOptions.DATA_ONLY, phone.engine.lastMedia)
            val link = checkNotNull(phone.manager.link.value)
            assertFalse(link.call)
            assertEquals(ProtocolVersion.MINOR, link.partnerMinor)
        }
        assertTrue(world.a.manager.link.value!!.offerer != world.b.manager.link.value!!.offerer)
        repeat(CHAT_ROUNDS) { round ->
            assertEquals(ChatSend.Sent, world.a.manager.sendChat(world.a.epoch(), byteArrayOf(round.toByte())))
            assertEquals(ChatSend.Sent, world.b.manager.sendChat(world.b.epoch(), byteArrayOf(round.toByte(), 1)))
        }
        runCurrent()
        assertEquals(List(CHAT_ROUNDS) { listOf(it.toByte()) }, toB.map { it.plaintext.toList() })
        assertEquals(List(CHAT_ROUNDS) { listOf(it.toByte(), 1) }, toA.map { it.plaintext.toList() })
        assertTrue(toB.all { it.epoch == world.b.epoch() })
        assertFalse("payloads are redacted", toB.first().toString().contains("0"))
    }

    @Test
    fun chatSendIsClosedForAnotherEpochOrNoSessionAndBusyWhenTheChannelIsFull() = runTest {
        val world = world()
        assertEquals(ChatSend.Closed, world.a.manager.sendChat(1, byteArrayOf(1)))
        openRoom(world)
        val epoch = world.a.epoch()
        assertEquals(ChatSend.Closed, world.a.manager.sendChat(epoch + 1, byteArrayOf(1)))
        assertEquals(ChatSend.Closed, world.a.manager.sendChat(epoch, ByteArray(ChatTransport.CHAT_PAYLOAD_MAX + 1)))
        world.a.connection.canSendControl = false
        assertEquals(ChatSend.Busy, world.a.manager.sendChat(epoch, byteArrayOf(1)))
        world.a.connection.canSendControl = true
        assertEquals(ChatSend.Sent, world.a.manager.sendChat(epoch, ByteArray(ChatTransport.CHAT_PAYLOAD_MAX)))
        world.a.manager.leaveRoom()
        settle()
        world.both.forEach { phone ->
            assertEquals(PeerState.Idle, phone.manager.room.value.state)
            assertNull(phone.manager.link.value)
        }
        assertEquals(ChatSend.Closed, world.a.manager.sendChat(epoch, byteArrayOf(1)))
    }

    @Test
    fun aCallReplacesTheQuietSessionAndRingsThePartner() {
        for (callerIsA in listOf(true, false)) {
            runTest {
                val world = world()
                openRoom(world)
                val (caller, callee) = if (callerIsA) world.a to world.b else world.b to world.a
                caller.manager.call()
                settle()
                assertTrue("the partner's phone rings for the call", callee.view.incomingCall)
                world.both.forEach { assertEquals(PeerState.Idle, it.manager.room.value.state) }
                callee.manager.call()
                settle()
                assertConnected(world)
                world.both.forEach { phone ->
                    assertTrue(checkNotNull(phone.manager.link.value).call)
                    assertTrue(phone.engine.lastMedia!!.audio)
                }
                // Leaving the quiet session never ends a call.
                world.a.manager.leaveRoom()
                settle()
                assertConnected(world)
                assertEquals(ChatSend.Sent, world.a.manager.sendChat(world.a.epoch(), byteArrayOf(1)))
            }
        }
    }

    @Test
    fun aQuietSessionNeverStartsDuringACallOrWhileRinging() = runTest {
        val world = world()
        world.a.manager.call()
        settle()
        assertTrue(world.b.view.incomingCall)
        world.b.manager.connectRoom()
        settle()
        assertTrue("still ringing", world.b.view.incomingCall)
        assertEquals(PeerState.Idle, world.b.manager.room.value.state)
        world.b.manager.call()
        settle()
        assertConnected(world)
        world.a.manager.connectRoom()
        settle()
        assertConnected(world)
        world.both.forEach { assertEquals(PeerState.Idle, it.manager.room.value.state) }
    }

    @Test
    fun aQuietSessionEndsQuietlyWhenThePartnerDoesNotJoin() = runTest {
        val world = world()
        world.b.allowed = false
        world.a.manager.connectRoom()
        settle()
        assertEquals(PeerState.Signaling, world.a.manager.room.value.state)
        advanceTimeBy(61.seconds)
        runCurrent()
        assertEquals(PeerState.Idle, world.a.manager.room.value.state)
        assertEquals(CallEnd.None, world.a.view.lastEnd)
        assertFalse(world.b.view.incomingCall)
        assertEquals(0, world.b.engine.opened)
    }

    @Test
    fun bothPhonesOpeningAQuietSessionAtOnceMergeIntoOne() = runTest {
        val world = world()
        world.a.manager.connectRoom()
        world.b.manager.connectRoom()
        settle()
        world.both.forEach { phone ->
            assertEquals(PeerState.Connected, phone.manager.room.value.state)
            assertFalse(phone.view.incomingCall)
        }
    }

    @Test
    fun aQuietSessionRefusesADescriptionWithMedia() = runTest {
        val world = world()
        world.b.engine.sdpExtra = "m=audio 9 UDP/TLS/RTP/SAVPF 111\r\n"
        wantRooms(world.b)
        world.a.manager.connectRoom()
        settle()
        val room = world.a.manager.room.value
        assertEquals(PeerState.Failed, room.state)
        assertTrue(room.securityAlert)
        assertEquals(ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED, room.error)
        assertNull(world.a.manager.link.value)
    }

    @Test
    fun aForgedChatFrameEndsTheSessionAsAnAttack() = runTest {
        val world = world()
        val toB = inbound(world.b)
        openRoom(world)
        world.network.inject(world.b.engine, SessionChannel.Chat, ByteArray(40) { 1 })
        runCurrent()
        assertEquals(PeerState.Failed, world.b.manager.room.value.state)
        assertTrue(world.b.manager.room.value.securityAlert)
        assertTrue(toB.isEmpty())
    }

    @Test
    fun aReplayedChatFrameEndsTheSessionAsAnAttack() = runTest {
        val world = world()
        val toB = inbound(world.b)
        var captured: ByteArray? = null
        world.network.onFrame = { _, channel, frame ->
            if (channel == SessionChannel.Chat) captured = frame.copyOf()
            frame
        }
        openRoom(world)
        assertEquals(ChatSend.Sent, world.a.manager.sendChat(world.a.epoch(), byteArrayOf(7)))
        runCurrent()
        assertEquals(1, toB.size)
        world.network.inject(world.b.engine, SessionChannel.Chat, checkNotNull(captured))
        runCurrent()
        assertEquals(1, toB.size)
        assertTrue(world.b.manager.room.value.securityAlert)
    }

    // ---- The transfer channel (M6, ADR-068) ---------------------------------------------------------------------

    private fun TestScope.transfers(phone: Phone): MutableList<TransferInbound> {
        val received = ArrayList<TransferInbound>()
        backgroundScope.launch { phone.manager.transferInbound.collect { received += it } }
        runCurrent()
        return received
    }

    @Test
    fun transferPayloadsFlowBothWaysInOrderOnAQuietSession() = runTest {
        val world = world()
        val toA = transfers(world.a)
        val toB = transfers(world.b)
        assertEquals(ChatSend.Closed, world.a.manager.sendTransfer(1, byteArrayOf(1)))
        openRoom(world)
        val epoch = world.a.epoch()
        val largest = ByteArray(TransferTransport.TRANSFER_PAYLOAD_MAX) { it.toByte() }
        assertEquals(ChatSend.Sent, world.a.manager.sendTransfer(epoch, largest))
        repeat(CHAT_ROUNDS) { round ->
            assertEquals(ChatSend.Sent, world.a.manager.sendTransfer(epoch, byteArrayOf(round.toByte())))
            assertEquals(ChatSend.Sent, world.b.manager.sendTransfer(world.b.epoch(), byteArrayOf(round.toByte(), 1)))
        }
        runCurrent()
        assertArrayEquals(largest, toB.first().plaintext)
        assertEquals(List(CHAT_ROUNDS) { listOf(it.toByte()) }, toB.drop(1).map { it.plaintext.toList() })
        assertEquals(List(CHAT_ROUNDS) { listOf(it.toByte(), 1) }, toA.map { it.plaintext.toList() })
        assertEquals(
            ChatSend.Closed,
            world.a.manager.sendTransfer(epoch, ByteArray(TransferTransport.TRANSFER_PAYLOAD_MAX + 1)),
        )
        assertEquals(ChatSend.Closed, world.a.manager.sendTransfer(epoch + 1, byteArrayOf(1)))
        world.a.connection.canSendControl = false
        assertEquals(ChatSend.Busy, world.a.manager.sendTransfer(epoch, byteArrayOf(1)))
        world.a.connection.canSendControl = true
        assertFalse("payloads are redacted", toB.last().toString().contains("plaintext"))
    }

    @Test
    fun aClosedTransferChannelStopsFilesButNeitherChatNorTheSession() = runTest {
        val world = world()
        openRoom(world)
        val epoch = world.a.epoch()
        world.a.connection.closeChannel(SessionChannel.Transfer)
        runCurrent()
        assertEquals(ChatSend.Closed, world.a.manager.sendTransfer(epoch, byteArrayOf(1)))
        assertEquals(ChatSend.Sent, world.a.manager.sendChat(epoch, byteArrayOf(1)))
        assertEquals(PeerState.Connected, world.a.manager.room.value.state)
        assertNotNull(world.a.manager.link.value)
    }

    @Test
    fun aForgedTransferFrameEndsTheSessionAsASecurityFailure() = runTest {
        val world = world()
        openRoom(world)
        world.network.inject(world.b.engine, SessionChannel.Transfer, ByteArray(64) { 1 })
        settle()
        assertNull(world.b.manager.link.value)
    }

    @Test
    fun duringACallFilesArePacedBelowTheMedia() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        val epoch = world.a.epoch()
        val chunk = ByteArray(TransferTransport.TRANSFER_PAYLOAD_MAX)
        var sent = 0
        while (sent < 10 && world.a.manager.sendTransfer(epoch, chunk) == ChatSend.Sent) sent++
        assertEquals("the burst allows two full frames", 2, sent)
        advanceTimeBy(1.seconds)
        runCurrent()
        assertEquals(ChatSend.Sent, world.a.manager.sendTransfer(epoch, chunk))
        assertEquals("chat is paced on its own bucket", ChatSend.Sent, world.a.manager.sendChat(epoch, byteArrayOf(1)))
    }

    @Test
    fun chatThatOvertakesThePartnersReadyIsKeptAndOpenedInOrder() = runTest {
        val world = world()
        val toA = inbound(world.a)
        val held = ArrayList<ByteArray>()
        // B's sealed control frames (its Ready first) are held back; its chat frames pass at once.
        world.network.onFrame = { from, channel, frame ->
            val sealedControl = channel == SessionChannel.Control && frame[0].toInt() and LOW_NIBBLE == SEALED
            if (from.engine === world.b.engine && sealedControl) {
                held += frame
                null
            } else {
                frame
            }
        }
        wantRooms(world.b)
        world.a.manager.connectRoom()
        settle()
        assertEquals(PeerState.Connected, world.b.manager.room.value.state)
        assertNull("A has not seen B's Ready", world.a.manager.link.value)
        repeat(3) { assertEquals(ChatSend.Sent, world.b.manager.sendChat(world.b.epoch(), byteArrayOf(it.toByte()))) }
        runCurrent()
        assertTrue(toA.isEmpty())
        world.network.onFrame = { _, _, frame -> frame }
        held.toList().forEach { world.network.inject(world.a.engine, SessionChannel.Control, it) }
        runCurrent()
        assertEquals(PeerState.Connected, world.a.manager.room.value.state)
        assertEquals(listOf<Byte>(0, 1, 2), toA.map { it.plaintext.single() })
    }

    @Test
    fun theCallViewIgnoresQuietSessionsEntirely() = runTest {
        val world = world()
        openRoom(world)
        world.a.manager.leaveRoom()
        settle()
        world.both.forEach { phone ->
            assertEquals(PeerState.Idle, phone.view.state)
            assertEquals(CallEnd.None, phone.view.lastEnd)
            assertFalse(phone.view.securityAlert)
        }
        // A new quiet session can start again right away.
        openRoom(world)
    }

    private companion object {
        const val RELATIONSHIP_SEED = 3L
        const val SENT_AT = 1_000L
        const val SLOW_OFFER_MILLIS = 10_000L
        const val CHAT_ROUNDS = 20
        const val QUALITY_RING = 60

        /** 32 replays of a two-candidate batch: exactly enough stale candidates to fill the 64-entry buffer. */
        const val STALE_REPLAYS = 32
        const val LOW_NIBBLE = 0x0F
        const val EXTENSION_SAMPLE_BIT = 40
        const val HANDSHAKE = 0
        const val SEALED = 1
        const val FLOOD = 1_100
        const val MAX_FRAMES_MEASURED = 10_000
    }
}
