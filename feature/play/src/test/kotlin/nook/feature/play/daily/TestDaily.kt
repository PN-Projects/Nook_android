package nook.feature.play.daily

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.shared.LinkSend
import nook.core.shared.SharedEngine
import nook.core.shared.SharedLink
import nook.core.shared.SharedTypes
import nook.core.testing.MemorySharedStore
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import java.io.File
import java.time.ZoneId
import kotlin.time.Duration.Companion.seconds

/** The shipped deck file, read from core:assets (the same bytes the app bundles). */
object ShippedDeck {
    val file: File by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        File(requireNotNull(dir) { "repository root" }, "core/assets/src/main/assets/${DailyDeck.ASSET}")
    }

    val text: String by lazy { file.readText(Charsets.UTF_8) }

    val deck: DailyDeck by lazy { requireNotNull(DailyDeck.from(text)) }
}

/** A clock for the daily layer alone, so a test can move days without driving the engine's timers. */
class DayClock(var millis: Long) : NookClock {
    override fun nowEpochMillis(): Long = millis

    override fun monotonicNanos(): Long = 0L

    override fun bootElapsedMillis(): Long = 0L
}

/** Records in memory, with the same codec round trip as the real row, so codec bugs show up here too. */
class MemoryDailyStore : DailyLocalStore {
    var row: String? = null

    val records: List<DailyRecord> get() = DailyRecordCodec.decode(row)

    override suspend fun load(): Outcome<List<DailyRecord>> = Outcome.Success(records)

    override suspend fun save(records: List<DailyRecord>): Outcome<Unit> {
        row = DailyRecordCodec.encode(records)
        return Outcome.Unit
    }
}

/** One phone: its shared store and engine, its records and its daily question layer. */
class PlayPhone(val rank: Int, test: TestScope, seed: Long, startMillis: Long, zone: ZoneId) {
    val store = MemorySharedStore()
    val engine = SharedEngine(
        store,
        SharedTypes(listOf(DailyCollection.sharedType)),
        SeededRandomSource(seed),
        SchedulerClock(test.testScheduler, startMillis),
        test.backgroundScope,
    ).also { it.start() }
    val local = MemoryDailyStore()
    val clock = DayClock(startMillis)
    var zoneId: ZoneId = zone

    /** Whether content may be shown (false: behind the lock, ADR-084). */
    val shown = MutableStateFlow(true)
    val daily = DailyQuestions(
        engine = engine,
        local = local,
        seeds = { PAIR_SEED },
        decks = { ShippedDeck.deck },
        date = PhoneDate(clock) { zoneId },
        random = SeededRandomSource(seed + NONCE_SEED_OFFSET),
        contentShown = shown,
        scope = test.backgroundScope,
    )

    fun today(): Int = requireNotNull(DailyCalendar.today(clock.millis, zoneId))

    fun board(): DailyBoard = requireNotNull(daily.board.value)

    fun view(day: Int): DayView = requireNotNull(board().day(day)).view

    /** This phone's own answer register for [day]. */
    fun ownItem(day: Int): MessageId = local.records.single { it.day == day }.item

    companion object {
        val PAIR_SEED = ByteArray(32) { (it * 7).toByte() }
        private const val NONCE_SEED_OFFSET = 1_000L
    }
}

/** The chat ratchet between two phones as shared sync sees it, recording every payload either phone sent. */
class PlayWire(private val a: PlayPhone, private val b: PlayPhone) {
    private var epochs = 0
    private var live: Session? = null
    val sent = mutableListOf<ByteArray>()
    val aborts = mutableListOf<Boolean>()

    private inner class Session(val epoch: Int) {
        var closed = false
        val ends = listOf(End(this, a, b), End(this, b, a))
    }

    private inner class End(private val session: Session, private val from: PlayPhone, private val to: PlayPhone) :
        SharedLink {
        override val epoch: Int get() = session.epoch
        override val rank: Int get() = from.rank

        override suspend fun send(payload: ByteArray): LinkSend {
            if (session.closed) return LinkSend.Closed
            sent += payload.copyOf()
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

/** True when [needle] occurs anywhere in this array. O(n m), fine for test payloads. */
fun ByteArray.contains(needle: ByteArray): Boolean {
    if (needle.isEmpty()) return true
    for (i in 0..size - needle.size) {
        var match = true
        for (j in needle.indices) {
            if (this[i + j] != needle[j]) {
                match = false
                break
            }
        }
        if (match) return true
    }
    return false
}
