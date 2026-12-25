package nook.core.games

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Tic-tac-toe's reducer (FR-FUN-5, ADR-099): wins on every line, a draw, every rule break refused with its typed error,
 * and a property over random move sequences: the reducer never throws, marks alternate, and the result always matches
 * the board.
 */
class TicTacToeTest {
    private fun start(first: Int = 0): TicTacToeState = TicTacToe.initial(setupOf(first)) as TicTacToeState

    private fun step(state: GameState, slot: Int, cell: Int, basis: Int = 0): Step =
        TicTacToe.reduce(state, GameMove(slot, basis, basis, TicTacToe.move(cell)))

    private fun play(first: Int, vararg cells: Int): TicTacToeState {
        var state = start(first)
        var slot = first
        cells.forEach { cell ->
            state = (step(state, slot, cell) as Step.Applied).state as TicTacToeState
            slot = 1 - slot
        }
        return state
    }

    @Test
    fun `three in a row wins on every line`() {
        TicTacToe.LINES.forEachIndexed { index, line ->
            val others = (0..8).filter { it !in line }
            val state = play(0, line[0], others[0], line[1], others[1], line[2])
            assertTrue(state.finished)
            assertEquals(0, state.winner)
            assertEquals(index, state.line)
        }
    }

    @Test
    fun `a full board without a line is a draw`() {
        val state = play(1, 0, 1, 2, 4, 3, 5, 7, 6, 8)
        assertTrue(state.finished)
        assertEquals(TicTacToeState.DRAW, state.winner)
        assertEquals(TicTacToeState.NONE, state.line)
    }

    @Test
    fun `the setup decides who moves first`() {
        assertEquals(0, start(0).toMove)
        assertEquals(1, start(1).toMove)
        assertNull(TicTacToe.initial(setupOf(params = byteArrayOf(1))))
        assertNull(TicTacToe.initial(GameSetup(ByteArray(16), 2, ByteArray(0))))
        assertNull(TicTacToe.initial(GameSetup(ByteArray(15), 0, ByteArray(0))))
    }

    @Test
    fun `rule breaks are refused with their reason`() {
        val state = start(0)
        assertEquals(Step.Rejected(MoveError.NotYourTurn), step(state, 1, 4))
        val after = (step(state, 0, 4) as Step.Applied).state
        assertEquals(Step.Rejected(MoveError.Occupied), step(after, 1, 4))
        assertEquals(Step.Rejected(MoveError.NotYourTurn), step(after, 0, 5))
        assertEquals(Step.Rejected(MoveError.Malformed), TicTacToe.reduce(after, GameMove(1, 1, 1, byteArrayOf(9))))
        assertEquals(Step.Rejected(MoveError.Malformed), TicTacToe.reduce(after, GameMove(1, 1, 1, byteArrayOf())))
        assertEquals(Step.Rejected(MoveError.Malformed), TicTacToe.reduce(after, GameMove(1, 1, 1, byteArrayOf(1, 2))))
        val won = play(0, 0, 3, 1, 4, 2)
        assertEquals(Step.Rejected(MoveError.Finished), step(won, 1, 8))
        assertFalse(TicTacToe.canAct(won, 0))
        assertFalse(TicTacToe.canAct(won, 1))
    }

    @Test
    fun `a wrong state type is refused, never a crash`() {
        val other = WouldYouRather.initial(setupOf(params = WouldYouRather.params(listOf(1, 2))))!!
        assertEquals(Step.Rejected(MoveError.Malformed), step(other, 0, 0))
        assertFalse(TicTacToe.canAct(other, 0))
    }

    @Test
    fun `random move sequences never throw and keep the board consistent`() {
        val random = Random(SEED)
        repeat(ROUNDS) {
            var state: GameState = start(random.nextInt(2))
            repeat(random.nextInt(30)) {
                val payload = if (random.nextInt(4) > 0) {
                    TicTacToe.move(random.nextInt(9))
                } else {
                    random.nextBytes(random.nextInt(3))
                }
                val slot = random.nextInt(2)
                val result = TicTacToe.reduce(state, GameMove(slot, 0, 0, payload))
                if (result is Step.Applied) state = result.state
            }
            val board = state as TicTacToeState
            val zeros = board.cells.count { it == 1 }
            val ones = board.cells.count { it == 2 }
            assertTrue(kotlin.math.abs(zeros - ones) <= 1)
            val lines = TicTacToe.LINES.count { l -> l.all { board.at(it) != 0 && board.at(it) == board.at(l[0]) } }
            if (board.winner in 0..1) assertTrue(lines >= 1)
            if (!board.finished) assertEquals(0, lines)
            if (board.winner == TicTacToeState.DRAW) assertTrue(board.cells.none { it == 0 } && lines == 0)
        }
    }

    private companion object {
        const val SEED = 99L
        const val ROUNDS = 2000
    }
}
