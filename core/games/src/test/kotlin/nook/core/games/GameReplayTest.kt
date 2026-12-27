package nook.core.games

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Replay of the move log (FR-FUN-1, ADR-099): the same set of moves gives the same state, hash, accepted moves and
 * refusals on two phones whatever the delivery order and duplicates (a property over random games with noise moves);
 * out-of-turn moves are refused identically; a phone missing a move waits and catches up; a move made on another
 * history is refused as diverged; the log and move bounds hold; the state hash is frozen.
 */
class GameReplayTest {
    private val ttt = setupOf()

    /** A random tic-tac-toe game: legal moves from both players plus out-of-turn, occupied and junk moves. */
    private fun randomGame(random: Random): TestGame {
        val view = TestGame(TicTacToe, setupOf(first = random.nextInt(2)), random)
        repeat(random.nextInt(4, 16)) {
            val state = view.replayed().state as TicTacToeState
            val slot = if (random.nextInt(5) == 0) 1 - state.toMove else state.toMove
            val junk = random.nextInt(8) == 0
            val payload = if (junk) random.nextBytes(random.nextInt(3)) else TicTacToe.move(random.nextInt(9))
            view.write(slot, payload)
        }
        return view
    }

    @Test
    fun `replicas agree whatever the delivery order and duplicates`() {
        val random = Random(SEED)
        repeat(GAMES) {
            val view = randomGame(random)
            val reference = view.replayed().fingerprint()
            repeat(REPLICAS) {
                // Another phone: the same moves, reordered, some delivered two or three times.
                val delivered = view.log.flatMap { move -> List(1 + random.nextInt(3)) { move } }.shuffled(random)
                assertEquals(reference, GameReplay.replay(TicTacToe, view.setup, delivered)!!.fingerprint())
            }
        }
    }

    @Test
    fun `out-of-turn moves are refused identically on both phones`() {
        val a = TestGame(TicTacToe, ttt)
        a.write(0, TicTacToe.move(4))
        val outOfTurn = a.write(0, TicTacToe.move(0))
        a.write(1, TicTacToe.move(8))
        val b = a.log.reversed()
        val onA = a.replayed()
        val onB = GameReplay.replay(TicTacToe, ttt, b)!!
        assertEquals(onA.fingerprint(), onB.fingerprint())
        assertEquals(MoveError.NotYourTurn, onB.rejected.single { it.key.contentEquals(outOfTurn.key) }.error)
        assertEquals(2, onB.count)
    }

    @Test
    fun `a phone missing a move waits and then catches up`() {
        val a = TestGame(TicTacToe, ttt)
        val first = a.write(0, TicTacToe.move(4))
        a.write(1, TicTacToe.move(0))
        a.write(0, TicTacToe.move(8))
        // Phone B never received the first move: the later ones wait rather than apply on the wrong board.
        val partial = a.log.filterNot { it === first }
        val behind = GameReplay.replay(TicTacToe, ttt, partial)!!
        assertEquals(0, behind.count)
        assertTrue(behind.rejected.all { it.error == MoveError.FromFuture })
        assertEquals(2, behind.waiting)
        assertTrue(!behind.troubled)
        // The missing move arrives (repair by replaying the whole log): identical to phone A.
        val repaired = GameReplay.replay(TicTacToe, ttt, partial + first)!!
        assertEquals(a.replayed().fingerprint(), repaired.fingerprint())
        assertEquals(3, repaired.count)
    }

    @Test
    fun `a move made on a different history is refused as diverged`() {
        val a = TestGame(TicTacToe, ttt)
        a.write(0, TicTacToe.move(4))
        // A move claiming basis 1 but naming a state nobody had (a changed or forged earlier move).
        val wrong = LoggedMove(ByteArray(16) { 9 }, 1, 1, ByteArray(GameReplay.HASH_SIZE), TicTacToe.move(0))
        val replayed = GameReplay.replay(TicTacToe, ttt, a.log + wrong)!!
        assertEquals(MoveError.Diverged, replayed.rejected.single().error)
        assertTrue(replayed.troubled)
        assertEquals(1, replayed.count)
    }

    @Test
    fun `a malformed slot or an oversized payload is refused`() {
        val start = GameReplay.start(TicTacToe, ttt)!!
        val badSlot = LoggedMove(ByteArray(16) { 1 }, 2, 0, start.hash, TicTacToe.move(0))
        val big = LoggedMove(ByteArray(16) { 2 }, 0, 0, start.hash, ByteArray(2))
        val negative = LoggedMove(ByteArray(16) { 3 }, 0, -1, start.hash, TicTacToe.move(0))
        val replayed = GameReplay.replay(TicTacToe, ttt, listOf(badSlot, big, negative))!!
        assertTrue(replayed.rejected.all { it.error == MoveError.Malformed })
        assertEquals(3, replayed.rejected.size)
    }

    @Test
    fun `the log is bounded and so are accepted moves`() {
        val start = GameReplay.start(TicTacToe, ttt)!!
        val flood = (0 until GameReplay.MAX_LOG + 50).map { i ->
            LoggedMove(byteArrayOf(0, (i shr 8).toByte(), i.toByte()), 1, 0, start.hash, TicTacToe.move(0))
        }
        val replayed = GameReplay.replay(TicTacToe, ttt, flood)!!
        assertEquals(GameReplay.MAX_LOG, replayed.count + replayed.rejected.size)
        // A finished game refuses everything after; nine cells bound tic-tac-toe at nine moves.
        val full = TestGame(TicTacToe, ttt)
        listOf(0, 1, 2, 4, 3, 5, 7, 6, 8).forEachIndexed { i, cell -> full.write(i % 2, TicTacToe.move(cell)) }
        full.write(1, TicTacToe.move(0))
        assertEquals(TicTacToe.maxMoves, full.replayed().count)
    }

    @Test
    fun `an invalid setup replays to nothing`() {
        assertNull(GameReplay.replay(TicTacToe, setupOf(params = byteArrayOf(1)), emptyList()))
        assertNull(GameReplay.replay(TicTacToe, GameSetup(ByteArray(3), 0, ByteArray(0)), emptyList()))
    }

    @Test
    fun `the state hash is bound to the game and frozen`() {
        val start = GameReplay.start(TicTacToe, ttt)!!
        val other = GameReplay.start(TicTacToe, setupOf(game = ByteArray(16) { 1 }))!!
        assertNotEquals(start.hash.hex(), other.hash.hex())
        // SHA-256(u32 18 || "nook/v1/game/state" || 01 || 000102..0f || 00*9 00 ff ff), recomputed with Python hashlib.
        assertEquals(EMPTY_BOARD_HASH, start.hash.hex())
    }

    @Test
    fun `the registry knows every game and refuses duplicates`() {
        assertEquals(listOf(1, 2, 3, 4, 5), GameRegistry.standard.kinds)
        assertEquals(TicTacToe, GameRegistry.standard[1])
        assertEquals(KnowMe, GameRegistry.standard[3])
        assertEquals(TwoTruths, GameRegistry.standard[4])
        assertEquals(Wavelength, GameRegistry.standard[5])
        assertNull(GameRegistry.standard[6])
        val duplicate = runCatching { GameRegistry(listOf(TicTacToe, TicTacToe)) }
        assertTrue(duplicate.isFailure)
    }

    private companion object {
        const val SEED = 2026L
        const val GAMES = 300
        const val REPLICAS = 4
        const val EMPTY_BOARD_HASH = "4b454a628ae173a994c8261861a3dc9cc5ab46e5e12f2e59b466966043a7bcd1"
    }
}
