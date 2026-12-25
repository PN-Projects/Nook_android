package nook.feature.play.games

import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.games.MoveError
import nook.core.games.RatherState
import nook.core.games.TicTacToe
import nook.core.games.TicTacToeState
import nook.core.games.WouldYouRather
import nook.core.protocol.chat.MessageId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The games between two phones over the shared collections engine (ADR-099): nothing is sent before someone starts a
 * game; a tic-tac-toe game played on both phones ends identically; out-of-turn moves are refused alike on both; a
 * phone that missed moves while apart catches up; "Would you rather" never lets the first pick leak before the partner
 * commits (every payload inspected) and reveals both afterwards; concurrent rematches settle on one; leaving removes a
 * game on both phones; the bound on unfinished games holds; nothing is shown behind the lock.
 */
class GamesTest {
    private fun TestScope.phones(): Triple<GamePhone, GamePhone, GameWire> {
        val a = GamePhone(rank = 0, test = this, seed = SEED)
        val b = GamePhone(rank = 1, test = this, seed = SEED + 1)
        return Triple(a, b, GameWire(a, b))
    }

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    private fun GamePhone.ttt(id: MessageId): TicTacToeState = view(id).replayed.state as TicTacToeState

    @Test
    fun `nothing is shared until someone starts a game`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        exchange(a, b)
        assertTrue(a.store.allOps(GameCollection.id.text).isEmpty())
        assertTrue(b.store.allOps(GameCollection.id.text).isEmpty())
        assertTrue(a.board().games.isEmpty())
        assertTrue(a.board().canStart)
    }

    @Test
    fun `a tic-tac-toe game ends identically on both phones`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = a.games.begin(TicTacToe.kind).value()
        exchange(a, b)
        // A created it (slot 0) and moves first; B holds slot 1 on its own phone too.
        assertEquals(0, a.view(id).me)
        assertEquals(1, b.view(id).me)
        assertEquals(GameStatus.YourTurn, GameStatus.of(a.view(id)))
        assertEquals(GameStatus.TheirTurn, GameStatus.of(b.view(id)))
        // A: 0, 1, 2 (top row); B: 4, 5.
        listOf(a to 0, b to 4, a to 1, b to 5, a to 2).forEach { (phone, cell) ->
            assertTrue(phone.games.place(id, cell).isSuccess)
            exchange(a, b)
        }
        assertEquals(a.view(id).replayed.hash.toList(), b.view(id).replayed.hash.toList())
        assertEquals(0, a.ttt(id).winner)
        assertEquals(GameStatus.YouWon, GameStatus.of(a.view(id)))
        assertEquals(GameStatus.TheyWon, GameStatus.of(b.view(id)))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, b.games.place(id, 8).code())
    }

    @Test
    fun `out-of-turn moves are refused here and identically by replay on both phones`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = a.games.begin(TicTacToe.kind).value()
        exchange(a, b)
        val before = b.store.allOps(GameCollection.id.text).size
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, b.games.place(id, 4).code())
        assertEquals(before, b.store.allOps(GameCollection.id.text).size)
        // A modified build writes an out-of-turn move anyway: both phones refuse it the same way.
        val view = b.view(id)
        val forged = b.engine.newItemId()
        val value = GameMoveValue(id, view.me, view.replayed.count, view.replayed.hash, TicTacToe.move(4))
        assertTrue(
            b.engine.change(GameCollection.id) {
                add(forged, GameCollection.ITEM_MOVE)
                setValue(forged, GameCodec.encodeMove(value))
            }.isSuccess,
        )
        exchange(a, b)
        listOf(a, b).forEach { phone ->
            val rejected = phone.view(id).replayed.rejected.single()
            assertEquals(MoveError.NotYourTurn, rejected.error)
            assertTrue(rejected.key.contentEquals(forged.bytes))
            assertEquals(0, phone.view(id).replayed.count)
        }
    }

    @Test
    fun `a phone that missed moves while apart catches up`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = a.games.begin(TicTacToe.kind).value()
        exchange(a, b)
        assertTrue(a.games.place(id, 4).isSuccess)
        exchange(a, b)
        wire.disconnect()
        assertTrue(b.games.place(id, 0).isSuccess)
        settle()
        assertTrue(a.games.refresh().isSuccess)
        // A has not received B's move: its board is one move behind.
        assertEquals(1, a.view(id).replayed.count)
        assertEquals(2, b.view(id).replayed.count)
        wire.connect()
        exchange(a, b)
        assertEquals(2, a.view(id).replayed.count)
        assertEquals(a.view(id).replayed.hash.toList(), b.view(id).replayed.hash.toList())
        assertEquals(GameStatus.YourTurn, GameStatus.of(a.view(id)))
    }

    @Test
    fun `the first pick does not leak before the partner commits, and both are revealed after`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = a.games.begin(WouldYouRather.kind).value()
        exchange(a, b)
        assertTrue(a.games.pick(id, 1).isSuccess)
        exchange(a, b)
        val opening = a.openings.openings.single()
        val beforeB = wire.sent.toList()
        // Everything sent before B committed: a commitment, never the nonce; no reveal anywhere.
        assertFalse(beforeB.any { it.contains(opening.nonce) })
        assertTrue(a.moves().all { it.payload[0].toInt() == 1 })
        assertTrue(b.moves().all { it.payload[0].toInt() == 1 })
        assertEquals(GameStatus.WaitingPick, GameStatus.of(a.view(id)))
        assertEquals(GameStatus.YourPick, GameStatus.of(b.view(id)))
        assertEquals(-1, (b.view(id).replayed.state as RatherState).pick(0, 0))
        assertEquals(ErrorCode.STORAGE_CONSTRAINT_VIOLATION, a.games.pick(id, 0).code())
        // B picks: both phones reveal on their own and agree.
        assertTrue(b.games.pick(id, 1).isSuccess)
        exchange(a, b)
        listOf(a, b).forEach { phone ->
            val state = phone.view(id).replayed.state as RatherState
            assertEquals(1, state.round)
            assertEquals(1, state.pick(0, 0))
            assertEquals(1, state.pick(0, 1))
        }
        assertEquals(a.view(id).replayed.hash.toList(), b.view(id).replayed.hash.toList())
        // The revealed round's opening stays, marked, as this phone's record that it revealed (ADR-099).
        val kept = a.openings.openings.single()
        assertTrue(kept.revealed && kept.round == 0 && kept.game == id)
        assertNull(a.board().pendingPick(a.view(id)))
    }

    @Test
    fun `a whole would-you-rather game finishes with the same result on both phones`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = b.games.begin(WouldYouRather.kind).value()
        exchange(a, b)
        repeat(WouldYouRather.ROUNDS) { round ->
            assertTrue(a.games.pick(id, round % 2).isSuccess)
            assertTrue(b.games.pick(id, 0).isSuccess)
            exchange(a, b)
        }
        val onA = a.view(id).replayed.state as RatherState
        val onB = b.view(id).replayed.state as RatherState
        assertTrue(onA.finished && onB.finished)
        assertEquals(3, onA.matches)
        assertEquals(onA.canonical().toList(), onB.canonical().toList())
        assertEquals(GameStatus.RatherDone, GameStatus.of(a.view(id)))
        assertFalse(a.view(id).replayed.troubled)
    }

    @Test
    fun `concurrent rematches settle on one, and the other person begins`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = a.games.begin(TicTacToe.kind).value()
        exchange(a, b)
        listOf(a to 0, b to 4, a to 1, b to 5, a to 2).forEach { (phone, cell) ->
            assertTrue(phone.games.place(id, cell).isSuccess)
            exchange(a, b)
        }
        wire.disconnect()
        val fromA = a.games.rematch(id).value()
        val fromB = b.games.rematch(id).value()
        assertFalse(fromA == fromB)
        wire.connect()
        exchange(a, b)
        val winner = minOf(fromA, fromB)
        assertEquals(winner, a.view(id).rematch)
        assertEquals(winner, b.view(id).rematch)
        assertEquals(winner, a.games.rematch(id).value())
        listOf(a, b).forEach { phone ->
            assertEquals(1, phone.board().games.count { it.rematchOf == id })
            assertNull(phone.board().game(maxOf(fromA, fromB)))
        }
        // A began the first game, so B begins the rematch, on both phones.
        val rematchOnB = b.view(winner)
        assertEquals(GameStatus.YourTurn, GameStatus.of(rematchOnB))
        assertEquals(GameStatus.TheirTurn, GameStatus.of(a.view(winner)))
        // The losing rematch was removed by its creator.
        assertTrue(a.store.visible(GameCollection.id.text).none { it.item == maxOf(fromA, fromB).text })
    }

    @Test
    fun `leaving removes the game and its moves on both phones`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = a.games.begin(TicTacToe.kind).value()
        exchange(a, b)
        assertTrue(a.games.place(id, 4).isSuccess)
        exchange(a, b)
        assertTrue(b.games.leave(id).isSuccess)
        exchange(a, b)
        assertNull(a.board().game(id))
        assertTrue(a.store.visible(GameCollection.id.text).isEmpty())
        assertTrue(b.store.visible(GameCollection.id.text).isEmpty())
    }

    @Test
    fun `unfinished games are bounded`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        repeat(GameTables.MAX_ACTIVE) { assertTrue(a.games.begin(TicTacToe.kind).isSuccess) }
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, a.games.begin(WouldYouRather.kind).code())
        exchange(a, b)
        assertFalse(b.board().canStart)
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, b.games.begin(TicTacToe.kind).code())
        assertEquals(ErrorCode.PROTOCOL_UNKNOWN_TYPE, GamePhone(2, this, SEED + 2).games.begin(9).code())
    }

    @Test
    fun `nothing is shown or written behind the lock`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        a.games.begin(TicTacToe.kind).value()
        exchange(a, b)
        a.shown.value = false
        assertEquals(ErrorCode.STORAGE_LOCKED, a.games.refresh().code())
        assertNull(a.games.board.value)
        assertEquals(ErrorCode.STORAGE_LOCKED, a.games.begin(TicTacToe.kind).code())
    }

    private companion object {
        const val SEED = 77L
    }
}
