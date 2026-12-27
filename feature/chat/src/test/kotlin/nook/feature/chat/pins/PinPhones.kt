package nook.feature.chat.pins

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.SharedCodec
import nook.core.protocol.shared.SharedMessage
import nook.core.shared.LinkSend
import nook.core.shared.SharedEngine
import nook.core.shared.SharedLink
import nook.core.shared.SharedType
import nook.core.shared.SharedTypes
import nook.core.storage.db.Direction
import nook.core.storage.db.MarkedMessage
import nook.core.storage.db.MessageKind
import nook.core.storage.db.StarredRow
import nook.core.testing.MemorySharedStore
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

/** A message as the pins and stars see it, for tests. */
@Suppress("LongParameterList") // One argument per flag the rules read.
fun marked(
    id: String,
    body: String? = "hello",
    kind: MessageKind = MessageKind.Text,
    mine: Boolean = true,
    deleted: Boolean = false,
    protected: Boolean = false,
    viewOnce: Boolean = false,
    disappears: Boolean = false,
    archived: Boolean = false,
    createdAt: Long = 1_000,
    thisPairing: Boolean = true,
) = MarkedMessage(
    id = id,
    direction = if (mine) Direction.Outgoing else Direction.Incoming,
    kind = kind,
    body = body,
    createdAt = createdAt,
    deleted = deleted,
    captureProtected = protected,
    viewOnce = viewOnce,
    disappearAfterSeconds = if (disappears) 60 else null,
    archived = archived,
    thisPairing = thisPairing,
)

/** A fresh message identifier from [random]. */
fun messageId(random: Random, timeMillis: Long = 1_700_000_000_000): String =
    MessageId.of(timeMillis, random.nextBytes(10)).text

/** The message table and the star table in memory, with the database's rules for stars (cascade aside). */
class MemoryMarkStore : MarkStore {
    val messages = MutableStateFlow<Map<String, MarkedMessage>>(emptyMap())
    private val stars = MutableStateFlow<Map<String, Long>>(emptyMap())
    var locked = false

    fun put(message: MarkedMessage) {
        messages.value = messages.value + (message.id to message)
    }

    fun delete(id: String) {
        messages.value[id]?.let { put(it.copy(deleted = true, body = null)) }
    }

    fun remove(id: String) {
        messages.value = messages.value - id
        stars.value = stars.value - id
    }

    val starCount: Int get() = stars.value.size

    override suspend fun <T> stars(block: (StarTx) -> T): Outcome<T> {
        if (locked) return failure(ErrorCode.STORAGE_LOCKED)
        val working = stars.value.toMutableMap()
        val tx = object : StarTx {
            override fun message(id: String) = messages.value[id]

            override fun count() = working.size

            override fun starred(id: String) = id in working

            override fun insert(id: String, at: Long): Boolean {
                check(id in messages.value) { "foreign key" }
                return working.putIfAbsent(id, at) == null
            }

            override fun delete(ids: List<String>): Int = ids.count { working.remove(it) != null }
        }
        val result = block(tx)
        stars.value = working
        return Outcome.Success(result)
    }

    /** Runs after each read of [messages]: a test makes something happen between a check and a write. */
    var afterRead: () -> Unit = {}

    override suspend fun messages(ids: List<String>): Outcome<List<MarkedMessage>> =
        if (locked) {
            failure(ErrorCode.STORAGE_LOCKED)
        } else {
            Outcome.Success(ids.mapNotNull { messages.value[it] }).also { afterRead() }
        }

    override fun observe(ids: List<String>): Flow<List<MarkedMessage>> =
        messages.map { all -> ids.mapNotNull { all[it] } }

    override fun starredIds(limit: Int): Flow<List<String>> = stars.map { it.keys.take(limit) }

    override fun starred(limit: Int): Flow<List<StarredRow>> = stars.map { starred ->
        starred.mapNotNull { (id, at) ->
            messages.value[id]?.takeIf { !it.deleted && it.thisPairing }?.let { StarredRow(it, at) }
        }
            .sortedWith(compareByDescending<StarredRow> { it.message.createdAt }.thenByDescending { it.message.id })
            .take(limit)
    }

    override suspend fun newerThan(id: String, cap: Int): Outcome<Int?> = Outcome.Success(null)

    /** The disappearing sweep's record of pins still to go (as the setting `chat.pinsToForget`). */
    val forgetRecord = MutableStateFlow<String?>(null)

    override fun toForget(): Flow<List<String>> = forgetRecord.map { if (locked) emptyList() else PinForget.decode(it) }

    override suspend fun forgotten(ids: List<String>): Outcome<Unit> {
        if (locked) return failure(ErrorCode.STORAGE_LOCKED)
        forgetRecord.value = PinForget.drop(forgetRecord.value, ids)
        return Outcome.Success(Unit)
    }
}

/** A collection type both test phones register, standing in for every other feature's (it must keep syncing). */
val OTHER_TYPE = SharedType(0x0F01, setOf(1))

/**
 * One phone with pins: its shared store and engine, its messages and its pins. [withPins] false is an older build
 * that does not register type 0x0203.
 */
class PinPhone(val rank: Int, test: TestScope, seed: Long, withPins: Boolean = true) {
    val store = MemorySharedStore()
    val marks = MemoryMarkStore()
    private val clock = SchedulerClock(test.testScheduler)
    val engine = SharedEngine(
        store,
        SharedTypes(if (withPins) listOf(PinCollections.pinType, OTHER_TYPE) else listOf(OTHER_TYPE)),
        SeededRandomSource(seed),
        clock,
        test.backgroundScope,
    ).also { it.start() }
    val pins = PinStore(engine, marks, clock::nowEpochMillis)

    suspend fun listing(): PinListing = pins.listing.first()

    /** What this phone shows: each pin as (message, time, who), newest first. Two converged phones print the same. */
    suspend fun shown(): String = listing().shown.joinToString { pin ->
        "${pin.messageId}@${pin.pinnedAtMillis}:${if (pin.byPartner) "partner" else "me"}"
    }

    /** The pins as message identifiers only (who pinned differs by phone by construction). */
    suspend fun pinnedIds(): List<String> = listing().shown.map { it.messageId }
}

/**
 * The chat ratchet between two phones as shared sync sees it, with optional faults inside a session: an operations
 * message [duplicate]d or [reorder]ed. Every payload sent is kept in [sent], so tests can look inside it.
 */
class PinWire(private val a: PinPhone, private val b: PinPhone, private val random: Random = Random(0)) {
    private var epochs = 0
    private var live: Session? = null
    val aborts = mutableListOf<Boolean>()
    val sent = ArrayList<ByteArray>()

    private inner class Session(val epoch: Int, val duplicate: Int, val reorder: Int) {
        var closed = false
        val ends = listOf(End(this, a, b), End(this, b, a))
    }

    private inner class End(private val session: Session, private val from: PinPhone, private val to: PinPhone) :
        SharedLink {
        override val epoch: Int get() = session.epoch
        override val rank: Int get() = from.rank
        private var held: ByteArray? = null
        private val kept = ArrayList<ByteArray>()

        override suspend fun send(payload: ByteArray): LinkSend {
            if (session.closed) return LinkSend.Closed
            if (sent.size < MAX_RECORDED) sent += payload.copyOf()
            val ops = (SharedCodec.decode(payload) as? Outcome.Success)?.value is SharedMessage.Ops
            if (ops && held == null && roll(session.reorder)) {
                held = payload
                return LinkSend.Sent
            }
            deliver(payload)
            held?.let {
                held = null
                deliver(it)
            }
            if (ops && kept.size < MAX_KEPT) kept += payload
            if (kept.isNotEmpty() && roll(session.duplicate)) deliver(kept[random.nextInt(kept.size)])
            return LinkSend.Sent
        }

        private fun roll(oneIn: Int): Boolean = oneIn > 0 && random.nextInt(oneIn) == 0

        private fun deliver(payload: ByteArray) {
            if (session.closed) return
            if (!to.engine.receive(session.epoch, payload)) aborts += false
        }

        override fun abort(security: Boolean) {
            aborts += security
            disconnect()
        }
    }

    fun connect(duplicate: Int = 0, reorder: Int = 0) {
        disconnect()
        val session = Session(++epochs, duplicate, reorder)
        live = session
        a.engine.linkUp(session.ends[0])
        b.engine.linkUp(session.ends[1])
    }

    fun disconnect() {
        val session = live ?: return
        live = null
        session.closed = true
        a.engine.linkDown(session.epoch)
        b.engine.linkDown(session.epoch)
    }

    /** Every operation sent, decoded. */
    fun ops(): List<SharedMessage.Ops> = sent.mapNotNull { (SharedCodec.decode(it) as? Outcome.Success)?.value }
        .filterIsInstance<SharedMessage.Ops>()

    private companion object {
        const val MAX_KEPT = 64
        const val MAX_RECORDED = 10_000
    }
}

/** Lets the engines' actors run: a minute of virtual time covers retries and pacing. */
@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.settle() {
    advanceTimeBy(60.seconds)
    runCurrent()
}
