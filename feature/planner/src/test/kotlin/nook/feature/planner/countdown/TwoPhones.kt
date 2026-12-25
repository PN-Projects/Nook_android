package nook.feature.planner.countdown

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import nook.core.shared.LinkSend
import nook.core.shared.SharedEngine
import nook.core.shared.SharedLink
import nook.core.shared.SharedTypes
import nook.core.testing.MemorySharedStore
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import kotlin.time.Duration.Companion.seconds

/** One phone with the planner's registered types: its store, its engine and its countdowns. */
class PlannerPhone(val rank: Int, test: TestScope, seed: Long) {
    val store = MemorySharedStore()
    val engine = SharedEngine(
        store,
        SharedTypes(listOf(PlannerCollections.countdownType)),
        SeededRandomSource(seed),
        SchedulerClock(test.testScheduler),
        test.backgroundScope,
    ).also { it.start() }
    val countdowns = CountdownStore(engine)

    /** What this phone shows: (identifier, value bytes as hex) per countdown, in identifier order. */
    suspend fun snapshot(): List<Pair<String, String>> = countdowns.countdowns.first()
        .map { it.id.text to CountdownCodec.encode(it.value).joinToString("") { b -> "%02x".format(b) } }
        .sortedBy { it.first }
}

/**
 * The chat ratchet between two phones as shared sync sees it (the core:shared harness, reduced): ordered and reliable
 * within a session, gone when it ends. [aborts] records any session a phone ended.
 */
class PlannerWire(private val a: PlannerPhone, private val b: PlannerPhone) {
    private var epochs = 0
    private var live: Session? = null
    val aborts = mutableListOf<Boolean>()
    val connected: Boolean get() = live != null

    private inner class Session(val epoch: Int) {
        var closed = false
        val ends = listOf(End(this, a, b), End(this, b, a))
    }

    private inner class End(
        private val session: Session,
        private val from: PlannerPhone,
        private val to: PlannerPhone,
    ) : SharedLink {
        override val epoch: Int get() = session.epoch
        override val rank: Int get() = from.rank

        override suspend fun send(payload: ByteArray): LinkSend {
            if (session.closed) return LinkSend.Closed
            if (!to.engine.receive(session.epoch, payload)) aborts += false
            return LinkSend.Sent
        }

        override fun abort(security: Boolean) {
            aborts += security
            disconnect()
        }
    }

    fun connect() {
        disconnect()
        val session = Session(++epochs)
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
}

/** Lets the engines' actors run: a minute of virtual time covers retries and pacing. */
@OptIn(ExperimentalCoroutinesApi::class)
fun TestScope.settle() {
    advanceTimeBy(60.seconds)
    runCurrent()
}
