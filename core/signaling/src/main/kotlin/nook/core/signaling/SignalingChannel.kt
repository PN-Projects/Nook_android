package nook.core.signaling

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.ratelimit.TokenBucket
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.signaling.DecodedSignal
import nook.core.protocol.signaling.SignalingMessage
import java.io.Closeable
import java.util.EnumMap
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Counts of inbound frames that did not become signals, by reason, plus two alarms. Bounded by the error taxonomy.
 * - [securityEvents]: partner-signed frames that failed to decrypt or decode. The session layer (M4) tears the
 *   session down and shows a security notice when this grows (ENGINEERING_STANDARDS.md rule 2.8).
 * - [topicFailures]: listening topics that could not be derived or subscribed; the previous topics are kept.
 */
data class SignalingStats(
    val accepted: Long = 0,
    val ignoredUnknownTypes: Long = 0,
    val rejected: Map<ErrorCode, Long> = emptyMap(),
    val securityEvents: Long = 0,
    val topicFailures: Long = 0,
)

/**
 * Signed, sealed signaling with the pinned partner over the broker fan-out (PROTOCOL.md sections 2.1 to 2.7).
 *
 * - **Topics (ADR-040):** one fan-out subscription per listening UTC day ([UtcDays.listeningDays]), so each day's
 *   topics use their own broker connections. A day's subscription listens on that day's inbound topic and carries
 *   frames sent on that day's outbound topic, nothing else. Subscriptions are opened and closed at the day
 *   boundaries, checked at least every [refreshInterval].
 * - **Inbound:** every frame goes through the [SignalingOpener]. Rejections are counted, never fatal (ADR-039 item
 *   8); verified signals are delivered through a bounded buffer to a single collector of [incoming].
 * - **Outbound:** [send] is rate-limited (10 per second, burst 40) so a bug cannot flood public brokers.
 *
 * Owns its subscriptions; does not own the fan-out, the keyring or the topics. At most 2 subscriptions at a time.
 */
class SignalingChannel(
    private val fanout: BrokerFanout,
    private val topics: RoomTopics,
    private val sealer: SignalingSealer,
    private val opener: SignalingOpener,
    private val clock: NookClock,
    private val refreshInterval: Duration = 60.seconds,
) : Closeable {
    private class Listening(val subscription: BrokerFanout.Subscription, val collector: Job)

    private val output = Channel<VerifiedSignal>(INCOMING_CAPACITY)
    private val statsState = MutableStateFlow(SignalingStats())
    private val outboundBucket = TokenBucket(OUTBOUND_RATE, OUTBOUND_BURST, clock.monotonicNanos())
    private val days = HashMap<Long, Listening>()
    private var job: Job? = null

    val incoming: Flow<VerifiedSignal> = output.receiveAsFlow()
    val stats: StateFlow<SignalingStats> = statsState.asStateFlow()

    /** Starts listening. Subscriptions that cannot be opened are counted and retried at the next refresh. */
    @Synchronized
    fun start(scope: CoroutineScope) {
        check(job == null) { "Invariant: channel started once" }
        job = scope.launch {
            while (currentCoroutineContext().isActive) {
                rotate(this)
                val wait = minOf(refreshInterval.inWholeMilliseconds, UtcDays.millisUntilChange(clock.nowEpochMillis()))
                delay(wait)
            }
        }
    }

    suspend fun send(message: SignalingMessage, nonce: SessionNonce): Outcome<Unit> {
        if (!synchronized(outboundBucket) { outboundBucket.tryAcquire(clock.monotonicNanos()) }) {
            return failure(ErrorCode.SIGNALING_RATE_LIMITED)
        }
        // One clock reading for both the topic day and the header, so they can never disagree at midnight.
        val now = clock.nowEpochMillis()
        val day = UtcDays.dayOf(now)
        val subscription = synchronized(this) { days[day]?.subscription }
            ?: return failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)
        val topic = topics.outbound(day).orReturn { return it }
        val frame = sealer.seal(message, nonce, now).orReturn { return it }
        return subscription.publish(topic, frame)
    }

    @Synchronized
    override fun close() {
        job?.cancel()
        days.values.forEach { closeListening(it) }
        days.clear()
        output.close()
    }

    /** Opens subscriptions for newly wanted days and closes the others. O(1): at most 2 days. */
    @Synchronized
    private fun rotate(scope: CoroutineScope) {
        val wanted = UtcDays.listeningDays(clock.nowEpochMillis()).toSet()
        days.keys.filter { it !in wanted }.forEach { day -> days.remove(day)?.let(::closeListening) }
        wanted.filter { it !in days }.forEach { day ->
            val topic = topics.inbound(day)
            val subscription = (topic as? Outcome.Success)?.let { fanout.subscribe(setOf(it.value)) }
            if (subscription is Outcome.Success) {
                val sub = subscription.value
                days[day] = Listening(sub, scope.launch { sub.frames.collect(::handle) })
            } else {
                statsState.update { it.copy(topicFailures = it.topicFailures + 1) }
            }
        }
    }

    private fun closeListening(listening: Listening) {
        listening.collector.cancel()
        listening.subscription.close()
    }

    /**
     * Counts a frame this channel's opener refused with [code], exactly as one from a broker: a partner-signed frame
     * that failed to decrypt or decode is a security event. A code read by hand (ADR-116) is opened by the same
     * opener and counted here too, so a security event that arrives by hand shows in the diagnostics. O(taxonomy).
     */
    fun recordRejected(code: ErrorCode) = statsState.update { stats ->
        val counts = EnumMap<ErrorCode, Long>(ErrorCode::class.java).apply { putAll(stats.rejected) }
        counts.merge(code, 1L, Long::plus)
        val security = if (code == ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID) 1 else 0
        stats.copy(rejected = counts, securityEvents = stats.securityEvents + security)
    }

    private suspend fun handle(frame: InboundFrame) {
        when (val opened = opener.open(frame.payload)) {
            is Outcome.Failure -> recordRejected(opened.error.code)
            is Outcome.Success -> when (opened.value.signal) {
                is DecodedSignal.IgnoredUnknown -> statsState.update {
                    it.copy(ignoredUnknownTypes = it.ignoredUnknownTypes + 1)
                }
                is DecodedSignal.Message -> {
                    statsState.update { it.copy(accepted = it.accepted + 1) }
                    output.send(opened.value)
                }
            }
        }
    }

    private companion object {
        const val INCOMING_CAPACITY = 64
        const val OUTBOUND_RATE = 10.0
        const val OUTBOUND_BURST = 40
    }
}
