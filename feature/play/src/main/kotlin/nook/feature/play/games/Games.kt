package nook.feature.play.games

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.log.LogTag
import nook.core.common.log.NookLogger
import nook.core.common.log.warn
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.games.CommitReveal
import nook.core.games.GameMove
import nook.core.games.GameRegistry
import nook.core.games.RatherDeck
import nook.core.games.RatherState
import nook.core.games.Step
import nook.core.games.TicTacToe
import nook.core.games.WouldYouRather
import nook.core.protocol.chat.MessageId
import nook.core.shared.CollectionItem
import nook.core.shared.SharedEngine

/**
 * Everything the Play page shows: the games (newest first), whether a new one may start, the card deck, and this
 * phone's own picks not yet revealed ([openings], local only: shown to this person alone).
 */
class GameBoard(val table: GameTable, val deck: RatherDeck?, private val openings: List<GameOpening> = emptyList()) {
    val games: List<GameView> get() = table.visible

    /** This person's own pick in the current round of [view], before it is revealed; null when none. */
    fun pendingPick(view: GameView): Int? {
        val state = view.replayed.state as? RatherState ?: return null
        return openings.lastOrNull { it.game == view.id && it.round == state.round }?.pick
    }

    val canStart: Boolean get() = !table.truncated && table.active < GameTables.MAX_ACTIVE &&
        table.games.size < GameTables.MAX_GAMES

    fun game(id: MessageId): GameView? = table.game(id)?.takeIf { !it.superseded }

    override fun toString(): String = "GameBoard(${table.games.size})"
}

/**
 * The games (FUN_ACTIVITIES.md, FR-FUN-1, FR-FUN-4, FR-FUN-5, ADR-099) over the shared collections engine (CLAUDE.md
 * rule 12): headers and moves are items of collection [GameCollection.TYPE], whose operations ride the chat ratchet
 * (rule 19). Both phones derive every game's state by replaying its log ([GameTables], core:games `GameReplay`).
 *
 * It writes only what the person does (a new game, a move, a pick, leaving a game) plus, on its own: the reveal of a
 * pick once both partners have committed, and removals ([GameTable.removals]). Nothing is written before the person
 * starts or joins a game. It runs only while content may be shown (ADR-084), checks that before and after every
 * evaluation, and bounds every operation by [TIMEOUT_MILLIS]; writes are serialized.
 *
 * Cost per evaluation: one bounded read of at most [GameTables.MAX_READ] items, one replay per game, one settings read,
 * and writes only when something is due.
 */
class Games(
    private val engine: SharedEngine,
    private val openings: GameOpeningStore,
    private val decks: RatherDeckSource,
    private val random: SecureRandomSource,
    private val contentShown: StateFlow<Boolean>,
    private val scope: CoroutineScope,
    private val registry: GameRegistry = GameRegistry.standard,
    private val logger: NookLogger? = null,
) {
    private val lock = Mutex()
    private val boardState = MutableStateFlow<GameBoard?>(null)

    /** The current board; null while locked or before the first evaluation. */
    val board: StateFlow<GameBoard?> = boardState.asStateFlow()

    /** Evaluates whenever the collection changes while content may be shown. Call once. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun start() {
        scope.launch {
            contentShown.flatMapLatest { shown ->
                if (shown) engine.items(GameCollection.id, GameTables.MAX_READ).map { true } else flowOf(false)
            }.collectLatest { shown ->
                when {
                    shown -> refresh()
                    else -> boardState.value = null
                }
            }
        }
    }

    /** Evaluates once now: reveals due picks, removes what is due, republishes [board]. */
    suspend fun refresh(): Outcome<Unit> = bounded { lock.withLock { evaluate() } }

    /**
     * Starts a game of [kind] that this person begins. PLATFORM_RESOURCE_EXHAUSTED at [GameTables.MAX_ACTIVE]
     * unfinished games, PROTOCOL_UNKNOWN_TYPE for a kind this build lacks, STORAGE_NOT_FOUND without the deck.
     */
    suspend fun begin(kind: Int): Outcome<MessageId> = bounded { lock.withLock { create(kind, null) } }

    /**
     * A rematch of the finished [game]: the person who did not move first last time moves first. If a rematch
     * already exists (the partner pressed first) it is returned instead, so a rematch is never started twice.
     */
    suspend fun rematch(game: MessageId): Outcome<MessageId> = bounded { lock.withLock { create(null, game) } }

    /** Places this person's mark in [cell] (0 to 8) of the tic-tac-toe [game]. PROTOCOL_INVALID_FIELD when illegal. */
    suspend fun place(game: MessageId, cell: Int): Outcome<Unit> = bounded {
        lock.withLock {
            val view = readView(game) ?: return@withLock failure(ErrorCode.STORAGE_NOT_FOUND)
            if (view.kind != TicTacToe.kind || cell !in 0 until CELLS) {
                return@withLock failure(ErrorCode.PROTOCOL_INVALID_FIELD)
            }
            val payload = TicTacToe.move(cell)
            val count = view.replayed.count
            val legal = view.module.reduce(view.replayed.state, GameMove(view.me, count, count, payload))
            if (legal !is Step.Applied) return@withLock failure(ErrorCode.PROTOCOL_INVALID_FIELD)
            writeMove(view, payload).also { if (it is Outcome.Success) evaluate() }
        }
    }

    /**
     * Commits this person's [option] (0 or 1) for the current round of the "Would you rather" [game]. Only the
     * commitment is written; the opening is kept on this phone first and revealed once the partner has committed.
     * STORAGE_CONSTRAINT_VIOLATION when this round is already picked.
     */
    suspend fun pick(game: MessageId, option: Int): Outcome<Unit> = bounded {
        lock.withLock {
            val view = readView(game) ?: return@withLock failure(ErrorCode.STORAGE_NOT_FOUND)
            val state = view.replayed.state as? RatherState
            if (state == null || option !in 0..1 || state.finished) {
                return@withLock failure(ErrorCode.PROTOCOL_INVALID_FIELD)
            }
            val round = state.round
            if (state.committed(view.me) || view.myPayloads.any { it.isCommit(round) }) {
                return@withLock failure(ErrorCode.STORAGE_CONSTRAINT_VIOLATION)
            }
            commit(view, round, option)
        }
    }

    /** Ends [game] for both partners: its header, then its moves, are removed. */
    suspend fun leave(game: MessageId): Outcome<Unit> = bounded {
        lock.withLock {
            val view = readView(game) ?: return@withLock Outcome.Unit
            removeItems(listOf(view.id) + view.moveIds).also { if (it is Outcome.Success) evaluate() }
        }
    }

    private suspend fun commit(view: GameView, round: Int, option: Int): Outcome<Unit> {
        val loaded = when (val result = openings.load()) {
            is Outcome.Failure -> return result
            is Outcome.Success -> result.value
        }
        val nonce = CommitReveal.nonce(random)
        val context = WouldYouRather.context(view.setup.game, round, view.me)
        val commitment = CommitReveal.commitment(context, nonce, WouldYouRather.secret(option))
        // The opening is kept before the commitment leaves, so a commitment is never stranded without it.
        val others = loaded.filterNot { it.game == view.id && it.round == round }
        val kept = others + GameOpening(view.id, round, nonce, option)
        openings.save(kept).let { if (it is Outcome.Failure) return it }
        val written = writeMove(view, WouldYouRather.commitPayload(round, commitment))
        // Revealed at once when the partner had already committed.
        if (written is Outcome.Success) evaluate()
        return written
    }

    private suspend fun create(kind: Int?, rematchOf: MessageId?): Outcome<MessageId> {
        val table = read() ?: return failure(ErrorCode.STORAGE_LOCKED)
        val old = rematchOf?.let { table.game(it) ?: return failure(ErrorCode.STORAGE_NOT_FOUND) }
        if (old != null) {
            old.rematch?.let { return Outcome.Success(it) }
            if (!old.finished) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        }
        val module = registry[kind ?: checkNotNull(old).kind] ?: return failure(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
        if (!GameBoard(table, null).canStart) return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        val id = engine.newItemId()
        val params = when (module) {
            WouldYouRather -> {
                val deck = decks.deck() ?: return failure(ErrorCode.STORAGE_NOT_FOUND)
                WouldYouRather.params(deck.draw(id.bytes, minOf(WouldYouRather.ROUNDS, deck.size)))
            }
            else -> ByteArray(0)
        }
        // This person is slot 0 of the new game; in a rematch the other person (from the old game) begins.
        val first = if (old != null && old.setup.first == old.me) 1 else 0
        val value = GameCodec.encodeHeader(GameHeader(module.kind, first, rematchOf, params))
        val written = engine.change(GameCollection.id) {
            add(id, GameCollection.ITEM_HEADER)
            setValue(id, value)
        }
        return when (written) {
            is Outcome.Failure -> written
            is Outcome.Success -> {
                evaluate()
                Outcome.Success(id)
            }
        }
    }

    private suspend fun evaluate(): Outcome<Unit> {
        if (!contentShown.value) return locked()
        val table = read() ?: return locked()
        val loaded = when (val result = openings.load()) {
            is Outcome.Failure -> return result
            is Outcome.Success -> result.value
        }
        val reveals = table.visible.mapNotNull { view -> revealFor(view, loaded) }
        val outcome = if (reveals.isEmpty()) Outcome.Unit else writeAll(reveals)
        if (table.removals.isNotEmpty()) removeItems(table.removals.take(MAX_REMOVALS_PER_PASS))
        val kept = prune(table, loaded)
        // The lock may have landed meanwhile: nothing shared stays in memory behind it (ADR-084).
        if (!contentShown.value) return locked()
        boardState.value = GameBoard(table, decks.deck(), kept)
        return outcome
    }

    /** A reveal move due for [view]: both committed this round, this phone not yet revealed nor tried to. */
    private fun revealFor(view: GameView, loaded: List<GameOpening>): Pair<GameView, ByteArray>? {
        val state = view.replayed.state as? RatherState ?: return null
        val round = state.round
        val due = !state.finished && state.committed(view.me) && state.committed(view.partner) &&
            state.pick(round, view.me) < 0 && view.myPayloads.none { it.isReveal(round) }
        if (!due) return null
        val opening = loaded.lastOrNull { it.game == view.id && it.round == round } ?: return null
        return view to WouldYouRather.revealPayload(round, opening.nonce, opening.pick)
    }

    /** Drops openings no longer needed: games gone or finished, rounds past. Never while the read was truncated. */
    private suspend fun prune(table: GameTable, loaded: List<GameOpening>): List<GameOpening> {
        if (table.truncated) return loaded
        val kept = loaded.filter { opening ->
            val state = table.game(opening.game)?.replayed?.state as? RatherState
            state != null && !state.finished && opening.round >= state.round
        }
        if (kept.size != loaded.size) {
            openings.save(kept).let { if (it is Outcome.Failure) logger?.warn(TAG, SAVE_FAILED, it.error) }
        }
        return kept
    }

    private suspend fun writeMove(view: GameView, payload: ByteArray): Outcome<Unit> = writeAll(listOf(view to payload))

    private suspend fun writeAll(moves: List<Pair<GameView, ByteArray>>): Outcome<Unit> {
        val written = engine.change(GameCollection.id) {
            moves.forEach { (view, payload) ->
                val id = engine.newItemId()
                val value = GameMoveValue(view.id, view.me, view.replayed.count, view.replayed.hash, payload)
                add(id, GameCollection.ITEM_MOVE)
                setValue(id, GameCodec.encodeMove(value))
            }
        }
        if (written is Outcome.Failure) logger?.warn(TAG, WRITE_FAILED, written.error)
        return written
    }

    /** Removes [ids] in changes of at most [REMOVE_BATCH] operations, in order. */
    private suspend fun removeItems(ids: List<MessageId>): Outcome<Unit> {
        ids.chunked(REMOVE_BATCH).forEach { batch ->
            val removed = engine.change(GameCollection.id) { batch.forEach { remove(it) } }
            if (removed is Outcome.Failure) {
                logger?.warn(TAG, WRITE_FAILED, removed.error)
                return removed
            }
        }
        return Outcome.Unit
    }

    private suspend fun readView(game: MessageId): GameView? {
        if (!contentShown.value) return null
        return read()?.game(game)?.takeIf { !it.superseded }
    }

    /** The current table, or null behind the lock, where the read is empty whatever is stored. */
    private suspend fun read(): GameTable? {
        val raw = engine.items(GameCollection.id, GameTables.MAX_READ).first()
        if (!contentShown.value) return null
        val items = raw.mapNotNull(::decode)
        val headers = raw.filter { it.type == GameCollection.ITEM_HEADER }.mapTo(HashSet()) { it.id }
        return GameTables.build(items, headers, registry, truncated = raw.size >= GameTables.MAX_READ)
    }

    private fun decode(item: CollectionItem): GameItem? {
        val value = item.value ?: return null
        return when (item.type) {
            GameCollection.ITEM_HEADER ->
                GameCodec.decodeHeader(value)?.let { GameItem.Header(item.id, item.valueByPartner, it) }
            GameCollection.ITEM_MOVE ->
                GameCodec.decodeMove(value)?.let { GameItem.Move(item.id, item.valueByPartner, it) }
            else -> null
        }
    }

    private fun locked(): Outcome<Nothing> {
        boardState.value = null
        return failure(ErrorCode.STORAGE_LOCKED)
    }

    private suspend fun <T> bounded(block: suspend () -> Outcome<T>): Outcome<T> =
        withTimeoutOrNull(TIMEOUT_MILLIS) { block() } ?: failure(ErrorCode.STORAGE_IO)

    companion object {
        /** A write or evaluation waits at most this long for the lock and storage. */
        const val TIMEOUT_MILLIS = 10_000L

        /** Removals in one change (the engine allows 64 operations). */
        const val REMOVE_BATCH = 32

        /** Removals per evaluation; the rest wait for the next one. */
        const val MAX_REMOVALS_PER_PASS = 4 * REMOVE_BATCH

        private const val CELLS = 9
        private val TAG = LogTag.of("Games")
        private val WRITE_FAILED = LogEvent.of("games.writeFailed")
        private val SAVE_FAILED = LogEvent.of("games.saveFailed")
    }
}

private const val TAG_COMMIT = 1
private const val TAG_REVEAL = 2

/** True when this "Would you rather" payload is a commit for [round]. */
internal fun ByteArray.isCommit(round: Int): Boolean =
    size >= 2 && this[0].toInt() == TAG_COMMIT && this[1].toInt() == round

/** True when this "Would you rather" payload is a reveal for [round]. */
internal fun ByteArray.isReveal(round: Int): Boolean =
    size >= 2 && this[0].toInt() == TAG_REVEAL && this[1].toInt() == round
