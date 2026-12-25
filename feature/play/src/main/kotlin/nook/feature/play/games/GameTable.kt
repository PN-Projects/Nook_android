package nook.feature.play.games

import nook.core.games.GameModule
import nook.core.games.GameRegistry
import nook.core.games.GameReplay
import nook.core.games.GameSetup
import nook.core.games.LoggedMove
import nook.core.games.Replayed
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
) {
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
 * - Headers are read in identifier order and only the first [MAX_GAMES] count; a header of an unknown kind or an
 *   invalid setup is skipped. Moves are grouped by game; replay bounds each game's log ([GameReplay.MAX_LOG]).
 * - Several rematches of one game: the smallest identifier wins on both phones; the others are superseded.
 * - Removals: this phone's superseded rematches, finished games beyond the newest [KEEP_FINISHED], and moves whose
 *   game is gone (never while the read was truncated, so a capped read can never make live moves look orphaned).
 *
 * Cost: O(n log n) for n items read, plus one replay per game (see [GameReplay]).
 */
object GameTables {
    /** Games considered at most (headers in identifier order). */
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
     * a game whose header this build cannot read (a newer version) are never taken for orphans.
     */
    fun build(
        items: List<GameItem>,
        headerIds: Set<MessageId>,
        registry: GameRegistry,
        truncated: Boolean,
    ): GameTable {
        val headers = items.filterIsInstance<GameItem.Header>().sortedBy { it.id }.take(MAX_GAMES)
        val moves = items.filterIsInstance<GameItem.Move>().groupBy { it.move.game }
        val rematchWinner = headers.filter { it.header.rematchOf != null }
            .groupBy { checkNotNull(it.header.rematchOf) }
            .mapValues { (_, list) -> list.minOf { it.id } }
        val games = headers.mapNotNull { header ->
            view(header, moves[header.id].orEmpty(), registry, rematchWinner)
        }.sortedByDescending { it.id }
        val removals = ArrayList<MessageId>()
        games.filter { it.superseded && it.me == 0 }.forEach { removals += it.id }
        games.filter { it.finished && !it.superseded }.drop(KEEP_FINISHED).forEach { removals += it.id }
        val removedGames = removals.toHashSet()
        games.filter { it.id in removedGames }.forEach { removals += it.moveIds }
        if (!truncated) {
            moves.filterKeys { it !in headerIds }.values.forEach { list -> removals += list.map { it.id } }
        }
        return GameTable(games, removals.distinct(), truncated)
    }

    private fun view(
        header: GameItem.Header,
        moves: List<GameItem.Move>,
        registry: GameRegistry,
        rematchWinner: Map<MessageId, MessageId>,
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
        val mine = moves.filter { !it.byPartner }
        return GameView(
            id = header.id,
            module = module,
            setup = setup,
            me = me,
            replayed = replayed,
            links = GameLinks(rematchOf, rematchWinner[header.id], superseded),
            moveIds = moves.map { it.id },
            myPayloads = mine.map { it.move.payload },
        )
    }
}
