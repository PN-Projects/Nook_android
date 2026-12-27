package nook.feature.play.games

import nook.core.games.GameModule
import nook.core.games.GameRegistry
import nook.core.games.GameReplay
import nook.core.games.GameSetup
import nook.core.games.GameState
import nook.core.games.LoggedMove
import nook.core.games.Replayed
import nook.core.games.SealedGame
import nook.core.games.TruthsState
import nook.core.games.TwoTruths
import nook.core.protocol.chat.MessageId

/** One decoded item of [GameCollection]: [byPartner] is the shared engine's authenticated author of its value. */
sealed interface GameItem {
    val id: MessageId
    val byPartner: Boolean

    class Header(override val id: MessageId, override val byPartner: Boolean, val header: GameHeader) : GameItem {
        override fun toString(): String = "Header(redacted)"
    }

    class Move(override val id: MessageId, override val byPartner: Boolean, val move: GameMoveValue) : GameItem {
        override fun toString(): String = "Move(redacted)"
    }
}

/**
 * One game as this phone sees it (ADR-099). [me] is this person's slot: 0 when this phone created the game. The state
 * is derived by replaying the log ([replayed]), never taken from the partner.
 */
class GameView(
    val id: MessageId,
    val module: GameModule,
    val setup: GameSetup,
    val me: Int,
    val replayed: Replayed,
    private val links: GameLinks,
    /** The move items of this game (for removal). */
    val moveIds: List<MessageId>,
    /** This person's moves as replay received them (slot, payload), to avoid writing one twice. */
    val myPayloads: List<ByteArray>,
    /**
     * This phone's own record contradicts the log: a round it already revealed (or a later one it committed in) is
     * no longer what replay shows, so one of its moves was removed or overwritten ([GameTables.tampered]).
     */
    val tampered: Boolean = false,
) {
    val kind: Int get() = module.kind

    /** The finished game this one is a rematch of, if any. */
    val rematchOf: MessageId? get() = links.rematchOf

    /** The rematch both phones settle on (the smallest identifier among rematches of this game), if any. */
    val rematch: MessageId? get() = links.rematch

    /** A rematch of the same game that lost to a smaller identifier: hidden, and removed by its creator. */
    val superseded: Boolean get() = links.superseded
    val partner: Int get() = 1 - me
    val finished: Boolean get() = replayed.state.finished
    val myTurn: Boolean get() = module.canAct(replayed.state, me)
    val partnerTurn: Boolean get() = module.canAct(replayed.state, partner)

    /**
     * Something did not add up: replay refused a move ([Replayed.troubled]) or [tampered]. A troubled game fails
     * closed: no move is accepted and no reveal is written; only ending it remains.
     */
    val troubled: Boolean get() = replayed.troubled || tampered

    override fun toString(): String = "GameView($kind, redacted)"
}

/** How a game relates to rematches (see [GameView]). */
class GameLinks(val rematchOf: MessageId?, val rematch: MessageId?, val superseded: Boolean)

/** What one read of the collection shows: the games (newest first) and the removals this phone should make. */
class GameTable(
    val games: List<GameView>,
    /** Items to remove: headers first, then moves, so a partly done removal never shows a game with moves missing. */
    val removals: List<MessageId>,
    /** The read hit its bound: nothing is swept and nothing new is created until it shrinks. */
    val truncated: Boolean,
    /** Every header item present, readable or not (also those beyond the window). */
    val headerIds: Set<MessageId> = emptySet(),
    /** This phone's openings as loaded with this read ([GameOpening]). */
    val openings: List<GameOpening> = emptyList(),
) {
    /** More headers are present than [GameTables.MAX_GAMES]: only the newest are considered. */
    val windowed: Boolean get() = headerIds.size > GameTables.MAX_GAMES

    /** Visible games: not superseded. */
    val visible: List<GameView> get() = games.filter { !it.superseded }

    val active: Int get() = visible.count { !it.finished }

    fun game(id: MessageId): GameView? = games.firstOrNull { it.id == id }

    override fun toString(): String = "GameTable(${games.size}, ${removals.size})"
}

/**
 * Builds the games from the collection's items (ADR-099), purely, so both phones compute the same from the same items.
 *
 * - A header belongs to its author: slot 0. A move's slot is 0 when its value has the same author as its game's
 *   header, else 1, so on both phones the same person holds the same slot. A move whose claimed slot differs (a value
 *   overwritten by the other phone) is given an impossible slot and refused as malformed by replay, on both phones.
 * - Only the newest [MAX_GAMES] headers by identifier count (identifiers begin with their creation time), so a new
 *   game is never pushed out by old or unreadable headers; a header of an unknown kind or an invalid setup is
 *   skipped. Moves are grouped by game; replay bounds each game's log ([GameReplay.MAX_LOG]).
 * - Several rematches of one game: the smallest identifier wins on both phones; the others are superseded.
 * - A game whose log contradicts this phone's own opening ([tampered]) is marked, so it fails closed.
 * - Removals: this phone's superseded rematches, finished games beyond the newest [KEEP_FINISHED], and moves whose
 *   game is gone (never while the read was truncated, so a capped read can never make live moves look orphaned).
 *
 * Cost: O(n log n) for n items read, plus one replay per game (see [GameReplay]).
 */
object GameTables {
    /** Games considered at most (the newest headers by identifier). */
    const val MAX_GAMES = 32

    /** Unfinished games at most; creating another is refused. Both phones apart may each reach it. */
    const val MAX_ACTIVE = 8

    /** Finished games kept for "Play again" and a glance back; older ones are removed. */
    const val KEEP_FINISHED = 12

    /** Items read at most: every honest game with every move fits well within. */
    const val MAX_READ = 4096

    /** A slot no player has: replay refuses the move as malformed. */
    private const val FORGED = 2

    /**
     * The table from the decoded [items]. [headerIds] are every header item present, readable or not, so the moves of
     * a game whose header this build cannot read (a newer version) are never taken for orphans. [openings] are this
     * phone's own ([GameOpening]), checked against each game's log ([tampered]).
     */
    fun build(
        items: List<GameItem>,
        headerIds: Set<MessageId>,
        registry: GameRegistry,
        truncated: Boolean,
        openings: List<GameOpening> = emptyList(),
    ): GameTable {
        val headers = items.filterIsInstance<GameItem.Header>().sortedByDescending { it.id }.take(MAX_GAMES)
        val openingOf = openings.groupBy { it.game }.mapValues { (_, list) -> list.maxBy { it.round } }
        val moves = items.filterIsInstance<GameItem.Move>().groupBy { it.move.game }
        val rematchWinner = headers.filter { it.header.rematchOf != null }
            .groupBy { checkNotNull(it.header.rematchOf) }
            .mapValues { (_, list) -> list.minOf { it.id } }
        val games = headers.mapNotNull { header ->
            view(header, moves[header.id].orEmpty(), registry, rematchWinner, openingOf[header.id])
        }
        val removals = ArrayList<MessageId>()
        games.filter { it.superseded && it.me == 0 }.forEach { removals += it.id }
        games.filter { it.finished && !it.superseded }.drop(KEEP_FINISHED).forEach { removals += it.id }
        val removedGames = removals.toHashSet()
        games.filter { it.id in removedGames }.forEach { removals += it.moveIds }
        if (!truncated) {
            moves.filterKeys { it !in headerIds }.values.forEach { list -> removals += list.map { it.id } }
        }
        return GameTable(games, removals.distinct(), truncated, headerIds, openings)
    }

    /**
     * True when [replayed] contradicts this phone's own [opening] of its game, which only a removal or overwrite of
     * this phone's moves can cause (honest builds never remove a move while its header exists):
     * - replay is back before the round this phone committed in (an earlier round's reveal or commit went away), or
     * - this phone revealed the opening's round, replay is still in that round, and this phone's reveal, with exactly
     *   the opening's value, is no longer among its own moves (removed, or overwritten by the partner's phone).
     * An unrevealed opening of the current round is never tampering: its commitment may simply not have been written.
     * A guess record ([GameOpening.isGuess]) is checked by [guessTampered].
     * O(k) for k own payloads.
     */
    fun tampered(module: GameModule, replayed: Replayed, opening: GameOpening?, mine: List<ByteArray>): Boolean {
        val sealed = module as? SealedGame ?: return false
        val state = replayed.state
        if (opening == null || opening.round >= sealed.rounds(state)) return false
        if (opening.isGuess) return guessTampered(state, opening, mine)
        val round = sealed.round(state)
        return when {
            round < opening.round -> true
            round == opening.round && opening.revealed -> {
                // An opening this game cannot reveal was never revealed by this build: the record is damaged.
                if (!sealed.validSecret(opening.secret)) return true
                val reveal = sealed.revealPayload(opening.round, opening.nonce, opening.secret)
                mine.none { it.contentEquals(reveal) }
            }
            else -> false
        }
    }

    /**
     * True when the log contradicts this phone's record of its "Two truths and a lie" guess ([GameOpening.guessed]),
     * which only a removal or overwrite can cause (ADR-120 amendment A):
     * - replay is back before the guessed round, or
     * - replay is in that round and either this phone's guess, with exactly the recorded pick, is no longer among its
     *   own moves, or the teller's commitment is not the one guessed against (removed, or replaced by another lie).
     * A record this game cannot hold (another kind, or a pick out of range) was never written by this build: damaged.
     * O(k) for k own payloads.
     */
    private fun guessTampered(state: GameState, record: GameOpening, mine: List<ByteArray>): Boolean {
        val truths = state as? TruthsState ?: return true
        if (!TwoTruths.validSecret(record.secret)) return true
        return when {
            truths.round < record.round -> true
            truths.round == record.round -> {
                val guess = TwoTruths.guessPayload(record.round, record.pick)
                val against = truths.commitment
                against == null || !against.contentEquals(record.commitment) || mine.none { it.contentEquals(guess) }
            }
            else -> false
        }
    }

    private fun view(
        header: GameItem.Header,
        moves: List<GameItem.Move>,
        registry: GameRegistry,
        rematchWinner: Map<MessageId, MessageId>,
        opening: GameOpening?,
    ): GameView? {
        val module = registry[header.header.kind] ?: return null
        val setup = GameSetup(header.id.bytes, header.header.first, header.header.params)
        // This phone created the game when the header's value is its own.
        val me = if (header.byPartner) 1 else 0
        val log = moves.map { item ->
            val slot = if (item.byPartner == header.byPartner) 0 else 1
            val claimed = item.move.slot
            val checked = if (claimed == slot) slot else FORGED
            LoggedMove(item.id.bytes, checked, item.move.basis, item.move.parent, item.move.payload)
        }
        val replayed = GameReplay.replay(module, setup, log) ?: return null
        val rematchOf = header.header.rematchOf
        val superseded = rematchOf != null && rematchWinner[rematchOf] != header.id
        // This phone's own moves are the ones whose value it wrote.
        val mine = moves.filter { !it.byPartner }.map { it.move.payload }
        return GameView(
            id = header.id,
            module = module,
            setup = setup,
            me = me,
            replayed = replayed,
            links = GameLinks(rematchOf, rematchWinner[header.id], superseded),
            moveIds = moves.map { it.id },
            myPayloads = mine,
            tampered = tampered(module, replayed, opening, mine),
        )
    }
}
