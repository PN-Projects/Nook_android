package nook.core.testing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.common.result.map
import nook.core.signaling.Broker
import nook.core.signaling.InboundFrame
import nook.core.signaling.Retention
import nook.core.signaling.SignalingTransport
import nook.core.signaling.Topic
import java.util.Random

/**
 * Network conditions for one hub (TESTING_STRATEGY.md section 3). Rates are probabilities per delivery. Jitter
 * reorders frames naturally: each copy gets its own delay.
 */
data class ChaosProfile(
    val latencyMillis: Long = 0,
    val jitterMillis: Long = 0,
    val lossRate: Double = 0.0,
    val duplicateRate: Double = 0.0,
) {
    companion object {
        val Normal = ChaosProfile()
        val Slow = ChaosProfile(latencyMillis = 150, jitterMillis = 30)
        val Loss5 = ChaosProfile(latencyMillis = 40, jitterMillis = 20, lossRate = 0.05)
        val Loss10 = ChaosProfile(latencyMillis = 40, jitterMillis = 20, lossRate = 0.10)
        val Messy = ChaosProfile(latencyMillis = 80, jitterMillis = 120, lossRate = 0.05, duplicateRate = 0.2)
    }
}

/**
 * An in-memory MQTT-like broker for tests (TESTING_STRATEGY.md section 2): topic routing with no-local semantics,
 * controllable latency, jitter, loss, duplication, outage and partition. Deterministic: randomness comes from a
 * seeded generator and delays run on the [scope]'s (test) dispatcher. Everything delivered is recorded in
 * [published] so tests can replay or tamper with real frames.
 */
class InMemorySignalingHub(
    private val scope: CoroutineScope,
    seed: Long = SeededRandomSource.DEFAULT_SEED,
    @Volatile var profile: ChaosProfile = ChaosProfile.Normal,
) {
    private val random = Random(seed)
    private val endpoints = mutableListOf<Endpoint>()

    /** While true, connects and operations fail and connected endpoints are dropped (a broker outage). */
    @Volatile
    var down: Boolean = false
        set(value) {
            field = value
            if (value) synchronized(endpoints) { endpoints.toList() }.forEach { it.drop() }
        }

    /** Every (topic, payload) accepted for publishing, in order. Bounded to the most recent [RECORD_LIMIT]. */
    val published: MutableList<Pair<Topic, ByteArray>> = java.util.Collections.synchronizedList(ArrayList())

    /** Whether this broker keeps retained messages (ADR-117); one that does not publishes them like any other. */
    @Volatile
    var retainSupported: Boolean = true

    private val retainedMessages = HashMap<Topic, ByteArray>()

    /** The retained message of each topic, as a broker holds it (the latest; cleared by an empty one). */
    fun retained(): Map<Topic, ByteArray> = synchronized(retainedMessages) {
        retainedMessages.mapValues { it.value.copyOf() }
    }

    fun transport(id: String): SignalingTransport = Endpoint(id).also { synchronized(endpoints) { endpoints += it } }

    /** This hub as a fan-out broker: every connection is a fresh endpoint, as with a real broker. */
    fun broker(id: String): Broker = Broker(id) { transport(id) }

    /** Topic sets of every connection that is currently subscribed, for tests of connection separation. */
    fun liveTopicSets(): List<Set<Topic>> = synchronized(endpoints) { endpoints.toList() }
        .map { it.topics() }
        .filter { it.isNotEmpty() }

    /** How many connections were ever opened (each fan-out subscription opens its own). */
    val connectionsOpened: Int get() = synchronized(endpoints) { endpoints.size }

    /** Publishes as a third party (a malicious broker or attacker), bypassing no-local. */
    fun inject(topic: Topic, payload: ByteArray) = route(sender = null, topic, payload)

    private fun route(sender: Endpoint?, topic: Topic, payload: ByteArray) {
        val targets = synchronized(endpoints) { endpoints.filter { it !== sender && it.isSubscribed(topic) } }
        val current = profile
        targets.forEach { target ->
            val copies = when {
                chance(current.lossRate) -> 0
                chance(current.duplicateRate) -> 2
                else -> 1
            }
            repeat(copies) {
                val jitter = if (current.jitterMillis > 0) nextLong(current.jitterMillis + 1) else 0
                val wait = current.latencyMillis + jitter
                scope.launch {
                    delay(wait)
                    target.deliver(topic, payload.copyOf())
                }
            }
        }
    }

    /** A new subscriber gets each topic's retained message, as an MQTT broker hands it on subscribe. */
    private fun handRetained(target: Endpoint, topics: Set<Topic>) {
        val held = synchronized(retainedMessages) {
            topics.mapNotNull { topic -> retainedMessages[topic]?.let { topic to it } }
        }
        held.forEach { (topic, payload) -> scope.launch { target.deliver(topic, payload.copyOf()) } }
    }

    private fun chance(rate: Double): Boolean = rate > 0 && synchronized(random) { random.nextDouble() } < rate

    private fun nextLong(bound: Long): Long = synchronized(random) { Math.floorMod(random.nextLong(), bound) }

    private inner class Endpoint(override val id: String) : SignalingTransport {
        private val state = MutableStateFlow(false)
        private val subscribed = HashSet<Topic>()
        private val frames = Channel<InboundFrame>(CAPACITY, BufferOverflow.DROP_OLDEST)

        override val connected: StateFlow<Boolean> = state.asStateFlow()
        override val inbound: Flow<InboundFrame> = frames.receiveAsFlow()

        override suspend fun connect(): Outcome<Unit> {
            if (down) return failure(ErrorCode.SIGNALING_BROKER_UNREACHABLE)
            state.value = true
            return Outcome.Unit
        }

        override suspend fun subscribe(topics: Set<Topic>): Outcome<Unit> = whileUp {
            synchronized(subscribed) { subscribed += topics }
            handRetained(this, topics)
        }

        override suspend fun unsubscribe(topics: Set<Topic>): Outcome<Unit> = whileUp {
            synchronized(subscribed) { subscribed -= topics }
        }

        override suspend fun publish(topic: Topic, payload: ByteArray): Outcome<Unit> = whileUp {
            synchronized(published) {
                published += topic to payload.copyOf()
                if (published.size > RECORD_LIMIT) published.removeAt(0)
            }
            route(this, topic, payload)
        }

        override suspend fun publishRetained(
            topic: Topic,
            payload: ByteArray,
            expirySeconds: Long,
        ): Outcome<Retention> {
            if (!retainSupported) {
                return if (payload.isEmpty()) {
                    whileUp {}.map { Retention.NotRetained }
                } else {
                    publish(topic, payload).map { Retention.NotRetained }
                }
            }
            return whileUp {
                synchronized(retainedMessages) {
                    if (payload.isEmpty()) {
                        retainedMessages.remove(topic)
                    } else {
                        retainedMessages[topic] = payload.copyOf()
                    }
                }
                if (payload.isNotEmpty()) {
                    synchronized(published) {
                        published += topic to payload.copyOf()
                        if (published.size > RECORD_LIMIT) published.removeAt(0)
                    }
                    route(this, topic, payload)
                }
            }.map { Retention.Kept }
        }

        override suspend fun disconnect() = drop()

        fun drop() {
            state.value = false
            synchronized(subscribed) { subscribed.clear() }
        }

        fun topics(): Set<Topic> = if (state.value) synchronized(subscribed) { subscribed.toSet() } else emptySet()

        fun isSubscribed(topic: Topic): Boolean = state.value && synchronized(subscribed) { topic in subscribed }

        fun deliver(topic: Topic, payload: ByteArray) {
            if (isSubscribed(topic)) frames.trySend(InboundFrame(topic, payload))
        }

        private inline fun whileUp(action: () -> Unit): Outcome<Unit> {
            if (down || !state.value) return failure(ErrorCode.SIGNALING_BROKER_UNREACHABLE)
            action()
            return Outcome.Unit
        }
    }

    private companion object {
        const val CAPACITY = 64
        const val RECORD_LIMIT = 1_000
    }
}
