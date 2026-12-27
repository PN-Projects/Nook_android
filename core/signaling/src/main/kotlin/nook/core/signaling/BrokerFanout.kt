package nook.core.signaling

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.collections.BoundedRecentSet
import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.ratelimit.TokenBucket
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.common.result.flatMap
import nook.core.common.retry.CircuitBreaker
import nook.core.common.retry.RetryPolicy
import nook.core.crypto.primitive.Sha256
import nook.core.protocol.signaling.SignalingEnvelope
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicIntegerArray
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * One configured rendezvous broker: a stable, non-identifying [id] ("broker-1", never a host name) and a factory
 * for fresh connections. Each call of [newTransport] must return an independent transport, because every
 * subscription gets its own connection (ADR-040). [endpoint] names what [id] stands for now ("host:port"); it is only
 * ever hashed into [BrokerFanout.brokerSet], never logged, shown or stored.
 */
class Broker(val id: String, internal val endpoint: String = id, val newTransport: () -> SignalingTransport) {
    override fun toString(): String = "Broker($id)"
}

/** Per-broker state for the diagnostics screen. Counts only; never host names or addresses. */
data class BrokerHealth(
    val id: String,
    val state: BrokerState = BrokerState.Idle,
    val consecutiveFailures: Int = 0,
    val lastError: ErrorCode? = null,
    val received: Long = 0,
    val published: Long = 0,
    val duplicates: Long = 0,
    val dropped: Long = 0,
)

/**
 * What each connected broker did with one retained publish (ADR-117), by broker id. [kept]: holds it (for an empty
 * payload: cleared what it held). [notRetaining]: took it but keeps no retained messages. [failed]: was sent it but
 * gave no success, so it may or may not hold it. A broker that was not connected is in none of the three.
 */
class RetainedReport(val kept: Set<String>, val notRetaining: Set<String>, val failed: Set<String>) {
    /** Some broker took the publish. */
    val taken: Boolean get() = kept.isNotEmpty() || notRetaining.isNotEmpty()
}

/** Ordered from worst to best: a broker's health shows the best state among its connections. */
enum class BrokerState { Stopped, Idle, CircuitOpen, Backoff, Connecting, Connected }

/** Limits of the fan-out (ADR-041). Every buffer, set and rate is bounded. */
data class FanoutConfig(
    val maxFrameSize: Int = SignalingEnvelope.MAX_FRAME_SIZE,
    val inboundRatePerSecond: Double = 20.0,
    val inboundBurst: Int = 50,
    val subscriptionCapacity: Int = 64,
    /**
     * Room signaling (2 around midnight), the mailbox inbox (2) and a generation change replacing one of those (2),
     * a short-lived mailbox send and pairing (ADR-067).
     */
    val maxSubscriptions: Int = 8,
    val maxTopicsPerSubscription: Int = 4,
    val dedupeCapacity: Int = 512,
    val reconnect: RetryPolicy = RetryPolicy.Reconnect,
    val minBackoff: Duration = 250.milliseconds,
    val newBreaker: () -> CircuitBreaker = { CircuitBreaker() },
)

/**
 * Multi-broker fan-out (PROTOCOL.md section 2.2, ADR-040, ADR-041).
 *
 * - **Connections:** each [Subscription] has a fixed topic set and its own connection to every broker. A connection
 *   never changes its topics, so a broker cannot link two topic sets (for example two UTC days) through one
 *   connection or client identifier. Changing topics means opening a new subscription and closing the old one.
 * - **Supervision:** one coroutine per connection connects, subscribes, watches the connection and reconnects with
 *   full-jitter back-off behind its broker's circuit breaker, which all of that broker's connections share.
 * - **Publishing:** [Subscription.publish] sends on that subscription's connected connections in parallel and
 *   succeeds when one broker accepts.
 * - **Inbound:** frames are size-checked and rate-limited per broker, then de-duplicated per subscription by a
 *   digest of topic and payload. A digest is recorded only once the frame is in the subscription's buffer, so a
 *   dropped first copy never suppresses a later one. Each broker may hold at most its fair share of the buffer, so
 *   one flooding broker cannot crowd out the others. Authentication happens later, in the opener.
 *
 * Lifecycle: [start] once with an owner scope; [stop] disconnects everything.
 */
class BrokerFanout(
    brokers: List<Broker>,
    private val clock: NookClock,
    private val random: SecureRandomSource,
    private val config: FanoutConfig = FanoutConfig(),
) {
    private class BrokerSlot(val broker: Broker, val breaker: CircuitBreaker, val bucket: TokenBucket)

    private val slots = brokers.map {
        BrokerSlot(
            it,
            config.newBreaker(),
            TokenBucket(config.inboundRatePerSecond, config.inboundBurst, clock.monotonicNanos()),
        )
    }
    private val healthState = MutableStateFlow(brokers.map { BrokerHealth(it.id) })
    private val subscriptions = CopyOnWriteArrayList<Subscription>()
    private val minBackoffMillis = config.minBackoff.inWholeMilliseconds
    private val kicks = MutableStateFlow(0L)
    private val fairShare = maxOf(1, config.subscriptionCapacity / maxOf(1, brokers.size))
    private var root: CoroutineScope? = null
    private var stopped = false

    init {
        require(brokers.isNotEmpty()) { "Invariant: at least one broker" }
        require(brokers.map { it.id }.toSet().size == brokers.size) { "Invariant: broker ids are unique" }
    }

    val health: StateFlow<List<BrokerHealth>> = healthState.asStateFlow()

    /** Every configured broker's id ([Broker.id]): non-identifying labels, never host names. */
    val brokerIds: Set<String> = brokers.mapTo(LinkedHashSet()) { it.id }

    /**
     * A fingerprint of the configured list (ADR-117 amendment 2, security re-review N3): SHA-256 over each broker's id
     * and endpoint, in order, first 16 bytes as hex. Broker ids are positional, so after the list is edited
     * "broker-2" can name another host; a clear owed under another fingerprint is owed by every configured broker. A
     * digest of public broker names, never a host name itself.
     */
    val brokerSet: String = Sha256.digest(
        brokers.joinToString("\n") { "${it.id}=${it.endpoint}" }.toByteArray(Charsets.UTF_8),
    ).copyOf(BROKER_SET_BYTES).joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }

    @Synchronized
    fun start(scope: CoroutineScope) {
        check(root == null && !stopped) { "Invariant: fan-out started once" }
        val owner = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        root = owner
        subscriptions.forEach { it.launchIn(owner) }
    }

    suspend fun stop() {
        val owner = synchronized(this) {
            stopped = true
            root.also { root = null }
        }
        subscriptions.toList().forEach { it.close() }
        owner?.coroutineContext?.get(Job)?.cancelAndJoin()
        healthState.update { list -> list.map { it.copy(state = BrokerState.Stopped) } }
    }

    /**
     * Skips any back-off or breaker cool-down and reconnects every disconnected connection now. Called when the
     * device's network changes (M4), because a new network invalidates the reasons for backing off.
     */
    fun reconnectNow() {
        slots.forEach { it.breaker.reset() }
        kicks.update { it + 1 }
    }

    /** Starts the fan-out unless it already runs; several owners (pairing, the peer session) may each need it. */
    @Synchronized
    fun ensureStarted(scope: CoroutineScope) {
        if (root == null && !stopped) start(scope)
    }

    /**
     * A new consumer listening on [topics] over its own connections. At most [FanoutConfig.maxSubscriptions], each
     * with 1 to [FanoutConfig.maxTopicsPerSubscription] topics.
     */
    @Synchronized
    fun subscribe(topics: Set<Topic>): Outcome<Subscription> {
        if (stopped) return failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)
        if (topics.size !in 1..config.maxTopicsPerSubscription || subscriptions.size >= config.maxSubscriptions) {
            return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        }
        val subscription = Subscription(topics.toSet())
        subscriptions += subscription
        root?.let(subscription::launchIn)
        return Outcome.Success(subscription)
    }

    /**
     * One consumer: a fixed topic set, one connection per broker, and a bounded buffer of inbound frames. Closing it
     * disconnects its connections.
     */
    inner class Subscription internal constructor(val topics: Set<Topic>) : AutoCloseable {
        private inner class Link(val index: Int) {
            val transport: SignalingTransport = slots[index].broker.newTransport()

            @Volatile
            var state: BrokerState = BrokerState.Idle
        }

        private inner class Tagged(val broker: Int, val frame: InboundFrame)

        private val links = slots.indices.map { Link(it) }
        private val channel = Channel<Tagged>(config.subscriptionCapacity)
        private val pending = AtomicIntegerArray(slots.size)
        private val recent = BoundedRecentSet<FrameDigest>(config.dedupeCapacity)
        private var job: Job? = null

        @Volatile
        private var closed = false

        val frames: Flow<InboundFrame> = channel.receiveAsFlow().map { tagged ->
            pending.decrementAndGet(tagged.broker)
            tagged.frame
        }

        /** Publishes on every connected connection of this subscription; succeeds when one broker accepted. */
        suspend fun publish(topic: Topic, payload: ByteArray): Outcome<Unit> {
            if (payload.size > config.maxFrameSize) return failure(ErrorCode.PROTOCOL_OVERSIZE)
            val results = publishWith(payload, attempting = {}) { transport -> transport.publish(topic, payload) }
            return if (results.any { it.second.isSuccess }) {
                Outcome.Unit
            } else {
                failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)
            }
        }

        /**
         * Like [publish], as [topic]'s retained message on every connected broker that supports one (ADR-117), kept for
         * at most [expirySeconds]; an empty [payload] clears it. Reports per broker ([RetainedReport]), so a caller can
         * tell which brokers hold, cleared or may hold the message: a clear is never complete because one broker took
         * it. [attempting] gets the ids of the brokers about to be sent to, before anything is sent, so a broker that
         * stored the message but whose answer was lost is still known to the caller. Fails (SIGNALING_ALL_BROKERS_DOWN)
         * only when no broker was connected; a report with nothing taken means every attempt failed.
         */
        suspend fun publishRetained(
            topic: Topic,
            payload: ByteArray,
            expirySeconds: Long,
            attempting: (Set<String>) -> Unit = {},
        ): Outcome<RetainedReport> {
            if (payload.size > config.maxFrameSize) return failure(ErrorCode.PROTOCOL_OVERSIZE)
            val results = publishWith(payload, attempting) { transport ->
                transport.publishRetained(topic, payload, expirySeconds)
            }
            if (results.isEmpty()) return failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)
            val kept = HashSet<String>()
            val notRetaining = HashSet<String>()
            val failed = HashSet<String>()
            results.forEach { (index, result) ->
                val id = slots[index].broker.id
                when ((result as? Outcome.Success)?.value) {
                    Retention.Kept -> kept += id
                    Retention.NotRetained -> notRetaining += id
                    null -> failed += id
                }
            }
            return Outcome.Success(RetainedReport(kept, notRetaining, failed))
        }

        /** Sends on every connected connection in parallel; each broker's result, empty when none was connected. */
        private suspend fun <T> publishWith(
            payload: ByteArray,
            attempting: (Set<String>) -> Unit,
            send: suspend (SignalingTransport) -> Outcome<T>,
        ): List<Pair<Int, Outcome<T>>> {
            if (payload.size > config.maxFrameSize) return emptyList()
            val live = links.filter { it.state == BrokerState.Connected }
            if (closed || live.isEmpty()) return emptyList()
            attempting(live.mapTo(HashSet()) { slots[it.index].broker.id })
            val results = coroutineScope {
                live.map { link -> async { link.index to send(link.transport) } }.awaitAll()
            }
            results.forEach { (index, result) ->
                when (result) {
                    is Outcome.Success -> edit(index) { it.copy(published = it.published + 1) }
                    is Outcome.Failure -> edit(index) { it.copy(lastError = result.error.code) }
                }
            }
            return results
        }

        override fun close() {
            synchronized(this@BrokerFanout) {
                if (closed) return
                closed = true
                subscriptions.remove(this)
            }
            // Cancelling the supervisors disconnects their transports (see supervise).
            synchronized(this) { job }?.cancel()
            channel.close()
            links.forEach { it.state = BrokerState.Idle }
            slots.indices.forEach(::refreshState)
        }

        @Synchronized
        internal fun launchIn(scope: CoroutineScope) {
            if (closed || job != null) return
            job = scope.launch {
                links.forEach { link ->
                    launch { supervise(link) }
                    launch { link.transport.inbound.collect { accept(link.index, it) } }
                }
            }
        }

        internal fun stateOf(index: Int): BrokerState = links[index].state

        private suspend fun supervise(link: Link) {
            try {
                var failures = 0
                while (currentCoroutineContext().isActive) {
                    val slot = slots[link.index]
                    val now = clock.monotonicNanos()
                    // Taken before the attempt, so a reconnectNow during a connect is not lost (security review L1).
                    val generation = kicks.value
                    val permit = slot.breaker.acquire(now)
                    if (permit == CircuitBreaker.Permit.Refused) {
                        setState(link, BrokerState.CircuitOpen)
                        val cooldown = maxOf(
                            slot.breaker.remainingCooldownNanos(now) / NANOS_PER_MILLI,
                            minBackoffMillis
                        )
                        if (pause(cooldown, generation)) failures = 0
                        continue
                    }
                    var reported = false
                    val error = try {
                        connectAndHold(link) { reported = true }
                    } catch (cancelled: CancellationException) {
                        // Cancelled mid-connect (this subscription closed): a trial without an outcome is handed back,
                        // or the broker would stay refused for every other subscription. The permit names the trial,
                        // so a stale one cannot release another subscription's (security review M1).
                        if (permit is CircuitBreaker.Permit.Trial && !reported) slot.breaker.abandonTrial(permit)
                        throw cancelled
                    }
                    // A lost connection counts once towards the breaker, so a flapping broker is eventually cooled.
                    failures = if (error == null) 1 else failures + 1
                    slot.breaker.onFailure(clock.monotonicNanos())
                    val code = error ?: ErrorCode.SIGNALING_BROKER_UNREACHABLE
                    setState(link, BrokerState.Backoff)
                    edit(link.index) { it.copy(consecutiveFailures = failures, lastError = code) }
                    // A kick means a new network: back-off earned on the old one no longer applies (review M3).
                    if (pause(backoff(failures), generation)) failures = 0
                }
            } finally {
                withContext(NonCancellable) { link.transport.disconnect() }
            }
        }

        /** Connects, subscribes and holds. Returns the failure code, or null once a held connection drops. */
        private suspend fun connectAndHold(link: Link, onReported: () -> Unit): ErrorCode? {
            setState(link, BrokerState.Connecting)
            val connected = link.transport.connect().flatMap { link.transport.subscribe(topics) }
            if (connected is Outcome.Failure) {
                link.transport.disconnect()
                return connected.error.code
            }
            slots[link.index].breaker.onSuccess()
            onReported()
            edit(link.index) { it.copy(consecutiveFailures = 0) }
            setState(link, BrokerState.Connected)
            link.transport.connected.first { !it }
            return null
        }

        private fun accept(index: Int, frame: InboundFrame) {
            val slot = slots[index]
            val admitted = frame.payload.size <= config.maxFrameSize && frame.topic in topics &&
                synchronized(slot.bucket) { slot.bucket.tryAcquire(clock.monotonicNanos()) }
            val outcome = if (admitted) deliver(index, frame) else Delivery.Dropped
            edit(index) {
                when (outcome) {
                    Delivery.Duplicate -> it.copy(duplicates = it.duplicates + 1)
                    Delivery.Dropped -> it.copy(dropped = it.dropped + 1)
                    Delivery.Delivered -> it.copy(received = it.received + 1)
                }
            }
        }

        /** O(1) expected. The digest is recorded only after the frame is in the buffer. */
        private fun deliver(index: Int, frame: InboundFrame): Delivery {
            val digest = FrameDigest.of(frame)
            return synchronized(recent) {
                when {
                    digest in recent -> Delivery.Duplicate
                    pending.get(index) >= fairShare -> Delivery.Dropped
                    else -> {
                        pending.incrementAndGet(index)
                        if (channel.trySend(Tagged(index, frame)).isSuccess) {
                            recent.add(digest)
                            Delivery.Delivered
                        } else {
                            pending.decrementAndGet(index)
                            Delivery.Dropped
                        }
                    }
                }
            }
        }

        private fun setState(link: Link, state: BrokerState) {
            link.state = state
            refreshState(link.index)
        }
    }

    private enum class Delivery { Delivered, Duplicate, Dropped }

    /** A broker shows the best state among its open connections, or Idle when it has none. */
    private fun refreshState(index: Int) {
        val best = subscriptions.maxOfOrNull { it.stateOf(index) } ?: BrokerState.Idle
        edit(index) { if (it.state == BrokerState.Stopped) it else it.copy(state = best) }
    }

    /**
     * Waits [millis] or until [reconnectNow] has been called since [seen] was read, whichever comes first. Returns
     * true when woken by a reconnect request (including one that arrived before the wait started).
     */
    private suspend fun pause(millis: Long, seen: Long): Boolean {
        if (kicks.value != seen) return true
        return withTimeoutOrNull(millis) { kicks.first { it != seen } } != null
    }

    private fun backoff(failures: Int): Long {
        val ceiling = config.reconnect.ceilingFor(failures - 1).inWholeMilliseconds
        return maxOf(random.nextLong(ceiling + 1), minBackoffMillis)
    }

    private fun edit(index: Int, change: (BrokerHealth) -> BrokerHealth) =
        healthState.update { list -> list.toMutableList().also { it[index] = change(it[index]) } }

    /** First 128 bits of SHA-256 over topic and payload: collisions are negligible at this set size. */
    private data class FrameDigest(val high: Long, val low: Long) {
        companion object {
            fun of(frame: InboundFrame): FrameDigest {
                val digest = ByteBuffer.wrap(
                    Sha256.digest(frame.topic.value.toByteArray(Charsets.US_ASCII), frame.payload),
                )
                return FrameDigest(digest.long, digest.long)
            }
        }
    }

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
        const val BROKER_SET_BYTES = 16
        const val BYTE_MASK = 0xFF
    }
}
