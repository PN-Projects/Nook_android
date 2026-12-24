@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // advanceTimeBy and runCurrent drive virtual time.

package nook.feature.pairing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.common.result.errorOrNull
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.identity.IdentityKeyManager
import nook.core.crypto.identity.LocalIdentityKeys
import nook.core.protocol.WireBytes
import nook.core.protocol.pairing.InvitationCodec
import nook.core.protocol.pairing.PairAbortReason
import nook.core.protocol.pairing.PairingMessage
import nook.core.signaling.Broker
import nook.core.signaling.BrokerFanout
import nook.core.signaling.BrokerState
import nook.core.signaling.Brokers
import nook.core.signaling.PairingCipher
import nook.core.signaling.PairingReplayGuard
import nook.core.signaling.PairingRole
import nook.core.signaling.pairing.Invitations
import nook.core.signaling.pairing.PairingHandshake
import nook.core.storage.db.VerificationState
import nook.core.storage.partner.IdentityStore
import nook.core.storage.partner.PartnerCapability
import nook.core.storage.partner.PartnerStatus
import nook.core.storage.partner.PartnerTrust
import nook.core.testing.ChaosProfile
import nook.core.testing.FakeKeyWrapper
import nook.core.testing.InMemorySignalingHub
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

private fun <T> Outcome<T>.value(): T =
    (this as? Outcome.Success)?.value ?: throw AssertionError("expected success: $this")

private fun Outcome<*>.code(): ErrorCode? = errorOrNull()?.code

/**
 * M3 acceptance over the in-memory hub (ROADMAP.md M3; TESTING_STRATEGY.md, "Pairing and Identity"): two phones pair
 * through simulated brokers; a mismatch aborts both; expiry, single use, tampering, replay, a forged handshake,
 * identity change, revoke and re-pair, lock and resume, and lossy networks.
 */
@Suppress("LargeClass") // One two-phone fixture (Phone, World) serves every pairing and restore scenario.
class PairingCoordinatorTest {
    private class Phone(seed: Long, brokers: List<Broker>, clock: NookClock, scope: CoroutineScope) {
        val random = SeededRandomSource(seed)
        val records = InMemoryPartnerRecords()
        val wrapper = FakeKeyWrapper(random)
        val identities = IdentityStore(records, IdentityKeyManager(wrapper, random, clock))
        val trust = PartnerTrust(records)
        val fanout = BrokerFanout(brokers, clock, random)
        val coordinator = PairingCoordinator(records, identities, wrapper, fanout, trust, clock, random, scope)
        val phase get() = coordinator.phase.value

        suspend fun setUp(): Phone {
            identities.create().value().close()
            coordinator.resume()
            return this
        }

        suspend fun keys(): LocalIdentityKeys = identities.unlock().value()

        fun code(): String = (phase as PairingPhase.Inviting).code

        fun words(): List<String> = (phase as PairingPhase.Comparing).words

        fun relationship(): ByteArray {
            val row = requireNotNull(records.partnerRow)
            val fingerprint = row.identityHash.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            return wrapper.unwrap(
                row.wrappedRelationshipSecret,
                DomainLabel.WrapRelationshipSecret.associatedData(fingerprint)
            ).value().use { secret -> secret.read { it.copyOf() } }
        }

        suspend fun lock() {
            coordinator.pause()
            records.locked = true
        }

        suspend fun unlock() {
            records.locked = false
            coordinator.resume()
        }
    }

    private class World(scope: TestScope, profile: ChaosProfile = ChaosProfile.Normal) {
        val clock = SchedulerClock(scope.testScheduler)
        val hubs = List(2) { InMemorySignalingHub(scope.backgroundScope, seed = 77L + it, profile = profile) }
        val brokers get() = hubs.mapIndexed { index, hub -> hub.broker("broker-${index + 1}") }

        fun phone(seed: Long, scope: TestScope) = Phone(seed, brokers, clock, scope.backgroundScope)
    }

    private fun TestScope.until(limitMillis: Long = 120_000, condition: () -> Boolean) {
        var waited = 0L
        runCurrent()
        while (!condition()) {
            check(waited < limitMillis) { "condition not met within $limitMillis ms" }
            advanceTimeBy(STEP_MILLIS)
            runCurrent()
            waited += STEP_MILLIS
        }
    }

    /** Invite, join, and wait until both phones show the safety words. */
    private suspend fun TestScope.compare(alice: Phone, bob: Phone) {
        alice.coordinator.createInvitation().value()
        bob.coordinator.join(alice.code()).value()
        until { alice.phase is PairingPhase.Comparing && bob.phase is PairingPhase.Comparing }
    }

    private suspend fun TestScope.pairAndVerify(alice: Phone, bob: Phone) {
        compare(alice, bob)
        alice.coordinator.confirmMatch()
        bob.coordinator.confirmMatch()
        until { alice.phase == PairingPhase.Verified && bob.phase == PairingPhase.Verified }
    }

    @Test
    fun `two phones pair, compare the same words and both end Verified with the same relationship secret`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        compare(alice, bob)
        assertEquals(alice.words(), bob.words())
        // Unverified while comparing (FR-PAIR-5): chat only.
        assertEquals(ErrorCode.PEER_UNVERIFIED, alice.trust.check(PartnerCapability.Calls).code())
        assertTrue(alice.trust.check(PartnerCapability.Chat) is Outcome.Success)
        alice.coordinator.confirmMatch()
        until { (bob.phase as? PairingPhase.Comparing)?.partnerConfirmed == true }
        assertTrue(alice.phase is PairingPhase.Comparing)
        bob.coordinator.confirmMatch()
        until { alice.phase == PairingPhase.Verified && bob.phase == PairingPhase.Verified }
        assertEquals(VerificationState.Verified, alice.records.partnerRow?.verificationState)
        assertEquals(VerificationState.Verified, bob.records.partnerRow?.verificationState)
        assertEquals(bob.keys().fingerprint.toHex(), alice.records.partnerRow?.identityHash)
        assertEquals(alice.keys().fingerprint.toHex(), bob.records.partnerRow?.identityHash)
        assertTrue(alice.relationship().contentEquals(bob.relationship()))
        // The rows stay through the linger, then go (ADR-047 item 4).
        assertNotNull(alice.records.pending)
        until { alice.records.pending == null && bob.records.pending == null }
        assertTrue(alice.trust.check(PartnerCapability.Vault) is Outcome.Success)
        assertTrue(bob.trust.status.value is PartnerStatus.Paired)
        // One partner only (FR-PAIR-6).
        assertEquals(ErrorCode.PEER_ALREADY_PAIRED, alice.coordinator.createInvitation().code())
    }

    @Test
    fun `it does not match aborts on both phones and leaves no partner`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        compare(alice, bob)
        alice.coordinator.confirmMatch()
        bob.coordinator.rejectMatch()
        until { alice.phase is PairingPhase.Failed }
        assertEquals(PairingPhase.Failed(PairingFailure.PartnerSaidNoMatch), alice.phase)
        assertEquals(PairingPhase.Failed(PairingFailure.WordsDidNotMatch), bob.phase)
        assertNull(alice.records.partnerRow)
        assertNull(bob.records.partnerRow)
        assertNull(alice.records.pending)
        assertEquals(PartnerStatus.None, alice.trust.status.value)
    }

    @Test
    fun `after pairing, removing, and a cancelled invitation, a mismatch still reaches the inviter (E2E regression)`() =
        runTest {
            val world = World(this)
            val alice = world.phone(1, this).setUp()
            val bob = world.phone(2, this).setUp()
            pairAndVerify(alice, bob)
            advanceTimeBy(70_000)
            runCurrent()
            bob.coordinator.revokePartner(block = false).value()
            alice.coordinator.revokePartner(block = false).value()
            // Own invitation, cancelled: its aborts go out in the background, then its connections close.
            alice.coordinator.createInvitation().value()
            alice.coordinator.cancel()
            advanceTimeBy(1_000)
            compare(alice, bob)
            // Long enough for the cancelled run's detached publisher to finish and close its subscription.
            advanceTimeBy(30_000)
            runCurrent()
            assertTrue(
                "inviter has a live broker connection while comparing",
                alice.fanout.health.value.any { it.state == BrokerState.Connected },
            )
            bob.coordinator.rejectMatch()
            until { alice.phase is PairingPhase.Failed }
            assertEquals(PairingPhase.Failed(PairingFailure.PartnerSaidNoMatch), alice.phase)
        }

    @Test
    fun `an invitation expires after 30 minutes on the inviter and cannot be joined afterwards`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        alice.coordinator.createInvitation().value()
        val code = alice.code()
        advanceTimeBy(31.minutes)
        until { alice.phase is PairingPhase.Failed }
        assertEquals(PairingPhase.Failed(PairingFailure.InvitationExpired), alice.phase)
        assertNull(alice.records.pending)
        assertEquals(ErrorCode.SIGNALING_INVITATION_EXPIRED, bob.coordinator.join(code).code())
    }

    @Test
    fun `an invitation is single use - a second invitee is never answered and a reused code is refused`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        val carol = world.phone(3, this).setUp()
        alice.coordinator.createInvitation().value()
        val code = alice.code()
        bob.coordinator.join(code).value()
        until { alice.phase is PairingPhase.Comparing && bob.phase is PairingPhase.Comparing }
        // Carol got the same invitation (forwarded, or read in the messenger): she can start, but is never answered.
        carol.coordinator.join(code).value()
        advanceTimeBy(60_000)
        runCurrent()
        assertTrue(carol.phase is PairingPhase.Joining)
        assertEquals(alice.words(), bob.words())
        // Bob cannot use the same invitation a second time on his phone (ADR-044 item 5).
        bob.coordinator.cancel()
        until { alice.phase is PairingPhase.Failed }
        // Carol's PairInit reached Alice while comparing: counted, so the result carries the interference sentence.
        assertEquals(PairingPhase.Failed(PairingFailure.PartnerCancelled, interference = true), alice.phase)
    }

    @Test
    fun `the invitee refuses an invitation it already used`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        alice.coordinator.createInvitation().value()
        val code = alice.code()
        bob.coordinator.join(code).value()
        bob.coordinator.cancel()
        assertEquals(ErrorCode.SIGNALING_INVITATION_USED, bob.coordinator.join(code).code())
    }

    @Test
    fun `a tampered invitation is refused before any network activity`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        alice.coordinator.createInvitation().value()
        val code = alice.code()
        val at = InvitationCodec.PREFIX.length + 40
        val tampered = code.substring(0, at) + (if (code[at] == 'A') 'B' else 'A') + code.substring(at + 1)
        assertEquals(ErrorCode.SIGNALING_INVITATION_INVALID, bob.coordinator.join(tampered).code())
        assertEquals(ErrorCode.SIGNALING_INVITATION_SELF, alice.coordinator.join(code).code())
        assertTrue(bob.phase is PairingPhase.Idle)
    }

    @Test
    fun `replayed pairing frames change nothing before or after verification`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        compare(alice, bob)
        val words = alice.words()
        val recorded = world.hubs.flatMap { hub -> synchronized(hub.published) { hub.published.toList() } }
        recorded.forEach { (topic, payload) -> world.hubs.forEach { it.inject(topic, payload) } }
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(words, alice.words())
        assertEquals(words, bob.words())
        alice.coordinator.confirmMatch()
        bob.coordinator.confirmMatch()
        until { alice.phase == PairingPhase.Verified && bob.phase == PairingPhase.Verified }
        val all = world.hubs.flatMap { hub -> synchronized(hub.published) { hub.published.toList() } }
        all.forEach { (topic, payload) -> world.hubs.forEach { it.inject(topic, payload) } }
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(PairingPhase.Verified, alice.phase)
        assertEquals(VerificationState.Verified, bob.records.partnerRow?.verificationState)
    }

    @Test
    fun `a forged PairResponse from someone holding the invitation aborts with the security warning`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        val mallory = world.phone(3, this).setUp()
        alice.coordinator.createInvitation().value()
        val code = alice.code()
        // Alice's phone locks before Bob joins; Mallory read the invitation in the messenger.
        alice.lock()
        bob.coordinator.join(code).value()
        until { world.hubs.any { hub -> synchronized(hub.published) { hub.published.isNotEmpty() } } }
        val invitation = InvitationCodec.parseText(code, Brokers.defaults.size).value()
        val topic = Invitations.topic(invitation).value()
        val secret = SecretBytes.adopt(invitation.pairingSecret())
        val asInviter = PairingCipher.create(secret, PairingRole.Inviter, world.clock, mallory.random).value()
        val init = world.hubs.flatMap { hub -> synchronized(hub.published) { hub.published.toList() } }
            .firstNotNullOf { (_, frame) -> (asInviter.open(frame) as? Outcome.Success)?.value?.message }
            as PairingMessage.PairInit
        val forged = PairingHandshake.respond(invitation, mallory.keys(), init, mallory.random).value().response
        world.hubs.forEach { it.inject(topic, asInviter.seal(forged).value()) }
        until { bob.phase is PairingPhase.Failed }
        assertEquals(PairingPhase.Failed(PairingFailure.SecurityCheckFailed), bob.phase)
        assertNull(bob.records.partnerRow)
    }

    @Test
    fun `an invitation from a different identity while paired is an identity change that needs a choice`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        val dave = world.phone(4, this).setUp()
        pairAndVerify(alice, bob)
        bob.coordinator.dismiss()
        dave.coordinator.createInvitation().value()
        val daveCode = dave.code()
        assertEquals(ErrorCode.CRYPTO_IDENTITY_CHANGED, bob.coordinator.join(daveCode).code())
        // Nothing changed: Alice is still the verified partner.
        assertEquals(VerificationState.Verified, bob.records.partnerRow?.verificationState)
        assertEquals(alice.keys().fingerprint.toHex(), bob.records.partnerRow?.identityHash)
        // The person chooses to replace: Alice is removed (not blocked, ADR-047 item 7: the new invitation is not yet
        // authenticated) and the new pairing must be verified again.
        bob.coordinator.join(daveCode, replacePartner = true).value()
        until { bob.phase is PairingPhase.Comparing && dave.phase is PairingPhase.Comparing }
        assertEquals(VerificationState.Unverified, bob.records.partnerRow?.verificationState)
        assertTrue(bob.records.revoked.isEmpty())
        assertEquals(ErrorCode.PEER_UNVERIFIED, bob.trust.check(PartnerCapability.Media).code())
    }

    @Test
    fun `a revoked identity can never pair again, and a fresh identity can`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        pairAndVerify(alice, bob)
        bob.coordinator.revokePartner(block = true).value()
        assertEquals(PartnerStatus.None, bob.trust.status.value)
        assertEquals(ErrorCode.PEER_NO_PARTNER, bob.trust.check(PartnerCapability.Chat).code())
        alice.coordinator.revokePartner(block = true).value()
        alice.coordinator.createInvitation().value()
        assertEquals(ErrorCode.PEER_REVOKED, bob.coordinator.join(alice.code()).code())
        alice.coordinator.cancel()
        // Alice reinstalls: a fresh identity pairs and verifies.
        val alice2 = world.phone(11, this).setUp()
        pairAndVerify(alice2, bob)
        assertEquals(alice2.keys().fingerprint.toHex(), bob.records.partnerRow?.identityHash)
    }

    @Test
    fun `locking mid-comparison keeps the pairing, and it resumes after unlock`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        compare(alice, bob)
        val words = alice.words()
        alice.lock()
        assertEquals(PairingPhase.Locked, alice.phase)
        assertNotNull(alice.records.pending)
        bob.coordinator.confirmMatch()
        advanceTimeBy(20_000)
        alice.unlock()
        assertEquals(words, alice.words())
        alice.coordinator.confirmMatch()
        until { alice.phase == PairingPhase.Verified && bob.phase == PairingPhase.Verified }
    }

    @Test
    fun `the invitee locking mid-comparison resumes with the same words`() = runTest {
        // Regression: the stored role byte must be read exactly once for every role (invitee id 2 exposed it).
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        compare(alice, bob)
        val words = bob.words()
        bob.lock()
        assertEquals(PairingPhase.Locked, bob.phase)
        bob.unlock()
        assertEquals(words, bob.words())
        bob.coordinator.confirmMatch()
        alice.coordinator.confirmMatch()
        until { alice.phase == PairingPhase.Verified && bob.phase == PairingPhase.Verified }
    }

    @Test
    fun `the inviter's invitation survives a lock while it is being sent`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        alice.coordinator.createInvitation().value()
        val code = alice.code()
        alice.lock()
        bob.coordinator.join(code).value()
        advanceTimeBy(30_000)
        alice.unlock()
        until { alice.phase is PairingPhase.Comparing && bob.phase is PairingPhase.Comparing }
        assertEquals(alice.words(), bob.words())
    }

    @Test
    fun `unconfirmed words time out on both phones and the unverified partner is discarded`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        compare(alice, bob)
        advanceTimeBy(31.minutes)
        until { alice.phase is PairingPhase.Failed && bob.phase is PairingPhase.Failed }
        assertEquals(PairingPhase.Failed(PairingFailure.VerificationTimedOut), alice.phase)
        assertNull(alice.records.partnerRow)
        assertNull(bob.records.partnerRow)
    }

    @Test
    fun `pairing completes over lossy, duplicating, reordering brokers`() = runTest {
        listOf(ChaosProfile.Loss10, ChaosProfile.Messy).forEach { profile ->
            val world = World(this, profile)
            val alice = world.phone(21, this).setUp()
            val bob = world.phone(22, this).setUp()
            pairAndVerify(alice, bob)
            assertTrue(alice.relationship().contentEquals(bob.relationship()))
        }
    }

    @Test
    fun `replacing a partner changes nothing when the commit fails`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        val dave = world.phone(4, this).setUp()
        pairAndVerify(alice, bob)
        dave.coordinator.createInvitation().value()
        bob.records.failBeginJoin = ErrorCode.STORAGE_IO
        assertEquals(ErrorCode.STORAGE_IO, bob.coordinator.join(dave.code(), replacePartner = true).code())
        // ADR-047 item 1: Alice is neither removed nor blocked, and the gate still sees her as verified.
        assertEquals(alice.keys().fingerprint.toHex(), bob.records.partnerRow?.identityHash)
        assertTrue(bob.records.revoked.isEmpty())
        assertTrue(bob.trust.check(PartnerCapability.Calls) is Outcome.Success)
        // The earlier run (Bob's linger) is untouched, and so is what the screen shows.
        assertEquals(PairingPhase.Verified, bob.phase)
    }

    @Test
    fun `a third phone holding the invitation cannot end the comparison, but is reported`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        val carol = world.phone(3, this).setUp()
        alice.coordinator.createInvitation().value()
        val code = alice.code()
        val invitation = InvitationCodec.parseText(code, Brokers.defaults.size).value()
        val topic = Invitations.topic(invitation).value()
        bob.coordinator.join(code).value()
        until { alice.phase is PairingPhase.Comparing && bob.phase is PairingPhase.Comparing }
        // Carol, who also has the invitation, sends unauthenticated aborts in both directions (ADR-047 item 2).
        val secret = { SecretBytes.adopt(invitation.pairingSecret()) }
        val asInvitee = PairingCipher.create(secret(), PairingRole.Invitee, world.clock, carol.random).value()
        val asInviter = PairingCipher.create(secret(), PairingRole.Inviter, world.clock, carol.random).value()
        // One per reason, spread over the hubs, so the count stays below the poison threshold (tested separately).
        // Since re-review 4 H-A every one of them is counted: a forged frame no longer hides behind a used counter.
        PairAbortReason.entries.forEachIndexed { index, reason ->
            val hub = world.hubs[index % world.hubs.size]
            hub.inject(topic, asInvitee.seal(PairingMessage.PairAbort(reason)).value())
            hub.inject(topic, asInviter.seal(PairingMessage.PairAbort(reason)).value())
        }
        advanceTimeBy(5_000)
        runCurrent()
        assertTrue(alice.phase is PairingPhase.Comparing)
        assertTrue(bob.phase is PairingPhase.Comparing)
        // They were security events: a later failure carries the security sentence.
        advanceTimeBy(31.minutes)
        until { alice.phase is PairingPhase.Failed && bob.phase is PairingPhase.Failed }
        assertEquals(PairingPhase.Failed(PairingFailure.VerificationTimedOut, interference = true), alice.phase)
        assertEquals(PairingPhase.Failed(PairingFailure.VerificationTimedOut, interference = true), bob.phase)
    }

    @Test
    fun `eight security events end the pairing with the security warning`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        val carol = world.phone(3, this).setUp()
        alice.coordinator.createInvitation().value()
        val invitation = InvitationCodec.parseText(alice.code(), Brokers.defaults.size).value()
        val topic = Invitations.topic(invitation).value()
        bob.coordinator.join(alice.code()).value()
        until { alice.phase is PairingPhase.Comparing && bob.phase is PairingPhase.Comparing }
        // Counters are time based: move the clock on so the forged counters do not collide with bob's accepted ones
        // (a collision is dropped as a replay, which is also safe but not what this test measures).
        advanceTimeBy(1.seconds)
        val asInvitee = PairingCipher.create(
            SecretBytes.adopt(invitation.pairingSecret()),
            PairingRole.Invitee,
            world.clock,
            carol.random,
        ).value()
        repeat(PAIRING_POISON_THRESHOLD) {
            val forged = PairingMessage.PairVerified(WireBytes.of(carol.random.nextBytes(32)))
            world.hubs.first().inject(topic, asInvitee.seal(forged).value())
        }
        until { alice.phase is PairingPhase.Failed }
        assertEquals(PairingPhase.Failed(PairingFailure.SecurityCheckFailed, interference = true), alice.phase)
        assertNull(alice.records.partnerRow)
    }

    @Test
    fun `a failed completion sends no verified token, so the partner never verifies alone`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        compare(alice, bob)
        alice.coordinator.confirmMatch()
        until { (bob.phase as? PairingPhase.Comparing)?.partnerConfirmed == true }
        bob.records.failCompletion = ErrorCode.STORAGE_IO
        bob.coordinator.confirmMatch()
        until { alice.phase is PairingPhase.Failed && bob.phase is PairingPhase.Failed }
        assertEquals(PairingPhase.Failed(PairingFailure.Storage), bob.phase)
        assertEquals(PairingPhase.Failed(PairingFailure.PartnerCancelled), alice.phase)
        assertNull(alice.records.partnerRow)
        assertNull(bob.records.partnerRow)
    }

    @Test
    fun `it matches after the deadline abort does nothing`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        compare(alice, bob)
        alice.coordinator.confirmMatch()
        until { (bob.phase as? PairingPhase.Comparing)?.partnerConfirmed == true }
        advanceTimeBy(30.minutes)
        until { bob.phase is PairingPhase.Failed }
        bob.coordinator.confirmMatch()
        runCurrent()
        assertEquals(PairingPhase.Failed(PairingFailure.VerificationTimedOut), bob.phase)
        assertNull(bob.records.partnerRow)
        assertNull(bob.records.pending)
        until { alice.phase is PairingPhase.Failed }
        assertNull(alice.records.partnerRow)
    }

    @Test
    fun `a lock during the linger resumes it, and the row goes when it ends`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        pairAndVerify(alice, bob)
        bob.lock()
        assertNotNull(bob.records.pending)
        bob.unlock()
        // Lingering quietly: the room shows, not the pairing screens.
        assertEquals(PairingPhase.Idle, bob.phase)
        assertEquals(VerificationState.Verified, bob.records.partnerRow?.verificationState)
        until { bob.records.pending == null }
    }

    @Test
    fun `an unreadable stored comparison removes the unverified partner it pinned`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        compare(alice, bob)
        bob.lock()
        bob.records.corruptPending()
        bob.unlock()
        assertEquals(PairingPhase.Failed(PairingFailure.Storage), bob.phase)
        assertNull(bob.records.partnerRow)
        assertNull(bob.records.pending)
        assertEquals(PartnerStatus.None, bob.trust.status.value)
    }

    @Test
    fun `removing without blocking lets the same two phones pair again`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        pairAndVerify(alice, bob)
        alice.coordinator.dismiss()
        bob.coordinator.dismiss()
        // The two-generals residue repaired by hand (ADR-047 item 7): both remove, neither blocks.
        alice.coordinator.revokePartner(block = false).value()
        bob.coordinator.revokePartner(block = false).value()
        assertTrue(bob.records.revoked.isEmpty())
        pairAndVerify(alice, bob)
        assertEquals(alice.keys().fingerprint.toHex(), bob.records.partnerRow?.identityHash)
    }

    @Test
    fun `a cancel after it matches rolls back a partner that already verified, so both agree`() = runTest {
        // Re-review M4: Alice verifies and lingers; Bob cancels before her token reaches him.
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        compare(alice, bob)
        bob.coordinator.confirmMatch()
        until { (alice.phase as? PairingPhase.Comparing)?.partnerConfirmed == true }
        alice.coordinator.confirmMatch()
        assertEquals(PairingPhase.Verified, alice.phase)
        bob.coordinator.cancel()
        until { alice.phase is PairingPhase.Failed }
        assertEquals(PairingPhase.Failed(PairingFailure.PartnerCancelled), alice.phase)
        assertNull(alice.records.partnerRow)
        assertNull(bob.records.partnerRow)
        assertTrue("rolled back, not blocked", alice.records.revoked.isEmpty())
    }

    @Test
    fun `an inviter that fails before the PairConfirm proves its abort to the comparing invitee`() = runTest {
        // Re-review M1/M3: the abort carries a TH1 proof, so Bob ends cleanly instead of comparing for 30 minutes.
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        alice.records.failPin = ErrorCode.STORAGE_IO
        alice.coordinator.createInvitation().value()
        bob.coordinator.join(alice.code()).value()
        until { alice.phase is PairingPhase.Failed && bob.phase is PairingPhase.Failed }
        assertEquals(PairingPhase.Failed(PairingFailure.Storage), alice.phase)
        assertEquals(PairingPhase.Failed(PairingFailure.PartnerCancelled), bob.phase)
        assertNull(bob.records.partnerRow)
        assertNull(bob.records.pending)
    }

    @Test
    fun `a rejected comparison whose discard failed never resumes after unlock`() = runTest {
        // Re-review M2.
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        compare(alice, bob)
        bob.records.failDiscards = 1
        bob.coordinator.rejectMatch()
        assertEquals(PairingPhase.Failed(PairingFailure.WordsDidNotMatch), bob.phase)
        assertNotNull("the discard failed", bob.records.pending)
        bob.lock()
        bob.unlock()
        assertNull(bob.records.pending)
        assertNull(bob.records.partnerRow)
        assertFalse(bob.phase is PairingPhase.Comparing)
        until { alice.phase is PairingPhase.Failed }
        assertEquals(PairingPhase.Failed(PairingFailure.PartnerSaidNoMatch), alice.phase)
    }

    @Test
    fun `a failed join leaves the pairing already running untouched`() = runTest {
        // Re-review M5 (ADR-047 item 1).
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        val carol = world.phone(3, this).setUp()
        bob.coordinator.createInvitation().value()
        val bobCode = bob.code()
        alice.coordinator.createInvitation().value()
        bob.records.failBeginJoin = ErrorCode.STORAGE_IO
        assertEquals(ErrorCode.STORAGE_IO, bob.coordinator.join(alice.code()).code())
        assertEquals(bobCode, bob.code())
        assertNotNull(bob.records.pending)
        carol.coordinator.join(bobCode).value()
        until { bob.phase is PairingPhase.Comparing && carol.phase is PairingPhase.Comparing }
        assertEquals(bob.words(), carol.words())
    }

    @Test
    fun `an invitee locked while waiting for the answer resumes and completes`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        alice.coordinator.createInvitation().value()
        val code = alice.code()
        alice.lock()
        bob.coordinator.join(code).value()
        bob.lock()
        assertNotNull(bob.records.pending)
        bob.unlock()
        assertTrue(bob.phase is PairingPhase.Joining)
        alice.unlock()
        until { alice.phase is PairingPhase.Comparing && bob.phase is PairingPhase.Comparing }
        assertEquals(alice.words(), bob.words())
    }

    @Test
    fun `a flooded replay guard still lets the partner's verified token through`() = runTest {
        // Re-review 3 H-1: a holder of the invitation fills Alice's guard with frames she drops without counting
        // (repeats of Bob's PairInit keys). Bob's token is authenticated by the handshake secret, so it must still
        // arrive.
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        alice.coordinator.createInvitation().value()
        val invitation = InvitationCodec.parseText(alice.code(), Brokers.defaults.size).value()
        val topic = Invitations.topic(invitation).value()
        bob.coordinator.join(alice.code()).value()
        until { alice.phase is PairingPhase.Comparing && bob.phase is PairingPhase.Comparing }
        alice.coordinator.confirmMatch()
        until { (bob.phase as? PairingPhase.Comparing)?.partnerConfirmed == true }
        val attacker = SeededRandomSource(99)
        val asInvitee = PairingCipher.create(
            SecretBytes.adopt(invitation.pairingSecret()),
            PairingRole.Invitee,
            world.clock,
            attacker,
        ).value()
        val bobKeys = bob.keys()
        // Bob's honest frames already hold at least two slots, so capacity - 1 more fills the guard; the few extra are
        // counted, staying under the poison threshold (more would end the pairing visibly, which is also correct).
        repeat(PairingReplayGuard.DEFAULT_CAPACITY - 1) { index ->
            val init = PairingMessage.PairInit(
                WireBytes.of(bobKeys.signing.publicKey),
                WireBytes.of(bobKeys.agreement.publicKey),
                WireBytes.of(attacker.nextBytes(32)),
                WireBytes.of(attacker.nextBytes(32)),
            )
            // Paced under the fan-out's per-broker rate limit, so every frame reaches Alice's guard.
            world.hubs[index % 2].inject(topic, asInvitee.seal(init).value())
            advanceTimeBy(60)
        }
        runCurrent()
        bob.coordinator.confirmMatch()
        until { alice.phase == PairingPhase.Verified && bob.phase == PairingPhase.Verified }
        assertEquals(VerificationState.Verified, alice.records.partnerRow?.verificationState)
        assertEquals(VerificationState.Verified, bob.records.partnerRow?.verificationState)
    }

    @Test
    fun `a failed linger rollback is retried before anything resumes`() = runTest {
        // Re-review 3 M-1.
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        compare(alice, bob)
        bob.coordinator.confirmMatch()
        until { (alice.phase as? PairingPhase.Comparing)?.partnerConfirmed == true }
        alice.coordinator.confirmMatch()
        assertEquals(PairingPhase.Verified, alice.phase)
        alice.records.failDiscards = 1
        bob.coordinator.cancel()
        until { alice.phase is PairingPhase.Failed }
        assertEquals(PairingPhase.Failed(PairingFailure.Storage), alice.phase)
        assertNotNull("the rollback failed once", alice.records.partnerRow)
        alice.lock()
        alice.unlock()
        assertNull(alice.records.partnerRow)
        assertNull(alice.records.pending)
    }

    // ---- Partner-assisted restore (ADR-072) ---------------------------------------------------------------------

    /** Alice and Bob are paired; Bob's phone is lost and his new phone joins Alice's restore code. */
    private suspend fun TestScope.restoreCompare(alice: Phone, bob: Phone, newBob: Phone) {
        pairAndVerify(alice, bob)
        until { alice.records.pending == null && bob.records.pending == null }
        alice.coordinator.dismiss()
        alice.coordinator.createRestoreInvitation().value()
        assertTrue(alice.code().startsWith(InvitationCodec.RESTORE_PREFIX))
        assertTrue((alice.phase as PairingPhase.Inviting).restore)
        newBob.coordinator.join(alice.code()).value()
        assertTrue((newBob.phase as PairingPhase.Joining).restore)
        until { alice.phase is PairingPhase.Comparing && newBob.phase is PairingPhase.Comparing }
    }

    @Test
    fun `a restore swaps the lost identity for the new one only after the linger and keeps the pairing time`() =
        runTest {
            val world = World(this)
            val alice = world.phone(1, this).setUp()
            val bob = world.phone(2, this).setUp()
            val newBob = world.phone(3, this).setUp()
            restoreCompare(alice, bob, newBob)
            val oldBob = bob.keys().fingerprint.toHex()
            val pairedAt = requireNotNull(alice.records.partnerRow).pairedAt
            val comparing = alice.phase as PairingPhase.Comparing
            assertTrue(comparing.restore && comparing.restoreSource)
            assertEquals(alice.words(), newBob.words())
            // While comparing, the old partner is untouched (ADR-072 item 3).
            assertEquals(oldBob, alice.records.partnerRow?.identityHash)
            assertEquals(VerificationState.Verified, alice.records.partnerRow?.verificationState)
            alice.coordinator.confirmMatch()
            newBob.coordinator.confirmMatch()
            until { alice.phase == PairingPhase.Verified && newBob.phase == PairingPhase.Verified }
            // Lingering: still the old partner.
            assertEquals(oldBob, alice.records.partnerRow?.identityHash)
            until { alice.records.pending == null && newBob.records.pending == null }
            val newHash = newBob.keys().fingerprint.toHex()
            assertEquals(newHash, alice.records.partnerRow?.identityHash)
            assertEquals(VerificationState.Verified, alice.records.partnerRow?.verificationState)
            assertEquals(pairedAt, alice.records.partnerRow?.pairedAt)
            assertTrue("the lost identity is blocked", oldBob in alice.records.revoked)
            assertEquals(newHash, alice.records.restoreSource)
            assertEquals(1, alice.records.systemLines.size)
            assertEquals(alice.keys().fingerprint.toHex(), newBob.records.restoreRequester)
            assertEquals(PairingPhase.Idle, alice.phase)
            assertTrue(alice.relationship().contentEquals(newBob.relationship()))
        }

    @Test
    fun `the lost phone joining its own restore code is refused before any words`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        pairAndVerify(alice, bob)
        until { alice.records.pending == null && bob.records.pending == null }
        alice.coordinator.dismiss()
        alice.coordinator.createRestoreInvitation().value()
        // Bob's old phone, with its partner row gone but its identity kept, tries the restore code.
        bob.records.forgetPartner()
        bob.coordinator.join(alice.code()).value()
        until { alice.phase is PairingPhase.Failed }
        assertEquals(PairingPhase.Failed(PairingFailure.SecurityCheckFailed), alice.phase)
        assertEquals(bob.keys().fingerprint.toHex(), alice.records.partnerRow?.identityHash)
        assertEquals(VerificationState.Verified, alice.records.partnerRow?.verificationState)
        assertTrue(alice.records.revoked.isEmpty())
        assertNull(alice.records.restoreSource)
    }

    @Test
    fun `a restore whose words do not match leaves the old partner as it was`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        val newBob = world.phone(3, this).setUp()
        restoreCompare(alice, bob, newBob)
        newBob.coordinator.confirmMatch()
        alice.coordinator.rejectMatch()
        until { newBob.phase is PairingPhase.Failed }
        assertEquals(bob.keys().fingerprint.toHex(), alice.records.partnerRow?.identityHash)
        assertEquals(VerificationState.Verified, alice.records.partnerRow?.verificationState)
        assertNull(alice.records.pending)
        assertTrue(alice.records.revoked.isEmpty())
        assertNull(alice.records.restoreSource)
        assertNull(newBob.records.partnerRow)
    }

    @Test
    fun `a cancel during the restore linger keeps the old partner`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        val newBob = world.phone(3, this).setUp()
        restoreCompare(alice, bob, newBob)
        newBob.coordinator.confirmMatch()
        until { (alice.phase as? PairingPhase.Comparing)?.partnerConfirmed == true }
        alice.coordinator.confirmMatch()
        assertEquals(PairingPhase.Verified, alice.phase)
        newBob.coordinator.cancel()
        until { alice.phase is PairingPhase.Failed }
        assertEquals(bob.keys().fingerprint.toHex(), alice.records.partnerRow?.identityHash)
        assertTrue(alice.records.revoked.isEmpty())
        assertNull(alice.records.restoreSource)
    }

    @Test
    fun `a lock during the restore linger swaps at the next unlock`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        val newBob = world.phone(3, this).setUp()
        restoreCompare(alice, bob, newBob)
        alice.coordinator.confirmMatch()
        newBob.coordinator.confirmMatch()
        until { alice.phase == PairingPhase.Verified && newBob.phase == PairingPhase.Verified }
        alice.lock()
        advanceTimeBy(LINGER_PLUS_MILLIS)
        alice.unlock()
        assertEquals(newBob.keys().fingerprint.toHex(), alice.records.partnerRow?.identityHash)
        assertNull(alice.records.pending)
        assertEquals(PairingPhase.Idle, alice.phase)
    }

    @Test
    fun `restore codes need a verified partner to make and no partner to join`() = runTest {
        val world = World(this)
        val alice = world.phone(1, this).setUp()
        val bob = world.phone(2, this).setUp()
        val carol = world.phone(3, this).setUp()
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, alice.coordinator.createRestoreInvitation().code())
        pairAndVerify(alice, bob)
        until { alice.records.pending == null && bob.records.pending == null }
        alice.coordinator.dismiss()
        bob.coordinator.dismiss()
        alice.coordinator.createRestoreInvitation().value()
        // A paired phone never takes a restore code, not even from its own partner.
        assertEquals(ErrorCode.PEER_ALREADY_PAIRED, bob.coordinator.join(alice.code()).code())
        // A restore code with its prefix changed is not a pairing code (its checksum label differs).
        val forged = alice.code().replaceFirst(InvitationCodec.RESTORE_PREFIX, InvitationCodec.PREFIX)
        assertEquals(ErrorCode.SIGNALING_INVITATION_INVALID, carol.coordinator.join(forged).code())
    }

    @Test
    fun `the gate table allows only chat while unverified`() {
        val unverified = PartnerStatus.Paired("ab", verified = false)
        val verified = PartnerStatus.Paired("ab", verified = true)
        PartnerCapability.entries.forEach { capability ->
            assertEquals(ErrorCode.STORAGE_LOCKED, PartnerTrust.denial(PartnerStatus.Unknown, capability))
            assertEquals(ErrorCode.PEER_NO_PARTNER, PartnerTrust.denial(PartnerStatus.None, capability))
            assertNull(PartnerTrust.denial(verified, capability))
            val expected = if (capability == PartnerCapability.Chat) null else ErrorCode.PEER_UNVERIFIED
            assertEquals(expected, PartnerTrust.denial(unverified, capability))
        }
    }

    private companion object {
        const val STEP_MILLIS = 250L
        const val LINGER_PLUS_MILLIS = 61_000L
    }
}
