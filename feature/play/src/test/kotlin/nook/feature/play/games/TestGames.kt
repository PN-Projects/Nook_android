package nook.feature.play.games

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import nook.core.common.result.Outcome
import nook.core.games.KnowMe
import nook.core.games.OptionDeck
import nook.core.games.RatherDeck
import nook.core.games.Wavelength
import nook.core.protocol.chat.MessageId
import nook.core.shared.LinkSend
import nook.core.shared.SharedEngine
import nook.core.shared.SharedLink
import nook.core.shared.SharedTypes
import nook.core.testing.MemorySharedStore
import nook.core.testing.SchedulerClock
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertTrue
import java.io.File
import kotlin.time.Duration.Companion.seconds

/** The shipped deck file, read from core:assets (the same bytes the app bundles). */
object ShippedRather {
    val deck: RatherDeck by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        val file = File(requireNotNull(dir) { "repository root" }, "core/assets/src/main/assets/${RatherDeck.ASSET}")
        requireNotNull(RatherDeck.from(file.readText(Charsets.UTF_8)))
    }
}

/** The shipped ADR-120 decks, read from core:assets. */
object ShippedOptions {
    private fun read(asset: String): OptionDeck {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        val file = File(requireNotNull(dir) { "repository root" }, "core/assets/src/main/assets/$asset")
        return requireNotNull(OptionDeck.from(file.readText(Charsets.UTF_8)))
    }

    val knowMe: OptionDeck by lazy { read(OptionDeck.KNOW_ME) }
    val wavelength: OptionDeck by lazy { read(OptionDeck.WAVELENGTH) }

    fun of(kind: Int): OptionDeck? = when (kind) {
        KnowMe.kind -> knowMe
        Wavelength.kind -> wavelength
        else -> null
    }
}

/** Openings in memory, through the real row codec, so codec bugs show up here too. */
class MemoryOpeningStore : GameOpeningStore {
    var row: String? = null

    val openings: List<GameOpening> get() = GameOpeningCodec.decode(row)

    override suspend fun load(): Outcome<List<GameOpening>> = Outcome.Success(openings)

    override suspend fun save(openings: List<GameOpening>): Outcome<Unit> {
        row = GameOpeningCodec.encode(openings)
        return Outcome.Unit
    }
}

/** One phone: its shared store and engine, its openings and its games layer. */
class GamePhone(
    val rank: Int,
    test: TestScope,
    seed: Long,
    optionDecks: OptionDeckSource = OptionDeckSource { ShippedOptions.of(it) },
) {
    val store = MemorySharedStore()
    val engine = SharedEngine(
        store,
        SharedTypes(listOf(GameCollection.sharedType)),
        SeededRandomSource(seed),
        SchedulerClock(test.testScheduler, START_MILLIS),
        test.backgroundScope,
    ).also { it.start() }
    val openings = MemoryOpeningStore()
    val shown = MutableStateFlow(true)
    val games = Games(
        engine = engine,
        openings = openings,
        decks = { ShippedRather.deck },
        random = SeededRandomSource(seed + NONCE_SEED_OFFSET),
        contentShown = shown,
        scope = test.backgroundScope,
        optionDecks = optionDecks,
    )

    fun board(): GameBoard = requireNotNull(games.board.value)

    fun view(id: MessageId): GameView = requireNotNull(board().game(id))

    /** Every value this phone holds in the games collection, decoded as moves. */
    fun moves(): List<GameMoveValue> =
        store.allOps(GameCollection.id.text).mapNotNull { op -> op.value?.let(GameCodec::decodeMove) }

    companion object {
        const val START_MILLIS = 1_800_000_000_000L
        private const val NONCE_SEED_OFFSET = 1_000L
    }
}

/** The chat ratchet between two phones as shared sync sees it, recording every payload either phone sent. */
class GameWire(private val a: GamePhone, private val b: GamePhone) {
    private var epochs = 0
    private var live: Session? = null
    val sent = mutableListOf<ByteArray>()

    private inner class Session(val epoch: Int) {
        var closed = false
        val ends = listOf(End(this, a, b), End(this, b, a))
    }

    private inner class End(private val session: Session, private val from: GamePhone, private val to: GamePhone) :
        SharedLink {
        override val epoch: Int get() = session.epoch
        override val rank: Int get() = from.rank

        override suspend fun send(payload: ByteArray): LinkSend {
            if (session.closed) return LinkSend.Closed
            sent += payload.copyOf()
            to.engine.receive(session.epoch, payload)
            return LinkSend.Sent
        }

        override fun abort(security: Boolean) = disconnect()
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

/** Syncs and evaluates both phones a few times, so reveals and removals made by one reach the other. */
suspend fun TestScope.exchange(a: GamePhone, b: GamePhone, rounds: Int = 4) {
    repeat(rounds) {
        settle()
        assertTrue(a.games.refresh().isSuccess)
        assertTrue(b.games.refresh().isSuccess)
    }
    settle()
}

/** The value of a success, failing the test otherwise. */
fun <T> Outcome<T>.value(): T = (this as Outcome.Success).value

/** True when [needle] occurs anywhere in this array. O(n m), fine for test payloads. */
fun ByteArray.contains(needle: ByteArray): Boolean {
    if (needle.isEmpty()) return true
    for (i in 0..size - needle.size) {
        if (needle.indices.all { this[i + it] == needle[it] }) return true
    }
    return false
}
