package nook.core.games

/**
 * How a game is played (FUN_ACTIVITIES.md section 1). [TurnBased]: players alternate and a move out of turn is refused.
 * [Simultaneous]: both act in the same round (each commits a hidden pick, then both reveal).
 */
enum class GameStyle { TurnBased, Simultaneous }

/**
 * Everything a game starts from, fixed when it is created and carried by its header (ADR-099): the game's identifier
 * (16 bytes, which binds commitments and state hashes to this game), which slot moves first, and module-specific
 * [params] (for example the cards of a "Would you rather" game). Slot 0 is the person who created the game.
 */
class GameSetup(game: ByteArray, val first: Int, params: ByteArray) {
    private val gameBytes = game.copyOf()
    private val paramBytes = params.copyOf()

    val game: ByteArray get() = gameBytes.copyOf()
    val params: ByteArray get() = paramBytes.copyOf()

    /** True when the fixed parts are well formed; the module checks [params]. */
    val wellFormed: Boolean get() = gameBytes.size == GAME_SIZE && first in SLOTS && paramBytes.size <= MAX_PARAMS

    override fun toString(): String = "GameSetup(redacted)"

    companion object {
        /** Bytes of a game identifier (a shared collection item identifier). */
        const val GAME_SIZE = 16

        /** Largest module parameters a header may carry. */
        const val MAX_PARAMS = 64

        /** The two player slots. */
        val SLOTS = 0..1
    }
}

/**
 * One move as replay hands it to a reducer: the author's [slot] (from the shared engine's authenticated author, never
 * from the move's own bytes alone), the number of accepted moves the author had seen when writing it ([basis]), the
 * number of accepted moves before it in the replay ([at], never less than [basis]) and the module's [payload].
 */
class GameMove(val slot: Int, val basis: Int, val at: Int, payload: ByteArray) {
    private val bytes = payload.copyOf()

    val payload: ByteArray get() = bytes.copyOf()

    /** The payload's size without copying it. */
    val size: Int get() = bytes.size

    /** One payload byte as an unsigned value, or -1 past the end. Total. */
    fun byteAt(index: Int): Int = if (index in bytes.indices) bytes[index].toInt() and BYTE else -1

    /** A copy of payload bytes [from] until [until]; callers check [size] first. */
    fun slice(from: Int, until: Int): ByteArray = bytes.copyOfRange(from, until)

    override fun toString(): String = "GameMove($slot, $basis, $at, redacted)"

    private companion object {
        const val BYTE = 0xFF
    }
}

/** A game's state. Immutable; [canonical] is its exact byte form, which defines the state hash both phones compare. */
interface GameState {
    /** True once the game is over: no move is accepted any more. */
    val finished: Boolean

    /** The deterministic byte form of the whole state. */
    fun canonical(): ByteArray
}

/**
 * Why a move was not applied. Replay refuses it identically on both phones, so a refused move never splits them.
 * - [FromFuture]: the author claims to have seen moves this phone does not have yet (it waits for them: not a fault);
 * - [Diverged]: the author's state at its basis differs from this phone's (a missing, changed or forged earlier move);
 * - [Malformed]: the payload or slot cannot be read; [NotYourTurn], [Occupied], [WrongRound], [AlreadyDone],
 *   [TooEarly] and [Finished] are rule breaks; [BadReveal]: a reveal that does not open its commitment;
 * - [TooMany]: past the game's move bound.
 */
enum class MoveError {
    FromFuture,
    Diverged,
    Malformed,
    NotYourTurn,
    Occupied,
    WrongRound,
    AlreadyDone,
    TooEarly,
    Finished,
    BadReveal,
    TooMany,
}

/** What a reducer did with one move. */
sealed interface Step {
    class Applied(val state: GameState) : Step

    data class Rejected(val error: MoveError) : Step
}

/**
 * A registered game (FUN_ACTIVITIES.md section 1, FR-FUN-1, ADR-099). [reduce] is a pure, deterministic function of
 * the state and the move: no clock, no randomness, no I/O, no shared mutable state, so both phones derive the same
 * state from the same log. It is total: any move gives a [Step], never an exception.
 */
interface GameModule {
    /** The stable identifier carried by every header of this game (u8, never reused). */
    val kind: Int

    val style: GameStyle

    /** Accepted moves at most in one game; replay refuses more ([MoveError.TooMany]). */
    val maxMoves: Int

    /** Largest payload of one move. */
    val maxPayload: Int

    /** The first state, or null when [setup] is not a valid setup of this game (the game is then not shown). */
    fun initial(setup: GameSetup): GameState?

    fun reduce(state: GameState, move: GameMove): Step

    /** Whether [slot] can act now (its turn, or its pick or reveal is due). Used for "Your turn"; never for rules. */
    fun canAct(state: GameState, slot: Int): Boolean
}

/** The games this build knows, by kind. Lookups are O(1). */
class GameRegistry(modules: List<GameModule>) {
    private val byKind: Map<Int, GameModule> = modules.associateBy { it.kind }

    init {
        require(byKind.size == modules.size) { "Invariant: one module per kind" }
        require(modules.all { it.kind in 1..MAX_KIND && it.maxMoves in 1..GameReplay.MAX_LOG }) { "Invariant: module" }
    }

    val kinds: List<Int> = byKind.keys.sorted()

    operator fun get(kind: Int): GameModule? = byKind[kind]

    companion object {
        const val MAX_KIND = 0xFF

        /**
         * The games of this build: tic-tac-toe and "Would you rather" (ADR-099), "How well do you know me", "Two truths
         * and a lie" and "On the same wavelength" (ADR-120).
         */
        val standard: GameRegistry by lazy {
            GameRegistry(listOf(TicTacToe, WouldYouRather, KnowMe, TwoTruths, Wavelength))
        }
    }
}
