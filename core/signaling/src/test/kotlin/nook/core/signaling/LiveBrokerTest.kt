package nook.core.signaling

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import nook.core.common.egress.EgressPolicy
import nook.core.common.platform.JvmSecureRandomSource
import nook.core.protocol.signaling.SignalingEnvelope
import nook.core.protocol.text.Base32
import org.junit.Assert.assertArrayEquals
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Opt-in check against the real public brokers (`-Pnook.liveBrokers=true`): TLS with certificate and hostname
 * verification, connect, subscribe, publish and receive on a random topic. Sends only random bytes on a random,
 * single-use topic, with the production TLS policy (versions, cipher suites, HiveMQ's hostname verification).
 */
class LiveBrokerTest {
    @Test
    fun `each default broker carries a frame between two fresh clients over verified TLS`() = runBlocking {
        assumeTrue("live broker test is opt-in", System.getProperty("nook.liveBrokers") == "true")
        val random = JvmSecureRandomSource()
        val policy = EgressPolicy(Brokers.defaults.toSet())
        val brokers = Brokers.mqttBrokers(Brokers.defaults, policy, random).value()
        val senders = brokers.map { it.newTransport() }
        val receivers = brokers.map { it.newTransport() }
        senders.zip(receivers).forEach { (sender, receiver) ->
            val topic = Topic.parse(Base32.encode(random.nextBytes(20)))!!
            val payload = random.nextBytes(SignalingEnvelope.MIN_FRAME_SIZE)
            try {
                withTimeout(30_000) {
                    receiver.connect().value()
                    sender.connect().value()
                    receiver.subscribe(setOf(topic)).value()
                    sender.publish(topic, payload).value()
                    assertArrayEquals(payload, receiver.inbound.first().payload)
                }
                println("live[${sender.id}] ok")
            } finally {
                sender.disconnect()
                receiver.disconnect()
            }
        }
    }
}
