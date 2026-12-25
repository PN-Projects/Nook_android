package nook.feature.planner.lists

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import nook.core.common.result.Outcome
import nook.core.protocol.shared.SharedCodec
import nook.core.protocol.shared.SharedMessage
import nook.core.shared.LinkSend
import nook.core.shared.SharedEngine
import nook.core.shared.SharedLink
import nook.core.shared.SharedTypes
import nook.core.testing.MemorySharedStore
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

/** One phone with the lists type registered: its store, engine and lists. */
class ListPhone(val rank: Int, test: TestScope, seed: Long, limits: ListLimits = ListLimits()) {
    val store = MemorySharedStore()
    val engine = SharedEngine(
        store,
        SharedTypes(listOf(ListCollections.listType)),
        SeededRandomSource(seed),
        SchedulerClock(test.testScheduler),
        test.backgroundScope,
    ).also { it.start() }
    val lists = ListStore(engine, limits)

    suspend fun snapshot(): ListsSnapshot = lists.snapshot.first()

    /**
     * What this phone shows, as text: each list (identifier, name) and its items (identifier, text, checked) in
     * order. Two phones that converged print the same.
     */
    suspend fun shown(): String = snapshot().lists.joinToString("\n") { list ->
        "${list.id.text} ${list.name} [" + list.entries.joinToString(", ") {
            "${it.id.text}:${it.text}:${if (it.checked) "x" else "-"}"
        } + "] ${list.present}"
    }
}

/**
 * The chat ratchet between two phones as shared sync sees it, with optional faults inside a session: an operations
 * message [duplicate]d (delivered again later) or [reorder]ed (held back and delivered after the next one). The
 * real ratchet never does either; the engine must still never diverge, and a clean session must converge.
 */
class ListWire(private val a: ListPhone, private val b: ListPhone, private val random: Random = Random(0)) {
    private var epochs = 0
    private var live: Session? = null
    val aborts = mutableListOf<Boolean>()

    private inner class Session(val epoch: Int, val duplicate: Int, val reorder: Int) {
        var closed = false
        val ends = listOf(End(this, a, b), End(this, b, a))
    }

    private inner class End(
        private val session: Session,
        private val from: ListPhone,
        private val to: ListPhone,
    ) : SharedLink {
        override val epoch: Int get() = session.epoch
        override val rank: Int get() = from.rank
        private var held: ByteArray? = null
        private val sent = ArrayList<ByteArray>()

        override suspend fun send(payload: ByteArray): LinkSend {
            if (session.closed) return LinkSend.Closed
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
            if (ops && sent.size < MAX_KEPT) sent += payload
            if (sent.isNotEmpty() && roll(session.duplicate)) {
                deliver(sent[random.nextInt(sent.size)])
            }
            return LinkSend.Sent
        }

        /** True one time in [oneIn] on average; never when [oneIn] is 0. */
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

    /** [duplicate] and [reorder]: one message in that many on average (0: never). */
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

    private companion object {
        const val MAX_KEPT = 64
    }
}

/** Lets the engines' actors run: a minute of virtual time covers retries and pacing. */
@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.settle() {
    advanceTimeBy(60.seconds)
    runCurrent()
}
