package nook.feature.location

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import nook.core.common.error.ErrorCode
import nook.core.common.error.NookError
import nook.core.common.log.LogEvent
import nook.core.common.log.LogField
import nook.core.common.log.LogLevel
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.location.GeoPoint
import nook.core.location.LocationFix
import nook.core.location.SourceEvent
import nook.core.protocol.location.LocationCodec
import nook.core.protocol.location.LocationMessage
import nook.core.protocol.shared.ProtocolFeatures
import nook.core.rtc.ChatLink
import nook.core.rtc.ChatSend
import nook.core.rtc.LocationInbound
import nook.core.rtc.LocationMailbox
import nook.core.rtc.LocationTransport
import nook.core.rtc.MailboxLocationInbound
import nook.core.rtc.PartnerFeatures
import nook.core.rtc.RetainedClear
import nook.core.testing.FakeBatterySource
import nook.core.testing.FakeClock
import nook.core.testing.FakeLocationSource
import nook.core.testing.SeededRandomSource

/** Setting rows in memory: what the encrypted database would hold. */
internal class MemoryRows : LocationRows {
    val values = LinkedHashMap<String, String>()
    var locked = false

    override suspend fun read(key: String): Outcome<String?> = guard { values[key] }

    override suspend fun write(key: String, value: String): Outcome<Unit> = guard { values[key] = value }

    override suspend fun delete(key: String): Outcome<Unit> = guard { values.remove(key) }

    private fun <T> guard(block: () -> T): Outcome<T> =
        if (locked) Outcome.Failure(NookError(ErrorCode.STORAGE_LOCKED)) else Outcome.Success(block())
}

/**
 * The ledger as its sealed preferences would hold it: kept across engine instances (a process death) and writable
 * while [MemoryRows] is locked. [broken] makes every write fail; [keepsOldOnFailure] models a failed commit that leaves
 * the previous file in place (re-review M-A), and [eraseWorks] whether erasing (file delete or key destroy) succeeds.
 * [unreadable] makes reads fail without touching what is kept (re-review L-C).
 */
internal class MemoryLedger : ShareLedger {
    var stored: String? = null
    var broken = false
    var keepsOldOnFailure = false
    var eraseWorks = true
    var unreadable = false
    var erases = 0

    override suspend fun read(): LedgerRead = when {
        unreadable -> LedgerRead.Unreadable
        stored == null -> LedgerRead.Loaded(LedgerState())
        else -> LedgerCodec.decode(stored)?.let { LedgerRead.Loaded(it) } ?: LedgerRead.Damaged
    }

    override suspend fun write(state: LedgerState): Boolean {
        if (broken) {
            if (!keepsOldOnFailure) stored = null
            return false
        }
        stored = LedgerCodec.encode(state)
        return true
    }

    override suspend fun erase(): Boolean {
        erases++
        if (eraseWorks) stored = null
        return eraseWorks
    }

    val state: LedgerState get() = LedgerCodec.decode(stored) ?: LedgerState()
}

/** The previous process's exit, as Android's record would say. */
internal class FakeExits(var userStopped: Boolean = false) : ProcessExits {
    override fun stoppedByUserSince(wallMillis: Long): Boolean = userStopped
}

internal class RecordingLines : LocationLines {
    val codes = mutableListOf<String>()

    override suspend fun add(code: String) {
        codes += code
    }
}

/** Every log call as text, fields included: acceptance test 7 reads it for coordinates. */
internal class RecordingLogger : NookLogger {
    val entries = mutableListOf<String>()

    override fun isEnabled(level: LogLevel) = true

    override fun log(level: LogLevel, tag: LogTag, event: LogEvent, fields: List<LogField>) {
        entries += "${tag.name} ${event.name} $fields"
    }
}

/**
 * The notification as the engine sees it. [allowed]: Android starts the service. [enabled]: notifications and the
 * channel are on. [dismissed]: the person swiped it away; [repostWorks]: whether posting it again brings it back.
 */
internal class FakePresence(var allowed: Boolean = true) : SharerPresence {
    private val state = MutableStateFlow(false)
    override val shown: StateFlow<Boolean> = state.asStateFlow()
    var shows = 0
    var running = false
    var enabled = true
    var dismissed = false
    var repostWorks = true
    var reposts = 0

    override fun show(): Boolean {
        shows++
        if (allowed && enabled) {
            running = true
            state.value = true
        }
        return allowed
    }

    override fun canShow(): Boolean = enabled

    override fun verify(): IndicatorCheck {
        val check = when {
            !enabled -> IndicatorCheck.Blocked
            !running -> IndicatorCheck.NotRunning
            dismissed -> IndicatorCheck.Missing
            else -> IndicatorCheck.Visible
        }
        state.value = check == IndicatorCheck.Visible
        if (check == IndicatorCheck.Missing) {
            reposts++
            if (repostWorks) dismissed = false
        }
        return check
    }

    fun hide() {
        running = false
        state.value = false
    }
}

/**
 * The location channel between two test phones: a payload sent while both share session [epoch] and the receiving
 * side announced location reaches the peer; everything sent is decoded into [sent] (in order) for inspection.
 */
internal class FakeTransport : LocationTransport {
    override val link = MutableStateFlow<ChatLink?>(null)
    override val partnerFeatures = MutableStateFlow<PartnerFeatures?>(null)
    override val locationClosed = MutableStateFlow<Int?>(null)
    override val locationInbound = MutableSharedFlow<LocationInbound>(extraBufferCapacity = 64)
    var peer: FakeTransport? = null
    var deliver = true

    /** The channel is full (canSend false, or the token bucket spent): every send is Busy. */
    var busy = false
    val sent = mutableListOf<LocationMessage>()
    val raw = mutableListOf<ByteArray>()
    var attempts = 0

    override suspend fun sendLocation(epoch: Int, payload: ByteArray): ChatSend {
        attempts++
        if (busy) return ChatSend.Busy
        val features = partnerFeatures.value
        val usable = link.value?.epoch == epoch && features?.epoch == epoch &&
            ProtocolFeatures.has(features.features, ProtocolFeatures.LOCATION)
        if (!usable || payload.size != LocationTransport.LOCATION_PAYLOAD_SIZE) return ChatSend.Closed
        raw += payload.copyOf()
        sent += (LocationCodec.decode(payload) as Outcome.Success).value
        if (deliver) peer?.locationInbound?.tryEmit(LocationInbound(epoch, payload, 0))
        return ChatSend.Sent
    }
}

/**
 * The public brokers as a test sees them (ADR-117 amendment 2): what each broker retains on the one location topic, and
 * which are [down]. Outlives a phone's process (a [FakeMailbox] of a new process over the same world). [sameDay]: a
 * new process can find the topic again by itself (today's topics, derived from the sending tier); false models a topic
 * from an earlier UTC day, or a sending tier that cannot be read, which only the ledger names.
 */
internal class BrokerWorld(val brokers: Set<String> = setOf("broker-1")) {
    val retained = LinkedHashMap<String, Pair<Long, ByteArray>>()
    val down = HashSet<String>()
    var sameDay = true

    fun isEmpty(): Boolean = retained.isEmpty()
}

/**
 * The mailbox path as the engine sees it (ADR-117): what was published, retained and cleared, per broker of [world].
 * [locked] models the sending key that needs an unlocked device; [peer] is the partner's Companion Link, which gets
 * each message only while [deliver] (its link listens); [handRetainedTo] is a link that starts later and is handed the
 * retained update. Like the real mailbox it owes each topic's clear to the brokers a retained send reached, in memory
 * only ([owedClears] and [oweClears] carry it across a process death through the ledger), and hands every retained
 * send's topics to `keep` before anything leaves. [gate], when set, holds an update on the wire until completed.
 */
internal class FakeMailbox(val world: BrokerWorld = BrokerWorld()) : LocationMailbox {
    override val inbound = MutableSharedFlow<MailboxLocationInbound>(extraBufferCapacity = 64)
    var peer: FakeMailbox? = null
    var deliver = true
    var locked = false
    var clearWorks = true
    var keepRefused = 0
    var plainStops = 0
    var gate: CompletableDeferred<Unit>? = null
    val updates = mutableListOf<LocationMessage.Update>()
    val stops = mutableListOf<LocationMessage.Stop>()
    val sizes = mutableListOf<Int>()
    val retainSeconds = mutableListOf<Long>()
    val stopRetainSeconds = mutableListOf<Long>()

    /** What happened on the wire, in order: "update", "stop", "clear". */
    val events = mutableListOf<String>()
    var clears = 0
    private val owed = HashSet<String>()
    private var owedLeft = 0L

    /** The latest retained message on any broker; null when every broker is clear. */
    val retained: Pair<Long, ByteArray>? get() = world.retained.values.lastOrNull()

    override suspend fun publishUpdate(
        payload: ByteArray,
        sentAtMillis: Long,
        retainSeconds: Long,
        keep: suspend (List<RetainedClear>) -> Boolean,
    ): Outcome<Unit> {
        if (locked) return Outcome.Failure(NookError(ErrorCode.CRYPTO_USER_AUTHENTICATION_REQUIRED))
        if (!keep(planned(retainSeconds))) {
            keepRefused++
            return Outcome.Failure(NookError(ErrorCode.STORAGE_IO))
        }
        val copy = payload.copyOf()
        gate?.await()
        sizes += copy.size
        updates += (LocationCodec.decode(copy) as Outcome.Success).value as LocationMessage.Update
        this.retainSeconds += retainSeconds
        retain(sentAtMillis, copy, retainSeconds)
        events += "update"
        if (deliver) peer?.inbound?.tryEmit(MailboxLocationInbound(sentAtMillis, copy))
        return Outcome.Success(Unit)
    }

    override suspend fun publishStop(
        payload: ByteArray,
        sentAtMillis: Long,
        retainSeconds: Long?,
        keep: suspend (List<RetainedClear>) -> Boolean,
    ): Outcome<Unit> {
        if (locked) return Outcome.Failure(NookError(ErrorCode.CRYPTO_USER_AUTHENTICATION_REQUIRED))
        if (retainSeconds == null) {
            // Once, plain: nothing is retained and nothing is owed.
            stops += (LocationCodec.decode(payload) as Outcome.Success).value as LocationMessage.Stop
            plainStops++
            events += "plain stop"
            if (deliver) peer?.inbound?.tryEmit(MailboxLocationInbound(sentAtMillis, payload))
            return Outcome.Success(Unit)
        }
        if (!keep(planned(retainSeconds))) {
            keepRefused++
            return Outcome.Failure(NookError(ErrorCode.STORAGE_IO))
        }
        sizes += payload.size
        stops += (LocationCodec.decode(payload) as Outcome.Success).value as LocationMessage.Stop
        stopRetainSeconds += retainSeconds
        // Retained in place of the update: a broker that misses the clear hands out the Stop.
        retain(sentAtMillis, payload.copyOf(), retainSeconds)
        events += "stop"
        if (deliver) peer?.inbound?.tryEmit(MailboxLocationInbound(sentAtMillis, payload))
        return Outcome.Success(Unit)
    }

    override suspend fun clearRetained(): Outcome<Unit> {
        clears++
        events += "clear"
        if (!clearWorks) return Outcome.Failure(NookError(ErrorCode.SIGNALING_ALL_BROKERS_DOWN))
        // Today's topic found again by itself, on every broker it can reach (a lenient clear).
        if (world.sameDay) world.brokers.filter { it !in world.down }.forEach { world.retained.remove(it) }
        owed.filter { it !in world.down }.forEach { broker ->
            world.retained.remove(broker)
            owed -= broker
        }
        return if (owed.isEmpty()) {
            Outcome.Success(Unit)
        } else {
            Outcome.Failure(NookError(ErrorCode.SIGNALING_ALL_BROKERS_DOWN))
        }
    }

    override fun owedClears(): List<RetainedClear> =
        if (owed.isEmpty()) emptyList() else listOf(RetainedClear(TOPIC, owed.toSet(), owedLeft, lenient = false))

    override fun oweClears(clears: List<RetainedClear>) {
        clears.filter { it.topic == TOPIC }.forEach { clear ->
            owed += clear.brokers.filter { it in world.brokers }
            owedLeft = maxOf(owedLeft, clear.leftMillis)
        }
    }

    /** The partner's link starts now and gets the retained update, as a broker hands it on subscribe. */
    fun handRetainedTo(target: FakeMailbox) {
        retained?.let { (sentAt, payload) -> target.inbound.tryEmit(MailboxLocationInbound(sentAt, payload)) }
    }

    private fun planned(retainSeconds: Long): List<RetainedClear> =
        listOf(RetainedClear(TOPIC, world.brokers + owed, maxOf(retainSeconds * 1_000, owedLeft), lenient = false))

    private fun retain(sentAtMillis: Long, payload: ByteArray, retainSeconds: Long) {
        world.brokers.filter { it !in world.down }.forEach { broker ->
            world.retained[broker] = sentAtMillis to payload
            owed += broker
        }
        owedLeft = maxOf(owedLeft, retainSeconds * 1_000)
    }

    companion object {
        /** The one location topic of these tests: 32 base32 characters, as a derived topic is. */
        val TOPIC = "a".repeat(32)
    }
}

/** One phone: an engine over fakes, on the test's scheduler. [job] ends it like a process death. */
/**
 * The test scheduler's time as a phone's clocks: the boot clock keeps counting through [slept] (deep sleep, which a
 * coroutine delay does not see), and the wall clock can be moved by [wallShift].
 */
@OptIn(ExperimentalCoroutinesApi::class)
internal class SleepyClock(private val scheduler: TestCoroutineScheduler) : NookClock {
    var slept = 0L
    var wallShift = 0L

    override fun nowEpochMillis(): Long = FakeClock.DEFAULT_START_MILLIS + scheduler.currentTime + slept + wallShift

    override fun monotonicNanos(): Long = scheduler.currentTime * NANOS_PER_MILLI

    override fun bootElapsedMillis(): Long = scheduler.currentTime + slept

    private companion object {
        const val NANOS_PER_MILLI = 1_000_000L
    }
}

internal class Phone(
    test: TestScope,
    seed: Long,
    val rows: MemoryRows = MemoryRows(),
    val ledger: MemoryLedger = MemoryLedger(),
    world: BrokerWorld = BrokerWorld(),
) {
    val clock = SleepyClock(test.testScheduler)
    val source = FakeLocationSource()
    val battery = FakeBatterySource()
    val lines = RecordingLines()
    val logs = RecordingLogger()
    val presence = FakePresence()
    val unlocked = MutableStateFlow(true)
    val paired = MutableStateFlow<Boolean?>(true)
    val sharingPaused = MutableStateFlow(false)
    val transport = FakeTransport()
    val mailbox = FakeMailbox(world)
    val exits = FakeExits()

    /** The phone's own lock screen shows (Android 8 has no unlocked-device Keystore keys to enforce it). */
    @Volatile
    var deviceLocked = false
    val job = Job()
    private val scope = CoroutineScope(test.backgroundScope.coroutineContext + job)
    val settings = LocationSettings(rows, unlocked, sharingPaused, scope)
    val engine = LocationEngine(
        transport = transport,
        source = source,
        battery = battery,
        rows = rows,
        ledger = ledger,
        exits = exits,
        lines = lines,
        settings = settings,
        presence = presence,
        clock = clock,
        random = SeededRandomSource(seed),
        scope = scope,
        logger = logs,
        unlocked = unlocked,
        paired = paired,
        mailbox = mailbox,
        deviceLocked = { deviceLocked },
    ).also { it.start() }

    val state: LocationState get() = engine.state.value

    /** A platform fix at [point], taken now. */
    fun fix(point: GeoPoint, accuracy: Int = 8, speed: Float? = null) {
        source.emit(SourceEvent.Fix(LocationFix(point, accuracy, clock.bootElapsedMillis(), speed)))
    }

    fun updatesSent(): List<LocationMessage.Update> = transport.sent.filterIsInstance<LocationMessage.Update>()

    fun stopsSent(): List<LocationMessage.Stop> = transport.sent.filterIsInstance<LocationMessage.Stop>()
}

/** Connects [a] and [b] in session [epoch]; each announces [aFeatures] / [bFeatures]. */
internal fun connect(
    a: Phone,
    b: Phone,
    epoch: Int = 1,
    aFeatures: Long = ProtocolFeatures.LOCATION,
    bFeatures: Long = ProtocolFeatures.LOCATION,
) {
    a.transport.peer = b.transport
    b.transport.peer = a.transport
    a.transport.link.value = ChatLink(epoch, offerer = true, partnerMinor = 0, call = false)
    b.transport.link.value = ChatLink(epoch, offerer = false, partnerMinor = 0, call = false)
    a.transport.partnerFeatures.value = PartnerFeatures(epoch, bFeatures)
    b.transport.partnerFeatures.value = PartnerFeatures(epoch, aFeatures)
}

internal fun disconnect(vararg phones: Phone) {
    phones.forEach {
        it.transport.link.value = null
        it.transport.partnerFeatures.value = null
    }
}

/** Paris, Notre-Dame: a fixed test point. */
internal val PARIS: GeoPoint = GeoPoint.of(48.852_968, 2.349_902)
