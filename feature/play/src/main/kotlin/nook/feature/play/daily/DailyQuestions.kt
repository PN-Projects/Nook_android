package nook.feature.play.daily

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.warn
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.games.Card
import nook.core.games.CommitReveal
import nook.core.shared.CollectionItem
import nook.core.shared.SharedEngine
import java.time.ZoneId

/** Where the pairing's seed comes from (both identity public keys, [nook.core.games.PairSeed]); null when unpaired. */
fun interface PairingSeedSource {
    suspend fun seed(): ByteArray?
}

/** The bundled deck; null when it cannot be read or does not validate (fail closed: no question is shown). */
fun interface DeckSource {
    suspend fun deck(): DailyDeck?
}

/** This phone's current time zone, read at every evaluation. */
fun interface CurrentZone {
    fun zone(): ZoneId
}

/** This phone's date ([DailyCalendar.today]) from its wall clock and current zone, both read at every call. */
class PhoneDate(private val clock: NookClock, private val zone: CurrentZone) {
    fun today(): Int? = DailyCalendar.today(clock.nowEpochMillis(), zone.zone())
}

/** One day ready for the screen: the view and the question cards resolved from the deck. */
class DailyDay(val view: DayView, val question: Card?, val partnerQuestion: Card?) {
    override fun toString(): String = "DailyDay(redacted)"
}

/** Everything the card shows: [today], the answerable days, and the history (most recent first, bounded). */
data class DailyBoard(val today: Int, val days: List<DailyDay>) {
    fun day(day: Int): DailyDay? = days.firstOrNull { it.view.day == day }

    override fun toString(): String = "DailyBoard($today, ${days.size})"
}

/**
 * The daily question (COUPLE_FEATURES.md E1, FR-LD-11, ADR-095) over the shared collections engine (CLAUDE.md
 * rule 12): each answer is one register in collection [DailyCollection.TYPE], whose operations ride the chat ratchet
 * (rule 19). This class writes the commitment when the person answers, pins the partner's commitment, reveals once
 * both have committed ([DailyLedger]), prunes old days and publishes [board].
 *
 * It runs only while content may be shown (the app is unlocked): it evaluates whenever the collection changes and once
 * a minute (so a new day appears), and never transmits anything the person did not answer. All local writes are
 * serialized and bounded by [TIMEOUT_MILLIS].
 *
 * Cost per evaluation: one bounded read of at most [MAX_READ] items, one settings read, O(n log n) planning (see
 * [DailyLedger]), and writes only when something changed.
 */
class DailyQuestions(
    private val engine: SharedEngine,
    private val local: DailyLocalStore,
    private val seeds: PairingSeedSource,
    private val decks: DeckSource,
    private val date: PhoneDate,
    private val random: SecureRandomSource,
    private val contentShown: StateFlow<Boolean>,
    private val scope: CoroutineScope,
    private val logger: NookLogger? = null,
) {
    private val lock = Mutex()
    private val boardState = MutableStateFlow<DailyBoard?>(null)

    /** The current board; null while locked, unpaired, or before the first evaluation. */
    val board: StateFlow<DailyBoard?> = boardState.asStateFlow()

    /** Starts evaluating while content may be shown. Idempotent per instance only by construction: call once. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun start() {
        scope.launch {
            contentShown.flatMapLatest { shown ->
                if (shown) {
                    combine(engine.items(DailyCollection.id, MAX_READ), minutes()) { _, _ -> true }
                } else {
                    flowOf(false)
                }
            }.collectLatest { shown ->
                when {
                    shown -> refresh()
                    else -> boardState.value = null
                }
            }
        }
    }

    /** Evaluates once now: pins, reveals, prunes and republishes [board]. */
    suspend fun refresh(): Outcome<Unit> = bounded { lock.withLock { evaluate() } }

    /**
     * Commits [text] as the answer for [day] (today or yesterday on this phone). Only the commitment is written; the
     * answer and its nonce stay in this phone's encrypted records until the partner has committed too.
     * PROTOCOL_INVALID_FIELD for an invalid answer or a day that is not open, STORAGE_CONSTRAINT_VIOLATION when the day
     * is already answered, STORAGE_NOT_FOUND without a deck, PEER_NO_PARTNER without a pairing, STORAGE_IO on timeout.
     */
    suspend fun answer(day: Int, text: String): Outcome<Unit> = bounded {
        lock.withLock {
            val written = commit(day, text)
            // The answer stands once committed; a failed follow-up evaluation is retried by the next one.
            if (written is Outcome.Success) evaluate()
            written
        }
    }

    /** Marks [day] as revealed on this phone (the person tapped "tap to reveal"). Local only. */
    suspend fun open(day: Int): Outcome<Unit> = bounded {
        lock.withLock {
            when (val loaded = local.load()) {
                is Outcome.Failure -> loaded
                is Outcome.Success -> {
                    val records = loaded.value
                    if (records.none { it.day == day && !it.opened }) {
                        evaluate()
                    } else {
                        val saved = local.save(records.map { if (it.day == day) it.open() else it })
                        if (saved is Outcome.Failure) saved else evaluate()
                    }
                }
            }
        }
    }

    private suspend fun commit(day: Int, text: String): Outcome<Unit> {
        val answer = (DailyAnswer.check(text) as? AnswerCheck.Valid)?.text
        val today = date.today()
        if (answer == null || today == null || !DailyCalendar.answerable(day, today)) {
            return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        }
        val deck = decks.deck() ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
        val seed = seeds.seed() ?: return failure(ErrorCode.PEER_NO_PARTNER)
        return when (val loaded = local.load()) {
            is Outcome.Failure -> loaded
            is Outcome.Success -> commit(day, answer, deck.questionFor(seed, day).id, loaded.value)
        }
    }

    private suspend fun commit(day: Int, answer: String, question: Int, records: List<DailyRecord>): Outcome<Unit> {
        val items = readItems()
        if (records.any { it.day == day } || items.any { !it.byPartner && it.value.day == day }) {
            return failure(ErrorCode.STORAGE_CONSTRAINT_VIOLATION)
        }
        val id = engine.newItemId()
        val base = DailyRecord(day, question, id, CommitReveal.nonce(random), answer)
        val partner = DailyLedger.partnerFor(day, items, records.mapTo(HashSet()) { it.item })
        val record = partner?.let { base.pin(it.id, it.value.commitment) } ?: base
        val value = DailyCodec.encode(DailyValue.Commit(day, record.question, DailyLedger.commitmentOf(record)))
        // The opening is kept before the commitment leaves, so a commitment is never stranded without it. From here the
        // answer stands: if the write fails (or times out and may still commit), the next evaluation writes the
        // commitment again under the same identifier (DailyLedger: a missing own register), so it lands exactly once.
        local.save(records + record).let { if (it is Outcome.Failure) return it }
        val written = engine.change(DailyCollection.id) {
            add(id, DailyCollection.ITEM_ANSWER)
            setValue(id, value)
        }
        if (written is Outcome.Failure) logger?.warn(TAG, WRITE_FAILED, written.error)
        return Outcome.Unit
    }

    private suspend fun evaluate(): Outcome<Unit> {
        val today = date.today()
        val deck = decks.deck()
        val seed = seeds.seed()
        if (today == null || deck == null || seed == null) {
            boardState.value = null
            return Outcome.Unit
        }
        val records = when (val loaded = local.load()) {
            is Outcome.Failure -> return loaded
            is Outcome.Success -> loaded.value
        }
        val plan = DailyLedger.plan(readItems(), records, today) { deck.questionFor(seed, it).id }
        // Pins are kept before any reveal goes out (DailyLedger rule 2).
        if (plan.recordsChanged) local.save(plan.records).let { if (it is Outcome.Failure) return it }
        val outcome = if (plan.writes.isEmpty() && plan.removals.isEmpty()) {
            Outcome.Unit
        } else {
            engine.change(DailyCollection.id) {
                plan.writes.forEach { write ->
                    if (write.add) add(write.item, DailyCollection.ITEM_ANSWER)
                    setValue(write.item, DailyCodec.encode(write.value))
                }
                plan.removals.forEach { remove(it) }
            }
        }
        if (outcome is Outcome.Failure) logger?.warn(TAG, WRITE_FAILED, outcome.error)
        boardState.value = DailyBoard(today, plan.days.take(MAX_DAYS).map { resolve(it, deck) })
        return outcome
    }

    private fun resolve(view: DayView, deck: DailyDeck): DailyDay {
        val theirs = (view.theirs as? Theirs.Revealed)?.question?.takeIf { it != view.question }
        return DailyDay(view, deck[view.question], theirs?.let { deck[it] })
    }

    private suspend fun readItems(): List<DailyItem> =
        engine.items(DailyCollection.id, MAX_READ).first().mapNotNull(::decode)

    private fun decode(item: CollectionItem): DailyItem? {
        if (item.type != DailyCollection.ITEM_ANSWER) return null
        val value = item.value?.let(DailyCodec::decode) ?: return null
        return DailyItem(item.id, item.valueByPartner, value)
    }

    private fun minutes(): Flow<Unit> = flow {
        while (true) {
            emit(Unit)
            delay(TICK_MILLIS)
        }
    }

    private suspend fun bounded(block: suspend () -> Outcome<Unit>): Outcome<Unit> =
        withTimeoutOrNull(TIMEOUT_MILLIS) { block() } ?: failure(ErrorCode.STORAGE_IO)

    companion object {
        /** Items read: both partners' registers for the kept days, with room for duplicates and newer versions. */
        const val MAX_READ = 256

        /** Days the board carries (the kept history, today and a partner's dates ahead). */
        const val MAX_DAYS = DailyCalendar.KEEP_DAYS + 1 + DailyCalendar.AHEAD_DAYS

        /** A write or evaluation waits at most this long for the lock and storage. */
        const val TIMEOUT_MILLIS = 10_000L

        /** "Today" is re-read at least this often, so the question changes at midnight. */
        const val TICK_MILLIS = 60_000L

        private val TAG = LogTag.of("Daily")
        private val WRITE_FAILED = LogEvent.of("daily.writeFailed")
    }
}
