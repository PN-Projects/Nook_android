package nook.core.rtc

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import nook.core.protocol.WireBytes
import nook.core.protocol.session.SessionChannel
import nook.core.protocol.signaling.FingerprintAlgorithm
import nook.core.protocol.signaling.HelloIntent
import nook.core.protocol.signaling.SessionDescription
import nook.core.protocol.signaling.SignalingMessage
import nook.core.signaling.SessionNonce
import nook.core.testing.FakeKeyWrapper
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The peer session state machine end to end between two in-process phones over a fake engine and fake signaling
 * (TESTING_STRATEGY.md, M4 acceptance): consent, glare, binding of fingerprints, the application handshake, timeouts,
 * reconnect and fail-closed behaviour.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PeerSessionManagerTest {

    private fun <T> Outcome<T>.value(): T = (this as? Outcome.Success)?.value ?: throw AssertionError("$this")

    private fun keys(seed: Long): LocalIdentityKeys {
        val random = SeededRandomSource(seed)
        return IdentityKeyManager(FakeKeyWrapper(random), random, nook.core.testing.FakeClock()).create().value().second
    }

    private inner class Phone(
        scope: CoroutineScope,
        test: TestScope,
        val signaling: FakeSignaling,
        network: FakeNetwork,
        private val seed: Long,
        private val partnerSeed: Long,
        private val relationshipSeed: Long = RELATIONSHIP_SEED,
    ) {
        val engine = FakeRtcEngine(network)
        var locked = false
        private val partner = keys(partnerSeed)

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
            identity = { if (locked) failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE) else Outcome.Success(peerIdentity()) },
            iceConfig = { IceConfig(emptyList()) },
            clock = SchedulerClock(test.testScheduler),
            random = SeededRandomSource(seed + 100),
            appVersionCode = 1,
        )

        val view get() = manager.view.value
        val isOfferer: Boolean get() = peerIdentity().use { it.isOfferer }
    }

    private class World(val a: Phone, val b: Phone, val network: FakeNetwork) {
        val offerer get() = if (a.isOfferer) a else b
        val answerer get() = if (a.isOfferer) b else a
    }

    private fun TestScope.world(bRelationshipSeed: Long = RELATIONSHIP_SEED): World {
        val network = FakeNetwork()
        val (sa, sb) = FakeSignaling.pair()
        val a = Phone(backgroundScope, this, sa, network, seed = 1, partnerSeed = 2)
        val b = Phone(backgroundScope, this, sb, network, 2, partnerSeed = 1, relationshipSeed = bRelationshipSeed)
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
        assertEquals("${world.a.view} | ${world.b.view}", PeerState.Connected, world.a.view.state)
        assertEquals("${world.a.view} | ${world.b.view}", PeerState.Connected, world.b.view.state)
    }

    @Test
    fun eitherPhoneCanCallAndBothConnectThenHangUp() {
        for (callerIsA in listOf(true, false)) runTest {
            val world = world()
            val (caller, callee) = if (callerIsA) world.a to world.b else world.b to world.a
            connect(world, caller, callee)
            listOf(world.a, world.b).forEach { phone ->
                assertFalse(phone.view.incomingCall)
                assertEquals(PathKind.Direct, phone.view.path)
                assertNotNull(phone.view.connectedAtMillis)
                assertEquals(true, phone.view.partner?.microphoneOn)
                assertFalse(phone.view.securityAlert)
                assertEquals(1, phone.engine.opened)
            }
            // No stray timer may end a healthy call.
            advanceTimeBy(10.minutes)
            runCurrent()
            assertEquals(PeerState.Connected, world.a.view.state)

            caller.manager.hangup()
            settle()
            assertEquals(PeerState.Idle, caller.view.state)
            assertEquals(CallEnd.YouHungUp, caller.view.lastEnd)
            assertEquals(PeerState.Idle, callee.view.state)
            assertEquals(CallEnd.PartnerHungUp, callee.view.lastEnd)
            assertTrue(world.network.connections.all { it.closed })
        }
    }

    @Test
    fun mediaControlsReachTheEngineAndThePartner() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        val connection = world.network.connections.first { it.engine === world.a.engine }
        world.a.manager.setMicrophone(false)
        world.a.manager.setCamera(false)
        world.a.manager.switchCamera()
        world.a.manager.setSpeakerphone(false)
        settle()
        assertFalse(connection.microphone)
        assertFalse(connection.camera)
        assertFalse(connection.speaker)
        assertEquals(1, connection.cameraSwitches)
        assertEquals(false, world.b.view.partner?.microphoneOn)
        assertEquals(false, world.b.view.partner?.cameraOn)
        assertEquals(PeerState.Connected, world.b.view.state)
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
        assertEquals(PeerState.Connected, world.a.view.state)
        assertEquals(PeerState.Connected, world.b.view.state)
        assertEquals(1, world.a.engine.opened)
        assertEquals(1, world.b.engine.opened)
        val offers = (world.a.signaling.sent + world.b.signaling.sent).count { it is SignalingMessage.Offer }
        assertEquals(1, offers)
    }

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
        assertEquals(0, world.answerer.engine.opened)
    }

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
        connectExpectingFailure(world)
        assertEquals(PeerState.Failed, world.answerer.view.state)
        assertEquals(ErrorCode.CRYPTO_FINGERPRINT_MISMATCH, world.answerer.view.error)
        assertTrue(world.answerer.view.securityAlert)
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
        connectExpectingFailure(world)
        advanceTimeBy(15.seconds)
        runCurrent()
        assertTrue(world.offerer.view.securityAlert || world.answerer.view.securityAlert)
        listOf(world.a, world.b).forEach { assertEquals(PeerState.Failed, it.view.state) }
    }

    @Test
    fun aDifferentRelationshipSecretNeverConnects() = runTest {
        val world = world(bRelationshipSeed = 99)
        connectExpectingFailure(world)
        advanceTimeBy(15.seconds)
        runCurrent()
        listOf(world.a, world.b).forEach { assertEquals(PeerState.Failed, it.view.state) }
        assertTrue(world.a.view.securityAlert || world.b.view.securityAlert)
    }

    private fun TestScope.connectExpectingFailure(world: World) {
        world.a.manager.call()
        settle()
        world.b.manager.call()
        settle()
        assertFalse(world.a.view.state == PeerState.Connected && world.b.view.state == PeerState.Connected)
    }

    @Test
    fun noUsablePathFailsWithTheIceTimeout() = runTest {
        val world = world()
        world.network.connectable = false
        world.a.manager.call()
        settle()
        world.b.manager.call()
        settle()
        assertEquals(PeerState.Connecting, world.a.view.state)
        advanceTimeBy(31.seconds)
        runCurrent()
        listOf(world.a, world.b).forEach {
            assertEquals(PeerState.Failed, it.view.state)
            assertEquals(ErrorCode.PEER_ICE_TIMEOUT, it.view.error)
            assertFalse(it.view.securityAlert)
        }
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
        listOf(world.a, world.b).forEach { assertEquals(PeerState.Connected, it.view.state) }
        assertEquals(since, world.a.view.connectedAtMillis)
        val offererConnection = world.network.connections.first { it.engine === world.offerer.engine }
        assertEquals(1, offererConnection.restartOffers)
    }

    @Test
    fun reconnectGivesUpAfterTheLimit() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.network.connectable = false
        world.network.breakLink()
        advanceTimeBy(10.minutes)
        runCurrent()
        listOf(world.a, world.b).forEach { assertEquals(PeerState.Failed, it.view.state) }
        val offererConnection = world.network.connections.first { it.engine === world.offerer.engine }
        assertEquals(SessionTimeouts().maxReconnects, offererConnection.restartOffers)
    }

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
        world.network.inject(world.b.engine, SessionChannel.Control, captured!!)
        settle()
        assertEquals(PeerState.Failed, world.b.view.state)
        assertEquals(ErrorCode.SIGNALING_REPLAY_REJECTED, world.b.view.error)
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

    @Test
    fun aPartnerWhoRestartedCanCallAgain() = runTest {
        val world = world()
        connect(world, world.a, world.b)
        world.b.signaling.send(SignalingMessage.Hello(HelloIntent.Connect), SessionNonce.random(SeededRandomSource(5)))
        settle()
        assertEquals(PeerState.Idle, world.a.view.state)
        assertTrue(world.a.view.incomingCall)
    }

    private companion object {
        const val RELATIONSHIP_SEED = 3L
    }
}
