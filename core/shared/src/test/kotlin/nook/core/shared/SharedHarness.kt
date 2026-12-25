package nook.core.shared

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.log.LogField
import nook.core.common.log.LogLevel
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.CollectionId
import nook.core.protocol.shared.SharedCodec
import nook.core.protocol.shared.SharedMessage
import nook.core.storage.db.SharedOpEntity
import nook.core.testing.MemorySharedStore
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

/** Collection types the tests register: a list (entries and headers), a register and a set. */
object TestTypes {
    const val LIST = 1
    const val REGISTER = 2
    const val SET = 3

    /** Owner-written, as Two Skies (ADR-103 amendment C): each phone writes only its own items. */
    const val OWNED = 4
    const val ENTRY = 1
    const val HEADER = 2
    val ALL = SharedTypes(
        listOf(
            SharedType(LIST, setOf(ENTRY, HEADER)),
            SharedType(REGISTER, setOf(ENTRY)),
            SharedType(SET, setOf(ENTRY)),
            SharedType(OWNED, setOf(ENTRY), ownerWritten = true),
        ),
    )
}

object StringCodec : ValueCodec<String> {
    override fun encode(value: String): ByteArray = value.toByteArray(Charsets.UTF_8)

    override fun decode(bytes: ByteArray): String? = String(bytes, Charsets.UTF_8)
}

/** One phone: its store (which survives restarts) and its engine. */
class Phone(
    val name: String,
    /** The session (offerer) rank this phone's links carry; a restore may change it for the source (ADR-103). */
    var rank: Int,
    private val test: TestScope,
    seed: Long,
    types: SharedTypes = TestTypes.ALL
) {
    val store = MemorySharedStore()

    /** The engine's debug log events (codes only), for failure messages. */
    val log = ArrayDeque<String>()
    val engine = SharedEngine(
        store,
        types,
        SeededRandomSource(seed),
        SchedulerClock(test.testScheduler),
        test.backgroundScope,
        object : NookLogger {
            override fun isEnabled(level: LogLevel) = true

            override fun log(level: LogLevel, tag: LogTag, event: LogEvent, fields: List<LogField>) {
                if (log.size == LOG) log.removeFirst()
                log += event.name + fields.joinToString(",", "(", ")")
            }
        },
    ).also { it.start() }

    /** Visible state of [collection]: (id, type, value, position) per present item, in list order. */
    fun state(collection: CollectionId): List<String> = store.visible(collection.text).map {
        "${it.item}/${it.type}/${it.value?.toString(Charsets.UTF_8)}/${it.position}"
    }
}

/**
 * The chat ratchet between two phones as shared sync sees it: ordered and reliable within a session, gone when the
 * session ends. [cutAfter] ends the session after that many messages (a partition in mid-sync); [busyEvery] makes
 * every n-th send report Busy (a full channel). Counts what each direction carried.
 */
class TestWire(private val a: Phone, private val b: Phone) {
    private var epochs = 0
    private var live: Session? = null
    val opsSent = intArrayOf(0, 0)
    val messagesSent = intArrayOf(0, 0)
    val aborts = mutableListOf<Boolean>()

    /** What crossed the wire, in order, for failure messages: direction, kind, and the batch or answer flag. */
    val trace = ArrayDeque<String>()

    inner class Session(val epoch: Int, val cutAfter: Int?, val busyEvery: Int?, val loseEvery: Int?) {
        var sent = 0
        var closed = false
        val ends = arrayOf(End(this, a, b, 0), End(this, b, a, 1))
    }

    inner class End(
        private val session: Session,
        private val from: Phone,
        private val to: Phone,
        private val direction: Int,
    ) : SharedLink {
        override val epoch: Int get() = session.epoch
        override val rank: Int get() = from.rank
        private var attempts = 0

        override suspend fun send(payload: ByteArray): LinkSend {
            if (session.closed) return LinkSend.Closed
            val busy = session.busyEvery
            if (busy != null && ++attempts % busy == 0) return LinkSend.Busy
            messagesSent[direction]++
            val lose = session.loseEvery
            if (lose != null && messagesSent[direction] % lose == 0) {
                // A frame the receiver's ratchet could not open: the chat layer asks its sync to start again.
                to.engine.resync(session.epoch)
                return LinkSend.Sent
            }
            (SharedCodec.decode(payload) as? Outcome.Success)?.value?.let { message ->
                if (message is SharedMessage.Ops) opsSent[direction] += message.ops.size
                if (trace.size == TRACE) trace.removeFirst()
                trace += "${from.name}:" + when (message) {
                    is SharedMessage.Summary -> "S${if (message.answer) "a" else ""}"
                    is SharedMessage.Ops -> "O${message.batch}"
                    is SharedMessage.Ack -> "A${message.batch}"
                }
            }
            if (!to.engine.receive(session.epoch, payload)) aborts += false
            session.sent++
            if (session.cutAfter != null && session.sent >= session.cutAfter) disconnect()
            return LinkSend.Sent
        }

        override fun abort(security: Boolean) {
            aborts += security
            disconnect()
        }
    }

    fun connect(cutAfter: Int? = null, busyEvery: Int? = null, loseEvery: Int? = null) {
        disconnect()
        val session = Session(++epochs, cutAfter, busyEvery, loseEvery)
        live = session
        a.engine.linkUp(session.ends[0])
        b.engine.linkUp(session.ends[1])
    }

    /** The chat layer asks [phone] to start its run again (a new ratchet session, a decrypt failure). */
    fun resync(phone: Phone) {
        live?.let { phone.engine.resync(it.epoch) }
    }

    private companion object {
        const val TRACE = 200
    }

    fun disconnect() {
        val session = live ?: return
        live = null
        session.closed = true
        a.engine.linkDown(session.epoch)
        b.engine.linkDown(session.epoch)
    }
}

/** Random edits of the kinds features make, over a few collections and a small pool of items. */
class Editor(private val random: Random, private val collections: List<CollectionId>) {
    private val ids = List(ITEMS) { index ->
        checkNotNull(
            MessageId.fromBytes(ByteArray(MessageId.SIZE) { if (it == MessageId.SIZE - 1) index.toByte() else 0 })
        )
    }

    suspend fun edit(phone: Phone) {
        val collection = collections[random.nextInt(collections.size)]
        val engine = phone.engine
        val id = ids[random.nextInt(ids.size)]
        val value = "${phone.name}${random.nextInt(VALUES)}"
        when (collection.type) {
            TestTypes.REGISTER -> SharedRegister(engine, collection, TestTypes.ENTRY, StringCodec).let {
                if (random.nextInt(4) == 0) it.clear() else it.set(value)
            }
            TestTypes.SET -> SharedSet(engine, collection, TestTypes.ENTRY, StringCodec).let {
                if (random.nextBoolean()) it.put(id, value) else it.remove(id)
            }
            else -> editList(phone, collection, id, value)
        }
    }

    private suspend fun editList(phone: Phone, collection: CollectionId, id: MessageId, value: String) {
        val engine = phone.engine
        val list = SharedList(engine, collection, TestTypes.ENTRY, StringCodec)
        val present = phone.store.visible(collection.text).mapNotNull { MessageId.parse(it.item) }
        fun pick(): MessageId? = if (present.isEmpty() || random.nextInt(3) == 0) null else present.random(random)
        when (random.nextInt(5)) {
            0, 1 -> neighbours(present).let { (after, before) -> list.insert(value, after, before) }
            2 -> pick()?.let { list.update(it, value) }
            3 -> pick()?.let { target -> neighbours(present - target).let { (a, b) -> list.move(target, a, b) } }
            else -> pick()?.let { list.remove(it) } ?: engine.change(collection) { remove(id) }
        }
    }

    /** Two adjacent present items (or a list end) to insert between. */
    private fun neighbours(present: List<MessageId>): Pair<MessageId?, MessageId?> {
        if (present.isEmpty()) return null to null
        val index = random.nextInt(present.size + 1)
        return present.getOrNull(index - 1) to present.getOrNull(index)
    }

    private companion object {
        const val ITEMS = 6
        const val VALUES = 1000
    }
}

/** Lets the engines' background actors run: a minute of virtual time covers retries and pacing. */
@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.settle() {
    advanceTimeBy(SETTLE)
    runCurrent()
}

private val SETTLE = 60.seconds
private const val LOG = 50

/**
 * A random linear extension of the causal order of two authors' operations: an operation comes after its author's
 * earlier ones and after every operation of the other author it had seen (counters up to its causal context; holes
 * left by compaction are skipped). Every phone applies operations in such an order.
 */
fun causalOrder(ops: List<SharedOpEntity>, random: Random): List<SharedOpEntity> {
    val queues = listOf(0, 1).map { author -> ArrayDeque(ops.filter { it.author == author }.sortedBy { it.counter }) }
    val out = ArrayList<SharedOpEntity>(ops.size)
    while (queues.any { it.isNotEmpty() }) {
        val ready = listOf(0, 1).filter { author ->
            val head = queues[author].firstOrNull() ?: return@filter false
            queues[1 - author].firstOrNull()?.let { it.counter > head.seen } ?: true
        }
        val author = ready.random(random)
        out += queues[author].removeFirst()
    }
    return out
}

fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

fun collection(type: Int, instance: Int = 0): CollectionId =
    CollectionId(type, ByteArray(CollectionId.INSTANCE_SIZE) { if (it == 0) instance.toByte() else 0 })
