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

/** Bounds and timing of the mailbox (ADR-067). */
data class MailboxConfig(
    /** How far a message's own timestamp may be from this phone's clock. */
    val freshness: Duration = 120.seconds,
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
 *   the inbox's live subscription when there is one.
 * - **Receiving ([inbox]):** listens on the receiving generations' topics of the listening days, adjusting
 *   subscriptions by difference so a day or generation that stays is never interrupted. Each frame is size-checked,
 *   opened (a forged or replayed frame changes nothing; costly fast-forwards are budgeted), the advanced state saved
 *   (not cancellable), the message decoded, checked for freshness and de-duplicated.
 *
 * Every state access is confined by one mutex. Thread-safe.
 */
@Suppress("TooManyFunctions") // Seeding, sending, receiving and both stored tiers, kept in one confinement domain.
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
     */
    suspend fun send(message: MailboxMessage): Outcome<Unit> {
        fanout.ensureStarted(scope)
        var own: OwnSubscription? = null
        var handedOff = false
        try {
            val frames = sealToSend(message) { subscription -> own = subscription }
            return when (frames) {
                is Outcome.Failure -> frames
                is Outcome.Success -> {
                    handedOff = true
                    publish(frames.value, own)
                }
            }
        } finally {
            // A pre-opened subscription never outlives a send that failed or threw (protocol review N2).
            if (!handedOff) own?.close()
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
        // A range check, not a subtraction: a hostile sentAt cannot overflow it (protocol review L-F).
        val fresh = config.freshness.inWholeMilliseconds
        if (message == null || message.sentAt !in (now - fresh)..(now + fresh)) return refuse()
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
    private suspend fun publish(frames: List<Pair<Topic, ByteArray>>, opened: OwnSubscription?): Outcome<Unit> {
        val own = opened ?: OwnSubscription(frames.mapTo(HashSet()) { it.first })
        return try {
            coroutineScope {
                frames.map { (topic, bytes) ->
                    async {
                        withTimeoutOrNull(config.publishTimeout) {
                            var result = publishOnce(own, topic, bytes)
                            while (result is Outcome.Failure &&
                                result.error.code == ErrorCode.SIGNALING_ALL_BROKERS_DOWN
                            ) {
                                delay(config.publishRetry)
                                result = publishOnce(own, topic, bytes)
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

    private suspend fun publishOnce(own: OwnSubscription, topic: Topic, bytes: ByteArray): Outcome<Unit> {
        val carrier = live ?: when (val opened = own.get()) {
            is Outcome.Failure -> return opened
            is Outcome.Success -> opened.value
        }
        return carrier.publish(topic, bytes)
    }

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
