package nook.feature.pairing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import nook.core.common.egress.EgressPolicy
import nook.core.common.platform.JvmSecureRandomSource
import nook.core.common.platform.SystemNookClock
import nook.core.common.result.Outcome
import nook.core.crypto.identity.IdentityKeyManager
import nook.core.signaling.BrokerFanout
import nook.core.signaling.Brokers
import nook.core.storage.partner.IdentityStore
import nook.core.storage.partner.PartnerStatus
import nook.core.storage.partner.PartnerTrust
import nook.core.testing.FakeKeyWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Opt-in (`-Pnook.liveBrokers=true`): two independent phones pair over the real public brokers with the production
 * transport (ROADMAP.md M3, the automated stand-in for the two-emulator manual test). Each phone has its own
 * fan-out, broker connections, clock reading, randomness and records; only the invitation text passes between them,
 * as it would through a messenger. Frames on the wire are the sealed 317-byte pairing envelopes.
 */
class LivePairingTest {
    private class Phone(scope: CoroutineScope) {
        val random = JvmSecureRandomSource()
        val clock = SystemNookClock()
        val records = InMemoryPartnerRecords()
        val wrapper = FakeKeyWrapper(random)
        val identities = IdentityStore(records, IdentityKeyManager(wrapper, random, clock))
        val trust = PartnerTrust(records)
        private val policy = EgressPolicy(Brokers.defaults.toSet())
        private val brokers = (Brokers.mqttBrokers(Brokers.defaults, policy, random) as Outcome.Success).value
        val fanout = BrokerFanout(brokers, clock, random)
        val coordinator = PairingCoordinator(records, identities, wrapper, fanout, trust, clock, random, scope)

        suspend fun setUp(): Phone {
            (identities.create() as Outcome.Success).value.close()
            coordinator.resume()
            return this
        }
    }

    @Test
    fun `two phones pair over the real public brokers`() = runBlocking {
        assumeTrue("live broker test is opt-in", System.getProperty("nook.liveBrokers") == "true")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val alice = Phone(scope).setUp()
            val bob = Phone(scope).setUp()
            withTimeout(TIMEOUT_MILLIS) {
                assertTrue(alice.coordinator.createInvitation() is Outcome.Success)
                val inviting = alice.coordinator.phase.first { it is PairingPhase.Inviting }
                val code = (inviting as PairingPhase.Inviting).code
                assertTrue(bob.coordinator.join(code) is Outcome.Success)
                val aliceSees = alice.coordinator.phase.first { it is PairingPhase.Comparing }
                val bobSees = bob.coordinator.phase.first { it is PairingPhase.Comparing }
                assertEquals((aliceSees as PairingPhase.Comparing).words, (bobSees as PairingPhase.Comparing).words)
                alice.coordinator.confirmMatch()
                bob.coordinator.confirmMatch()
                alice.coordinator.phase.first { it == PairingPhase.Verified }
                bob.coordinator.phase.first { it == PairingPhase.Verified }
            }
            listOf(alice, bob).forEach { phone ->
                val status = phone.trust.status.value
                assertTrue("verified: $status", status is PartnerStatus.Paired && status.verified)
            }
            println("live pairing ok")
        } finally {
            scope.cancel()
        }
    }

    private companion object {
        const val TIMEOUT_MILLIS = 120_000L
    }
}
