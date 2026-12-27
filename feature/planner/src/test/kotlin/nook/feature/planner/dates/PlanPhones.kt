package nook.feature.planner.dates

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
import nook.feature.planner.story.StoryCodec
import nook.feature.planner.story.StoryCollections
import nook.feature.planner.story.StoryStore
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

/** One phone with the date and story types registered: its store, engine, dates and story. */
class PlanPhone(val rank: Int, test: TestScope, seed: Long) {
    val store = MemorySharedStore()
    val engine = SharedEngine(
        store,
        SharedTypes(listOf(DateCollections.type, StoryCollections.type)),
        SeededRandomSource(seed),
        SchedulerClock(test.testScheduler),
        test.backgroundScope,
    ).also { it.start() }
    val dates = DateStore(engine)
    val story = StoryStore(engine)

    suspend fun listing(): DateListing = dates.listing.first()

    /**
     * What this phone shows of dates, phone-neutrally: each date's identifier and bytes, and the proposal its status
     * names (a status is relative to the phone, so "partner proposed" here is "proposed" there).
     */
    suspend fun shownDates(): String = listing().entries.sortedBy { it.id.text }.joinToString("\n") { entry ->
        val proposed = when (val status = entry.status) {
            is DateStatus.PartnerProposed -> status.startMillis
            is DateStatus.Proposed -> status.startMillis
            else -> null
        }
        "${entry.id.text} ${DateCodec.encode(entry.date).hex()} $proposed ${entry.date.confirmed}"
    }

    suspend fun shownStory(): String = story.listing.first().entries.joinToString("\n") {
        "${it.id.text} ${StoryCodec.encode(it.value).hex()}"
    }
}

fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }

/**
 * The chat ratchet between two phones as shared sync sees it, with optional faults inside a session: an operations
 * message [connect]ed with `duplicate` delivered again later, or `reorder`ed after the next one. The real ratchet does
 * neither; the engine must still never diverge, and a clean session must converge.
 */
class PlanWire(private val a: PlanPhone, private val b: PlanPhone, private val random: Random = Random(0)) {
    private var epochs = 0
    private var live: Session? = null
    val aborts = mutableListOf<Boolean>()

    /** Every payload delivered, in order (bounded), so a test can inspect exactly what left a phone. */
    val delivered = ArrayList<ByteArray>()

    private inner class Session(val epoch: Int, val duplicate: Int, val reorder: Int) {
        var closed = false
        val ends = listOf(End(this, a, b), End(this, b, a))
    }

    private inner class End(
        private val session: Session,
        private val from: PlanPhone,
        private val to: PlanPhone,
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
            if (delivered.size < MAX_RECORDED) delivered += payload.copyOf()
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
        const val MAX_RECORDED = 4_096
    }
}

/** Lets the engines' actors run: a minute of virtual time covers retries and pacing. */
@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.settlePlans() {
    advanceTimeBy(60.seconds)
    runCurrent()
}
