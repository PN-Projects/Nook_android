package nook.feature.planner.doodle

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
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

/** One phone with the doodle board type registered: its store, engine and boards. */
class DoodlePhone(val rank: Int, test: TestScope, seed: Long, limits: DoodleLimits = DoodleLimits()) {
    val store = MemorySharedStore()
    val engine = SharedEngine(
        store,
        SharedTypes(listOf(DoodleCollections.boardType)),
        SeededRandomSource(seed),
        SchedulerClock(test.testScheduler),
        test.backgroundScope,
    ).also { it.start() }
    val doodles = DoodleStore(engine, limits)

    suspend fun board(place: Int): BoardSnapshot = doodles.board(place).first()

    suspend fun places(): List<Int> = doodles.boards.first()

    /** Draws [stroke] on [place] and returns its identifier; fails the test on a refusal. */
    suspend fun draw(place: Int, stroke: Stroke): nook.core.protocol.chat.MessageId {
        val id = doodles.newStrokeId()
        val result = doodles.addStroke(place, id, stroke)
        check(result is Outcome.Success) { "refused: $result" }
        return id
    }

    /**
     * What this phone shows on [place], as text: each stroke's identifier and content in drawing order. Authorship is
     * left out (each phone sees the other's strokes as the partner's); two converged phones print the same.
     */
    suspend fun shown(place: Int): String = board(place).strokes.joinToString("\n") { stroke ->
        val points = (0 until stroke.stroke.size).joinToString(" ") { "${stroke.stroke.x(it)},${stroke.stroke.y(it)}" }
        "${stroke.id.text} ${stroke.stroke.ink} ${stroke.stroke.width} $points"
    }
}

/**
 * The chat ratchet between two phones as shared sync sees it, with optional faults inside a session: an operations
 * message [connect]ed with `duplicate` is delivered again later, with `reorder` held back and delivered after the
 * next one. The real ratchet never does either; the engine must still never diverge.
 */
class DoodleWire(private val a: DoodlePhone, private val b: DoodlePhone, private val random: Random = Random(0)) {
    private var epochs = 0
    private var live: Session? = null
    val aborts = mutableListOf<Boolean>()

    private inner class Session(val epoch: Int, val duplicate: Int, val reorder: Int) {
        var closed = false
        val ends = listOf(End(this, a, b), End(this, b, a))
    }

    private inner class End(
        private val session: Session,
        private val from: DoodlePhone,
        private val to: DoodlePhone,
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
            if (sent.isNotEmpty() && roll(session.duplicate)) deliver(sent[random.nextInt(sent.size)])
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

    private companion object {
        const val MAX_KEPT = 64
    }
}
