package nook.core.games

/**
 * The state of a tic-tac-toe game: nine [cells] row by row (0 empty, 1 slot 0's mark, 2 slot 1's mark), whose turn it
 * is, and the result once over ([winner]: a slot, or [DRAW]; [line]: the winning line's index in [TicTacToe.LINES]).
 */
class TicTacToeState internal constructor(
    cells: IntArray,
    val toMove: Int,
    val winner: Int,
    val line: Int,
) : GameState {
    private val board = cells.copyOf()

    val cells: List<Int> get() = board.toList()

    /** The mark in [cell] (0 empty, 1 or 2), or -1 outside the board. */
    fun at(cell: Int): Int = if (cell in board.indices) board[cell] else -1

    override val finished: Boolean get() = winner != NONE

    override fun canonical(): ByteArray {
        val out = ByteArray(board.size + CANONICAL_EXTRA)
        board.forEachIndexed { i, mark -> out[i] = mark.toByte() }
        out[board.size] = toMove.toByte()
        out[board.size + 1] = winner.toByte()
        out[board.size + 2] = line.toByte()
        return out
    }

    override fun toString(): String = "TicTacToeState(redacted)"

    companion object {
        /** No result yet. */
        const val NONE = -1

        /** A full board with no line. */
        const val DRAW = 2
        private const val CANONICAL_EXTRA = 3
    }
}

/**
 * Tic-tac-toe (FUN_ACTIVITIES.md section 2.2, FR-FUN-5, ADR-099), kind 1, turn based. A move's payload is one byte,
 * the cell 0 to 8 (row by row). The setup takes no parameters; [GameSetup.first] moves first. A move is accepted
 * only from the player whose turn it is, made on the current board (its basis is every accepted move, so a move
 * written before the partner's last one is never applied later on a board its author did not see), on an empty cell,
 * before the game is over. Three in a row wins; a full board without a line is a draw.
 *
 * Cost: O(1) per move (eight lines of three checked); the state is 12 bytes in canonical form.
 */
object TicTacToe : GameModule {
    override val kind: Int = 1
    override val style: GameStyle = GameStyle.TurnBased
    override val maxMoves: Int = CELLS
    override val maxPayload: Int = 1

    /** The eight lines of three, as cell indices. */
    val LINES: List<IntArray> = listOf(
        intArrayOf(0, 1, 2),
        intArrayOf(3, 4, 5),
        intArrayOf(6, 7, 8),
        intArrayOf(0, 3, 6),
        intArrayOf(1, 4, 7),
        intArrayOf(2, 5, 8),
        intArrayOf(0, 4, 8),
        intArrayOf(2, 4, 6),
    )

    /** The payload placing a mark in [cell]. */
    fun move(cell: Int): ByteArray {
        require(cell in 0 until CELLS) { "Invariant: cell" }
        return byteArrayOf(cell.toByte())
    }

    override fun initial(setup: GameSetup): GameState? {
        if (!setup.wellFormed || setup.params.isNotEmpty()) return null
        return TicTacToeState(IntArray(CELLS), setup.first, TicTacToeState.NONE, TicTacToeState.NONE)
    }

    override fun reduce(state: GameState, move: GameMove): Step {
        val current = state as? TicTacToeState ?: return Step.Rejected(MoveError.Malformed)
        val cell = move.byteAt(0)
        return when {
            move.size != 1 || cell !in 0 until CELLS -> Step.Rejected(MoveError.Malformed)
            current.finished -> Step.Rejected(MoveError.Finished)
            move.slot != current.toMove || move.basis != move.at -> Step.Rejected(MoveError.NotYourTurn)
            current.at(cell) != 0 -> Step.Rejected(MoveError.Occupied)
            else -> Step.Applied(place(current, cell, move.slot))
        }
    }

    override fun canAct(state: GameState, slot: Int): Boolean {
        val current = state as? TicTacToeState ?: return false
        return !current.finished && current.toMove == slot
    }

    private fun place(state: TicTacToeState, cell: Int, slot: Int): TicTacToeState {
        val cells = IntArray(CELLS) { state.at(it) }
        cells[cell] = slot + 1
        val line = LINES.indexOfFirst { l -> l.all { cells[it] == slot + 1 } }
        val winner = when {
            line >= 0 -> slot
            cells.all { it != 0 } -> TicTacToeState.DRAW
            else -> TicTacToeState.NONE
        }
        return TicTacToeState(cells, 1 - slot, winner, line)
    }

    private const val CELLS = 9
}
