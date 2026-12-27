package nook.core.signaling.mailbox

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.collections.BoundedRecentSet
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NoOpLogger
import nook.core.common.log.NookLogger
import nook.core.common.log.debug
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.ratelimit.TokenBucket
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.protocol.mailbox.MailboxCodec
import nook.core.protocol.mailbox.MailboxMessage
import nook.core.ratchet.MailboxRatchet
import nook.core.ratchet.MailboxState
import nook.core.ratchet.MailboxStateCodec
import nook.core.signaling.BrokerFanout
import nook.core.signaling.Topic
import nook.core.signaling.UtcDays
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * One mailbox key tier's storage (ADR-067): one record sealed under its own Keystore key. The sending tier's key needs
 * an unlocked device; the receiving tier's key needs no user authentication, so the Companion Link can open
 * invitations while the phone is locked. Neither holds an identity key, relationship secret, chat or history key.
 */
interface MailboxVault {
    /**
     * The record, or null when there is none. A record that can never open again (its key destroyed, its file
     * damaged) is deleted and reads as none; a failure is temporary (for example the device is locked).
     */
    suspend fun load(): Outcome<SecretBytes?>

    suspend fun save(record: SecretBytes): Outcome<Unit>

    /** Crypto-shreds the record (pairing reset, unpairing, ringing turned off). */
    suspend fun wipe(): Outcome<Unit>
}

/** What the Companion Link shows about the mailbox. */
data class MailboxHealth(
    /** True once a session seeded the receiving direction while ringing was on: invitations can arrive. */
    val seeded: Boolean = false,
    val listening: Boolean = false,
    /** Epoch milliseconds of the last authentic, fresh message; null before the first. */
    val lastFrameAt: Long? = null,
    /** Frames refused since start (malformed, unauthentic, replayed, stale or over the budget). */
    val refused: Long = 0,
)

/**
 * A topic that may still hold this phone's retained Location message (ADR-117 amendment 2), in the form its owner keeps
 * across a process death (feature:location's ledger): the [topic] as every broker sees it (a derived id, never a key),
 * the [brokers] that have not taken its clear yet, and for how long, from now on this phone's boot clock, the clear
 * stays owed ([leftMillis]: until every broker has dropped the message by itself). [lenient]: known without a retained
 * send (today's topics found again), so a broker that keeps no retained messages counts as clear. [brokerSet]: the
 * [nook.core.signaling.BrokerFanout.brokerSet] the broker ids refer to. Redacted.
 */
data class RetainedDebt(
    val topic: String,
    val brokers: Set<String>,
    val leftMillis: Long,
    val lenient: Boolean,
    val brokerSet: String = "",
) {
    override fun toString(): String = "RetainedDebt(brokers=${brokers.size}, redacted)"
}

/**
 * The most topics the mailbox owes a clear at once, and the most it takes back from its owner after a process death
 * ([Mailbox.oweAgain]); the owner keeps as many (feature:location's ledger; core:rtc's `RetainedClear.MAX_OWED` is
 * the same number, checked by a test), so neither side ever drops what the other still owes.
 */
const val MAX_OWED_RETAINED = 8

/** Bounds and timing of the mailbox (ADR-067). */
data class MailboxConfig(
    /** How far a message's own timestamp may be from this phone's clock. */
    val freshness: Duration = 120.seconds,
    /**
     * How old a Location message (kind 14, ADR-117) may be: the latest one is retained by brokers, so it can arrive
     * long after it was sent. Its own share's time left decides what is shown; this only bounds what is opened at all.
     */
    val retainedAge: Duration = 24.hours,
    /** Frames per minute allowed the costly fast-forward over a gap above [MailboxRatchet.MAX_SKIP]. */
    val fastForwardPerMinute: Int = 6,
    /** How long a send keeps trying for a connected broker. */
    val publishTimeout: Duration = 15.seconds,
    val publishRetry: Duration = 250.milliseconds,
    /** How soon listening is tried again after the record could not be read or no broker subscription opened. */
    val listenRetry: Duration = 30.seconds,
    /** How often listening moves the receiving floors by the clock even without a day change. */
    val expireEvery: Duration = 60.minutes,
    /** Recent messages remembered to drop the copy sealed under the previous generation. */
    val recentMessages: Int = 32,
)

/**
 * The asynchronous mailbox (ADR-067, PROTOCOL.md section 17): small sealed messages, such as a call invitation, that
 * reach a partner whose Nook is closed, through the same public brokers, under the mailbox ratchet.
 *
 * - **Two tiers:** the sending direction lives in [sendVault] (needs an unlocked device; loaded only for one send or
 *   seeding, never held), the receiving direction in [receiveVault] (no user authentication) and only while
 *   [receiving] is on: turning it off shreds that tier.
 * - **Seeding ([adopt]):** every confirmed session seeds a new generation of each direction. A wipe bumps the
 *   [epoch], and a seeding captured before it is refused, so a session confirmed just before unpairing cannot
 *   resurrect the mailbox.
 * - **Sending:** the advanced state is saved before any frame leaves, so a one-time key is never used twice even if
 *   the process dies. One frame per held generation (at most two), each to its generation's topic for today, through
 *   the inbox's live subscription when there is one. A Location message (ADR-117) may go as each topic's retained
 *   message ([send] with a retention), so a partner who starts listening later still gets the latest one.
 * - **Clearing, per broker:** for each topic a retained send used, the brokers that may hold it are remembered (every
 *   broker it was sent to, less any that said it keeps no retained messages; at most [MAX_OWED_TOPICS] topics), and
 *   [clearRetained] sends an empty retained message until each of those brokers took it. A clear one broker took is
 *   never counted for another, and a broker that keeps nothing never counts as a clear (security review: a partial
 *   clear looked complete). Topics a later retained send no longer uses (a new day or generation) are cleared then.
 *   What is owed is given up only on the boot clock (a wall clock moved forward never forgets it) and never to make
 *   room: a retained send that would need room held by topics still owed is refused (security re-review L1). Its
 *   owner keeps it across a process death: [send]'s `beforeRetain` is handed every topic that may hold a retained
 *   message once this send is out, before it goes ([retainedDebts] after a clear, [oweAgain] in the next process).
 * - **Receiving ([inbox]):** listens on the receiving generations' topics of the listening days, adjusting
 *   subscriptions by difference so a day or generation that stays is never interrupted. Each frame is size-checked,
 *   opened (a forged or replayed frame changes nothing; costly fast-forwards are budgeted), the advanced state saved
 *   (not cancellable), the message decoded, checked for freshness and de-duplicated.
 *
 * Every state access is confined by one mutex. Thread-safe.
 */
@Suppress("TooManyFunctions", "LargeClass") // Seeding, sending, receiving, both tiers, owed clears: one confinement.
class Mailbox(
    private val sendVault: MailboxVault,
    private val receiveVault: MailboxVault,
    private val receiving: StateFlow<Boolean>,
    private val fanout: BrokerFanout,
    private val clock: NookClock,
    random: SecureRandomSource,
    private val scope: CoroutineScope,
    private val logger: NookLogger = NoOpLogger(),
    private val config: MailboxConfig = MailboxConfig(),
    /** Short messages kept for the chat (ADR-086): shredded with the receiving tier, whatever shreds it. */
    private val early: EarlyInbox? = null,
) {
    private class Listening(val topics: Set<Topic>, val subscription: BrokerFanout.Subscription, val job: Job) {
        fun close() {
            job.cancel()
            subscription.close()
        }
    }

    private val ratchet = MailboxRatchet(random)
    private val mutex = Mutex()
    private val epochs = AtomicLong(0)
    private var held: MailboxState? = null
    private var loaded = false
    private val recent = BoundedRecentSet<String>(config.recentMessages)
    private val topicsChanged = MutableStateFlow(0L)
    private val healthState = MutableStateFlow(MailboxHealth())
    private val fastForward = TokenBucket(
        config.fastForwardPerMinute / SECONDS_PER_MINUTE,
        config.fastForwardPerMinute,
        clock.monotonicNanos(),
    )

    @Volatile
    private var live: BrokerFanout.Subscription? = null

    /**
     * A topic that may hold this phone's retained message (ADR-117): the [brokers] (ids) that may hold it until each
     * took a clear, at most until [until] (the boot clock, which a wall-clock change never moves: security re-review
     * L1), when every broker has dropped it by itself. [lenient]:
     * known without a retained send in this process (today's topics after a process death), so a broker that keeps no
     * retained messages counts as clear. [version] moves with every retained send, so a clear that raced one never
     * forgets a broker the send just used.
     */
    private class Owed(var until: Long, var lenient: Boolean) {
        val brokers = HashSet<String>()
        var version = 0L

        fun snapshot() = OwedSnapshot(brokers.toSet(), version, lenient, known = true)
    }

    /** What one clear works from: [known] false for a topic not remembered (owed by every configured broker). */
    private class OwedSnapshot(val brokers: Set<String>, val version: Long, val lenient: Boolean, val known: Boolean)

    /** Topics that may hold this phone's retained message, oldest first; guarded by itself. Bounded. */
    private val retained = LinkedHashMap<Topic, Owed>()

    val health: StateFlow<MailboxHealth> = healthState.asStateFlow()

    init {
        // Ringing turned off shreds the receiving tier at once, whether or not the inbox runs. A quick off-and-on can
        // be conflated away here, so the switch itself also calls [stopReceiving] (security review L-7).
        scope.launch {
            receiving.collect { on ->
                if (!on) shredReceiving()
                topicsChanged.update { it + 1 }
            }
        }
    }

    /**
     * Crypto-shreds the receiving tier now, retrying a failed wipe (security review L-8). Call it when ringing is
     * turned off, after the switch reads off, so the shred never depends on a flow observing the change.
     */
    suspend fun stopReceiving(): Outcome<Unit> {
        var result: Outcome<Unit> = Outcome.Unit
        for (attempt in 0 until SHRED_ATTEMPTS) {
            result = shredReceiving()
            if (result is Outcome.Success) break
            delay(config.publishRetry * (attempt + 1))
        }
        topicsChanged.update { it + 1 }
        return result
    }

    /** The current wipe epoch: capture it when a session confirms and pass it to [adopt]. */
    fun epoch(): Long = epochs.get()

    /**
     * Seeds a new generation of both directions from a confirmed session (ADR-067); the receiving one only while
     * ringing is on. Refused (STORAGE_WIPED) when a wipe happened after [epoch] was captured. A tier that cannot be
     * read now is not overwritten: its failure is returned and the next session tries again. Takes no ownership.
     */
    suspend fun adopt(generation: Long, seed: SecretBytes, initiator: Boolean, epoch: Long): Outcome<Unit> {
        var added = false
        val result = mutex.withLock {
            withContext(NonCancellable) {
                if (epoch != epochs.get()) return@withContext failure(ErrorCode.STORAGE_WIPED)
                val sent = adoptSending(generation, seed, initiator)
                if (!receiving.value) return@withContext sent
                val state = when (val read = loadLocked()) {
                    is Outcome.Failure -> return@withContext read
                    is Outcome.Success -> read.value ?: MailboxState.empty().also { fresh -> held = fresh }
                }
                val before = state.receiveGenerations
                val now = clock.nowEpochMillis()
                when (val seeded = ratchet.seedReceive(state, generation, seed, initiator, now)) {
                    is Outcome.Failure -> seeded
                    is Outcome.Success -> saveLocked(state).also { saved ->
                        added = saved is Outcome.Success && state.receiveGenerations != before
                        if (saved is Outcome.Success) healthState.update { it.copy(seeded = true) }
                    }
                }.let { received -> if (sent is Outcome.Failure) sent else received }
            }
        }
        // Only a new receiving generation changes the topics: re-adopting a held one never interrupts listening.
        if (added) topicsChanged.update { it + 1 }
        return result
    }

    private suspend fun adoptSending(generation: Long, seed: SecretBytes, initiator: Boolean): Outcome<Unit> {
        val state = when (val read = load(sendVault)) {
            is Outcome.Failure -> return read
            is Outcome.Success -> read.value ?: MailboxState.empty()
        }
        return try {
            when (val seeded = ratchet.seedSend(state, generation, seed, initiator, clock.nowEpochMillis())) {
                is Outcome.Failure -> seeded
                is Outcome.Success -> save(sendVault, state)
            }
        } finally {
            state.close()
        }
    }

    /**
     * Seals [message] under every held sending generation and publishes each frame on its topic for today.
     * CRYPTO_RATCHET_NO_SESSION before the first session; the tier's own failure when it cannot be read now (for
     * example the device is locked); SIGNALING_ALL_BROKERS_DOWN when no broker took the newest frame in time.
     *
     * With [retainSeconds] (a Location message only), [beforeRetain] is first handed every topic that may hold a
     * retained message once this send is out, each new one owed by every configured broker, so its owner can keep them
     * across a process death; false refuses the send (STORAGE_IO) before anything leaves: nothing is retained that
     * could not be cleared after a restart (security re-review M1). A send that would need room still held by topics
     * owed a clear is refused (PLATFORM_RESOURCE_EXHAUSTED; security re-review L1).
     */
    suspend fun send(
        message: MailboxMessage,
        retainSeconds: Long? = null,
        beforeRetain: suspend (List<RetainedDebt>) -> Boolean = { true },
    ): Outcome<Unit> {
        // Only location is ever retained (PROTOCOL.md section 17.1): the latest update, or the Stop that replaces it at
        // a share's end. Nothing else lingers on a broker.
        require(retainSeconds == null || message is MailboxMessage.Location) { "Invariant: only Location is retained" }
        fanout.ensureStarted(scope)
        var own: OwnSubscription? = null
        var handedOff = false
        try {
            val frames = sealToSend(message) { subscription -> own = subscription }
            return when (frames) {
                is Outcome.Failure -> frames
                is Outcome.Success -> {
                    val refused = retainSeconds?.let { seconds ->
                        val topics = frames.value.mapTo(HashSet()) { it.first }
                        retire(topics, own)
                        admitRetained(topics, seconds, beforeRetain)
                    }
                    if (refused != null) return refused
                    handedOff = true
                    publish(frames.value, own, retainSeconds)
                }
            }
        } finally {
            // A pre-opened subscription never outlives a send that failed, was refused or threw (protocol review N2).
            if (!handedOff) own?.close()
        }
    }

    /**
     * Whether a retained send to [topics] may go: room for them among the remembered topics without forgetting one
     * still owed a clear, and [beforeRetain] kept what will be owed. Null when it may; otherwise why not.
     */
    private suspend fun admitRetained(
        topics: Set<Topic>,
        retainSeconds: Long,
        beforeRetain: suspend (List<RetainedDebt>) -> Boolean,
    ): Outcome<Unit>? {
        val left = retainSeconds.coerceIn(1L, MAX_RETAIN_SECONDS) * MILLIS_PER_SECOND
        val planned = synchronized(retained) {
            if (!makeRoom(topics.count { it !in retained })) return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            val debts = debtsLocked(clock.bootElapsedMillis()).associateByTo(LinkedHashMap()) { it.topic }
            topics.forEach { topic ->
                val earlier = debts[topic.value]
                debts[topic.value] = RetainedDebt(
                    topic = topic.value,
                    brokers = fanout.brokerIds + earlier?.brokers.orEmpty(),
                    leftMillis = maxOf(left, earlier?.leftMillis ?: 0L),
                    lenient = false,
                    brokerSet = fanout.brokerSet,
                )
            }
            debts.values.toList()
        }
        if (!beforeRetain(planned)) return failure(ErrorCode.STORAGE_IO)
        return null
    }

    /**
     * Every topic that may still hold this phone's retained message and the brokers still owed its clear, with the
     * time left before each is given up (boot clock), for its owner to keep across a process death. O(t), t at most
     * [MAX_OWED_TOPICS] (twice that just after [oweAgain]).
     */
    fun retainedDebts(): List<RetainedDebt> = synchronized(retained) { debtsLocked(clock.bootElapsedMillis()) }

    /**
     * After a process death: what an earlier process owed ([retainedDebts], kept by the owner) is owed again here, so
     * [clearRetained] clears it, whatever day it was retained on (security re-review M1). Topics that are not topics,
     * brokers that are no longer configured (nothing can reach them; their own expiry ends the message) and debts with
     * no time left are dropped. A debt kept under another broker list ([RetainedDebt.brokerSet]: ids are positional, so
     * "broker-2" may now be another host) is owed by every configured broker (security re-review N3). At most
     * [MAX_OWED_TOPICS], the owner's own bound too, are taken, and none is ever dropped for room: this process may then
     * owe up to twice that until they are cleared. Merges with what this process already owes. O(t).
     */
    fun oweAgain(debts: List<RetainedDebt>) {
        val now = clock.bootElapsedMillis()
        val configured = fanout.brokerIds
        synchronized(retained) {
            expireOwed(now)
            debts.take(MAX_OWED_TOPICS).forEach { debt ->
                val topic = Topic.parse(debt.topic) ?: return@forEach
                val brokers = if (debt.brokerSet == fanout.brokerSet) {
                    debt.brokers.filterTo(HashSet()) { it in configured }
                } else {
                    configured.toHashSet()
                }
                if (brokers.isEmpty() || debt.leftMillis <= 0) return@forEach
                // Never dropped for room: at most twice the usual number (this process's own and the owner's).
                if (topic !in retained) makeRoom(1)
                val entry = retained.getOrPut(topic) { Owed(now, debt.lenient) }
                entry.lenient = if (entry.brokers.isEmpty()) debt.lenient else entry.lenient && debt.lenient
                entry.brokers += brokers
                entry.until = maxOf(entry.until, now + debt.leftMillis.coerceAtMost(MAX_RETAIN_MILLIS))
                // A clear already on its way counts for none of these brokers: they are tried again.
                entry.version++
            }
        }
    }

    /** What is owed now, under the [retained] lock. */
    private fun debtsLocked(now: Long): List<RetainedDebt> {
        expireOwed(now)
        return retained.filter { (_, owed) -> owed.brokers.isNotEmpty() }.map { (topic, owed) ->
            val left = (owed.until - now).coerceAtLeast(1L)
            RetainedDebt(topic.value, owed.brokers.toSet(), left, owed.lenient, fanout.brokerSet)
        }
    }

    /**
     * Clears this phone's retained message (ADR-117: a share stopped or ended): an empty retained message on every
     * topic that may hold one, until every broker that may hold it took the clear; today's sending topics, when the
     * sending tier can be read now and this process knows nothing of them (it died after a retained send), are owed by
     * every configured broker. Success only once nothing is owed; a broker that was down keeps its topic owed, tried
     * again at the next call, until the broker took the clear or the retained message's own expiry passed (each
     * retained send says it, the share's time left at most).
     */
    suspend fun clearRetained(): Outcome<Unit> {
        fanout.ensureStarted(scope)
        val now = clock.bootElapsedMillis()
        val targets = LinkedHashMap<Topic, OwedSnapshot>()
        synchronized(retained) {
            expireOwed(now)
            retained.forEach { (topic, owed) -> if (owed.brokers.isNotEmpty()) targets[topic] = owed.snapshot() }
        }
        todaysSendTopics()?.forEach { topic ->
            val known = synchronized(retained) { topic in retained }
            if (!known) targets[topic] = OwedSnapshot(fanout.brokerIds, version = -1, lenient = true, known = false)
        }
        if (targets.isEmpty()) return Outcome.Unit
        val left = clearTopics(targets, opened = null)
        return if (left.isEmpty()) Outcome.Unit else failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)
    }

    /** Clears every remembered topic outside [now] (another day or generation), before a retained send to [now]. */
    private suspend fun retire(now: Set<Topic>, own: OwnSubscription?) {
        val stale = synchronized(retained) {
            expireOwed(clock.bootElapsedMillis())
            retained.filter { (topic, owed) -> topic !in now && owed.brokers.isNotEmpty() }
                .mapValuesTo(LinkedHashMap()) { (_, owed) -> owed.snapshot() }
        }
        if (stale.isNotEmpty()) clearTopics(stale, own)
    }

    /**
     * Clears each of [targets] and records which brokers took it; the topics still owed afterwards. A remembered topic
     * loses only the brokers that cleared it, and only if no retained send used it meanwhile; one not remembered is
     * remembered now with the brokers that did not clear it (none: known clean) when there is room, and is otherwise
     * still owed (found again by the next clear) but never makes room by forgetting another one still owed.
     */
    private suspend fun clearTopics(targets: Map<Topic, OwedSnapshot>, opened: OwnSubscription?): Set<Topic> {
        val cleared = clearEach(targets, opened)
        val now = clock.bootElapsedMillis()
        return synchronized(retained) {
            val left = HashSet<Topic>()
            targets.forEach { (topic, snapshot) ->
                val done = cleared[topic].orEmpty()
                val entry = retained[topic]
                if (entry == null && !snapshot.known) {
                    val rest = snapshot.brokers - done
                    if (makeRoom(1)) {
                        retained[topic] = Owed(now + MAX_RETAIN_MILLIS, lenient = true).also { it.brokers += rest }
                    }
                    if (rest.isNotEmpty()) left += topic
                } else if (entry != null) {
                    if (entry.version == snapshot.version) entry.brokers -= done
                    if (entry.brokers.isNotEmpty()) left += topic
                }
            }
            makeRoom(0)
            left
        }
    }

    /** An empty retained message on each of [targets] until each broker it is owed by took it; who took each. */
    private suspend fun clearEach(
        targets: Map<Topic, OwedSnapshot>,
        opened: OwnSubscription?,
    ): Map<Topic, Set<String>> {
        val cleared = HashMap<Topic, Set<String>>()
        // At most MAX_OWED_TOPICS topics, so they fit one fan-out subscription's limit in chunks.
        targets.keys.chunked(MAX_TOPICS_PER_CLEAR).forEach { chunk ->
            val own = opened ?: OwnSubscription(chunk.toSet())
            try {
                chunk.forEach { topic -> cleared[topic] = clearOne(own, topic, targets.getValue(topic)) }
            } finally {
                if (opened == null) own.close()
            }
        }
        return cleared
    }

    /**
     * Sends [topic]'s clear until every broker in [owed] took it, within [MailboxConfig.publishTimeout], backing off
     * between tries (a broker still connecting or reconnecting gets it on a later try); the brokers that took it.
     */
    private suspend fun clearOne(own: OwnSubscription, topic: Topic, owed: OwedSnapshot): Set<String> {
        val left = owed.brokers.toHashSet()
        val done = HashSet<String>()
        var pause = config.publishRetry
        withTimeoutOrNull(config.publishTimeout) {
            while (left.isNotEmpty()) {
                val report = when (val carrier = carrier(own)) {
                    is Outcome.Failure -> {
                        if (carrier.error.code != ErrorCode.SIGNALING_ALL_BROKERS_DOWN) return@withTimeoutOrNull
                        null
                    }
                    is Outcome.Success ->
                        (carrier.value.publishRetained(topic, EMPTY, CLEAR_SECONDS) as? Outcome.Success)?.value
                }
                if (report != null) {
                    // A broker that keeps no retained messages cleared nothing, unless nothing says it ever kept one.
                    val took = if (owed.lenient) report.kept + report.notRetaining else report.kept
                    left -= took
                    done += took
                }
                if (left.isNotEmpty()) {
                    delay(pause)
                    pause = (pause * 2).coerceAtMost(CLEAR_RETRY_MAX)
                }
            }
        }
        return done
    }

    /**
     * Before a retained send on [topic]: every broker in [brokers] may hold it from now until [until]. Returns the
     * brokers that already may have held one, so a broker that answers it keeps nothing is forgotten only if it was
     * not owed before.
     */
    private fun oweRetained(topic: Topic, brokers: Set<String>, until: Long): Set<String> = synchronized(retained) {
        val entry = retained.getOrPut(topic) { Owed(until, lenient = false) }
        val before = if (entry.lenient) emptySet() else entry.brokers.toSet()
        entry.lenient = false
        entry.brokers += brokers
        entry.until = maxOf(entry.until, until)
        entry.version++
        makeRoom(0)
        before
    }

    /** The brokers in [brokers] said they keep no retained messages: they hold nothing of [topic]'s. */
    private fun forgiveRetained(topic: Topic, brokers: Set<String>) {
        if (brokers.isEmpty()) return
        synchronized(retained) { retained[topic]?.brokers?.removeAll(brokers) }
    }

    /**
     * Drops topics whose retained message every broker has expired by itself, by the boot clock [now] (security
     * re-review L1: a wall clock moved forward never gives one up early). Under the [retained] lock.
     */
    private fun expireOwed(now: Long) {
        retained.entries.removeAll { (_, owed) -> owed.until <= now }
    }

    /**
     * Makes room for [extra] more topics within [MAX_OWED_TOPICS] by forgetting topics known clean, oldest first; never
     * one still owed a clear (security re-review L1). False when that is not enough: the caller refuses whatever
     * needed the room. Under the [retained] lock. O(t).
     */
    private fun makeRoom(extra: Int): Boolean {
        while (retained.size + extra > MAX_OWED_TOPICS) {
            val clean = retained.entries.firstOrNull { it.value.brokers.isEmpty() }?.key ?: return false
            retained.remove(clean)
        }
        return true
    }

    /** Today's sending topics, or null when the sending tier cannot be read now (for example the device is locked). */
    private suspend fun todaysSendTopics(): Set<Topic>? = mutex.withLock {
        withContext(NonCancellable) {
            val state = (load(sendVault) as? Outcome.Success)?.value ?: return@withContext null
            try {
                ratchet.sendTopics(state, clock.nowEpochMillis()).mapTo(HashSet(), Topic::fromDerived)
            } finally {
                state.close()
            }
        }
    }

    /**
     * Seals [message] under every held sending generation and saves the advanced state, under the mutex; hands the
     * pre-opened outbound subscription (when there is no inbox subscription to borrow) to [opened] before anything
     * can fail, so the caller always closes it.
     */
    private suspend fun sealToSend(
        message: MailboxMessage,
        opened: (OwnSubscription) -> Unit,
    ): Outcome<List<Pair<Topic, ByteArray>>> =
        mutex.withLock {
            withContext(NonCancellable) {
                val state = when (val read = load(sendVault)) {
                    is Outcome.Failure -> return@withContext read
                    is Outcome.Success -> read.value ?: return@withContext failure(ErrorCode.CRYPTO_RATCHET_NO_SESSION)
                }
                try {
                    // Without the inbox's subscription to borrow, the outbound connections start now, while the
                    // frames are sealed and saved, rather than after (invitation latency, ROADMAP M5B).
                    if (live == null) {
                        val now = clock.nowEpochMillis()
                        val topics = ratchet.sendTopics(state, now).mapTo(HashSet(), Topic::fromDerived)
                        OwnSubscription(topics).also { subscription ->
                            opened(subscription)
                            subscription.get()
                        }
                    }
                    val plaintext = MailboxCodec.encodeMessage(message)
                    val sealed = ratchet.seal(state, plaintext, clock.nowEpochMillis())
                    plaintext.fill(0)
                    when (sealed) {
                        is Outcome.Failure -> sealed
                        // Saved before anything leaves: a key is never used twice, even across process death.
                        is Outcome.Success -> when (val saved = save(sendVault, state)) {
                            is Outcome.Failure -> saved
                            is Outcome.Success -> Outcome.Success(
                                sealed.value.map { frame ->
                                    Topic.fromDerived(frame.topic) to MailboxCodec.encodeFrame(frame.frame)
                                },
                            )
                        }
                    }
                } finally {
                    state.close()
                }
            }
        }

    /**
     * The partner's messages, authentic, fresh and each once, while collected. Waits for a seeding while ringing is
     * on; follows day changes, new generations and the clock. Never ends on its own; broker failures are retried by
     * the fan-out.
     */
    fun inbox(): Flow<MailboxMessage> = channelFlow {
        fanout.ensureStarted(scope)
        val active = HashMap<Long, Listening>()
        try {
            while (true) {
                val seen = topicsChanged.value
                val now = clock.nowEpochMillis()
                val wanted = wantedTopics(now)
                val complete = wanted != null && rotate(active, wanted, UtcDays.dayOf(now)) { frame ->
                    receive(frame)?.let { message -> this@channelFlow.send(message) }
                }
                healthState.update { it.copy(listening = active.isNotEmpty()) }
                val wait = if (complete) {
                    minOf(UtcDays.millisUntilChange(now), config.expireEvery.inWholeMilliseconds)
                } else {
                    // The record could not be read now (for example the Keystore), or a subscription did not open.
                    config.listenRetry.inWholeMilliseconds
                }
                withTimeoutOrNull(wait.milliseconds) { topicsChanged.first { it != seen } }
            }
        } finally {
            live = null
            active.values.forEach { listening -> listening.close() }
            healthState.update { it.copy(listening = false) }
        }
    }

    /**
     * Makes [active] match [wanted] by difference: a day whose topics stay keeps its subscription; a new or changed
     * one gets a new subscription before the old one closes. The subscription lent to [publish] moves to [today]'s
     * (or any open one) before anything closes. False when a subscription could not open.
     */
    private fun CoroutineScope.rotate(
        active: MutableMap<Long, Listening>,
        wanted: Map<Long, Set<Topic>>,
        today: Long,
        handle: suspend (ByteArray) -> Unit,
    ): Boolean {
        var complete = true
        val replaced = ArrayList<Listening>()
        for ((day, topics) in wanted.filter { (day, topics) -> active[day]?.topics != topics }) {
            val opened = fanout.subscribe(topics)
            if (opened is Outcome.Success) {
                val subscription = opened.value
                val job = launch { subscription.frames.collect { frame -> handle(frame.payload) } }
                active.put(day, Listening(topics, subscription, job))?.let(replaced::add)
            } else {
                complete = false
            }
        }
        active.keys.filter { day -> day !in wanted }.forEach { day -> active.remove(day)?.let(replaced::add) }
        live = (active[today] ?: active.values.firstOrNull())?.subscription
        replaced.forEach { listening -> listening.close() }
        return complete
    }

    /**
     * The inbound topics of each listening day (empty while not ringing or not seeded); null when the receiving tier
     * cannot be read now. Moves the floors by the clock first.
     */
    private suspend fun wantedTopics(now: Long): Map<Long, Set<Topic>>? = mutex.withLock {
        withContext(NonCancellable) {
            if (!receiving.value) return@withContext emptyMap()
            val state = when (val read = loadLocked()) {
                is Outcome.Failure -> return@withContext null
                is Outcome.Success -> read.value ?: return@withContext emptyMap()
            }
            if (ratchet.expire(state, now) && saveLocked(state) is Outcome.Failure) return@withContext null
            UtcDays.listeningDays(now).associateWith { day ->
                ratchet.receiveTopics(state, day).mapTo(HashSet()) { bytes -> Topic.fromDerived(bytes) }
            }.filterValues { topics -> topics.isNotEmpty() }
        }
    }

    /** Forgets everything (pairing reset, unpairing): both tiers are crypto-shredded. Bumps the [epoch] first. */
    suspend fun wipe(): Outcome<Unit> {
        epochs.incrementAndGet()
        val result = mutex.withLock {
            withContext(NonCancellable) {
                dropHeld()
                val sent = sendVault.wipe()
                val received = receiveVault.wipe()
                val kept = early?.wipe() ?: Outcome.Unit
                when {
                    sent is Outcome.Failure -> sent
                    received is Outcome.Failure -> received
                    else -> kept
                }
            }
        }
        healthState.update { MailboxHealth(refused = it.refused) }
        topicsChanged.update { it + 1 }
        return result
    }

    private suspend fun shredReceiving(): Outcome<Unit> {
        val result = mutex.withLock {
            withContext(NonCancellable) {
                dropHeld()
                val received = receiveVault.wipe()
                val kept = early?.wipe() ?: Outcome.Unit
                if (received is Outcome.Failure) received else kept
            }
        }
        if (result is Outcome.Failure) logger.debug(TAG, SHRED_FAILED)
        healthState.update { it.copy(seeded = false, lastFrameAt = null) }
        return result
    }

    /** One inbound frame: checks that cost nothing first, then the ratchet; null when refused or a duplicate. */
    private suspend fun receive(payload: ByteArray): MailboxMessage? {
        if (payload.size != MailboxCodec.FRAME_SIZE) return refuse()
        val frame = (MailboxCodec.decodeFrame(payload) as? Outcome.Success)?.value ?: return refuse()
        val now = clock.nowEpochMillis()
        var closed = false
        val plaintext = mutex.withLock {
            withContext(NonCancellable) {
                if (!receiving.value) return@withContext null
                val state = (loadLocked() as? Outcome.Success)?.value ?: return@withContext null
                val generations = state.receiveGenerations
                val opened = ratchet.open(state, frame, now) { fastForward.tryAcquire(clock.monotonicNanos()) }
                closed = state.receiveGenerations != generations
                val plain = (opened as? Outcome.Success)?.value ?: return@withContext null
                // Not kept unless saved: otherwise the same frame could be accepted again after a restart.
                if (saveLocked(state) is Outcome.Failure) null.also { plain.fill(0) } else plain
            }
        } ?: return refuse()
        // The newest generation closed the older one: its topics are no longer listened to.
        if (closed) topicsChanged.update { it + 1 }
        val message = (MailboxCodec.decodeMessage(plaintext) as? Outcome.Success)?.value
        val digest = digestOf(plaintext)
        plaintext.fill(0)
        // A range check, not a subtraction: a hostile sentAt cannot overflow it (protocol review L-F). A retained
        // Location may be older (ADR-117); never one from the future beyond the usual skew.
        val fresh = config.freshness.inWholeMilliseconds
        val oldest = if (message is MailboxMessage.Location) config.retainedAge.inWholeMilliseconds else fresh
        if (message == null || message.sentAt !in (now - oldest)..(now + fresh)) {
            (message as? MailboxMessage.Location)?.wipe()
            return refuse()
        }
        // The same message sealed under the previous generation too: delivered once.
        if (!synchronized(recent) { recent.add(digest) }) return null
        healthState.update { it.copy(lastFrameAt = now) }
        return message
    }

    private fun refuse(): MailboxMessage? {
        healthState.update { it.copy(refused = it.refused + 1) }
        logger.debug(TAG, REFUSED)
        return null
    }

    /**
     * Publishes every frame at once, newest generation first in [frames]; the result is the newest frame's, so an
     * older generation that cannot be delivered never fails the send (protocol review L-H), though the send returns
     * only once every frame was taken or timed out (at most [MailboxConfig.publishTimeout]). Each try borrows
     * the inbox's current subscription, re-read every time so a subscription closed at midnight is never retried
     * (protocol review M-C); without one, a short-lived subscription on the outbound topics carries the frames.
     */
    private suspend fun publish(
        frames: List<Pair<Topic, ByteArray>>,
        opened: OwnSubscription?,
        retainSeconds: Long? = null,
    ): Outcome<Unit> {
        val own = opened ?: OwnSubscription(frames.mapTo(HashSet()) { it.first })
        return try {
            coroutineScope {
                frames.map { (topic, bytes) ->
                    async {
                        withTimeoutOrNull(config.publishTimeout) {
                            var result = publishOnce(own, topic, bytes, retainSeconds)
                            while (result is Outcome.Failure &&
                                result.error.code == ErrorCode.SIGNALING_ALL_BROKERS_DOWN
                            ) {
                                delay(config.publishRetry)
                                result = publishOnce(own, topic, bytes, retainSeconds)
                            }
                            result
                        } ?: failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)
                    }
                }.awaitAll().first()
            }
        } finally {
            own.close()
        }
    }

    private suspend fun publishOnce(
        own: OwnSubscription,
        topic: Topic,
        bytes: ByteArray,
        retainSeconds: Long? = null,
    ): Outcome<Unit> {
        val carrier = when (val opened = carrier(own)) {
            is Outcome.Failure -> return opened
            is Outcome.Success -> opened.value
        }
        if (retainSeconds == null) return carrier.publish(topic, bytes)
        val until = clock.bootElapsedMillis() + retainSeconds.coerceIn(1L, MAX_RETAIN_SECONDS) * MILLIS_PER_SECOND
        var before: Set<String> = emptySet()
        // Owed before anything is sent: a broker that stored it but whose answer was lost is still cleared later.
        val sent = carrier.publishRetained(topic, bytes, retainSeconds) { brokers ->
            before = oweRetained(topic, brokers, until)
        }
        return when (sent) {
            is Outcome.Failure -> sent
            is Outcome.Success -> {
                forgiveRetained(topic, sent.value.notRetaining - before)
                if (sent.value.taken) Outcome.Unit else failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)
            }
        }
    }

    /** The inbox's current subscription, re-read each time, or the send's own one. */
    private suspend fun carrier(own: OwnSubscription): Outcome<BrokerFanout.Subscription> =
        live?.let { Outcome.Success(it) } ?: own.get()

    /** A short-lived subscription opened on first need and closed after the send. */
    private inner class OwnSubscription(private val topics: Set<Topic>) {
        private val lock = Mutex()
        private var subscription: BrokerFanout.Subscription? = null
        private var closed = false

        suspend fun get(): Outcome<BrokerFanout.Subscription> = lock.withLock {
            subscription?.let { return@withLock Outcome.Success(it) }
            if (closed) return@withLock failure(ErrorCode.SIGNALING_ALL_BROKERS_DOWN)
            fanout.subscribe(topics).also { opened -> if (opened is Outcome.Success) subscription = opened.value }
        }

        suspend fun close() = withContext(NonCancellable) {
            lock.withLock {
                closed = true
                subscription?.close()
                subscription = null
            }
        }
    }

    /** The receiving state, loading it once; null when there is none. A failure is temporary. */
    private suspend fun loadLocked(): Outcome<MailboxState?> {
        if (loaded) return Outcome.Success(held)
        val read = load(receiveVault)
        if (read is Outcome.Success) {
            held?.close()
            held = read.value
            loaded = true
            healthState.update { it.copy(seeded = held?.receiving == true) }
        }
        return read
    }

    private suspend fun saveLocked(state: MailboxState): Outcome<Unit> {
        val saved = save(receiveVault, state)
        // What is in memory is ahead of what is stored: forget it and reload, never accept a frame twice.
        if (saved is Outcome.Failure) dropHeld()
        return saved
    }

    private fun dropHeld() {
        held?.close()
        held = null
        loaded = false
    }

    /** One tier's state; a corrupt record is shredded and reads as none (the next session reseeds). */
    private suspend fun load(vault: MailboxVault): Outcome<MailboxState?> {
        val record = when (val read = vault.load()) {
            is Outcome.Failure -> return read
            is Outcome.Success -> read.value ?: return Outcome.Success(null)
        }
        val state = record.use { secret -> secret.read(::decodeRecord) }
        if (state == null) {
            logger.debug(TAG, CORRUPT)
            vault.wipe()
        }
        return Outcome.Success(state)
    }

    private suspend fun save(vault: MailboxVault, state: MailboxState): Outcome<Unit> =
        SecretBytes.adopt(encodeRecord(state)).use { record -> vault.save(record) }

    private companion object {
        val TAG = LogTag.of("Mailbox")
        val REFUSED = LogEvent.of("mailbox.refused")
        val CORRUPT = LogEvent.of("mailbox.corrupt")
        val SHRED_FAILED = LogEvent.of("mailbox.shred_failed")
        const val SECONDS_PER_MINUTE = 60.0
        const val SHRED_ATTEMPTS = 3
        const val RECORD_VERSION = 2

        /**
         * Topics remembered as possibly holding this phone's retained message: two generations around a day change,
         * today's two found again after a process death, and room for what an earlier process still owed.
         */
        const val MAX_OWED_TOPICS = MAX_OWED_RETAINED
        const val MAX_TOPICS_PER_CLEAR = 4
        const val CLEAR_SECONDS = 1L
        val CLEAR_RETRY_MAX = 4.seconds

        /** The longest any broker keeps a retained message (HiveMqTransport's cap): a day. */
        const val MAX_RETAIN_SECONDS = 24L * 60 * 60
        const val MILLIS_PER_SECOND = 1_000L
        const val MAX_RETAIN_MILLIS = MAX_RETAIN_SECONDS * MILLIS_PER_SECOND
        val EMPTY = ByteArray(0)

        /** Total: a record of the wrong version, or a corrupt state, is null. */
        fun decodeRecord(bytes: ByteArray): MailboxState? {
            if (bytes.isEmpty() || bytes[0].toInt() != RECORD_VERSION) return null
            val stateBytes = bytes.copyOfRange(1, bytes.size)
            val state = MailboxStateCodec.decode(stateBytes)
            stateBytes.fill(0)
            return (state as? Outcome.Success)?.value
        }

        fun encodeRecord(state: MailboxState): ByteArray {
            val encoded = MailboxStateCodec.encode(state)
            val out = ByteArray(1 + encoded.size)
            out[0] = RECORD_VERSION.toByte()
            encoded.copyInto(out, 1)
            encoded.fill(0)
            return out
        }

        /** A message's identity for de-duplication: the hash of its padded plaintext (never kept in clear). */
        fun digestOf(plaintext: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(plaintext)
            .joinToString("") { byte -> "%02x".format(byte.toInt() and BYTE_MASK) }

        const val BYTE_MASK = 0xFF
    }
}
