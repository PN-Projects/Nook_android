package nook.feature.play.games

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.games.CommitReveal
import nook.core.games.RatherState
import nook.core.games.TicTacToe
import nook.core.games.WouldYouRather
import nook.core.protocol.chat.MessageId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A modified partner build against the games (ADR-099): removing this phone's reveal and rewriting its own commitment
 * never makes this phone reveal a second time and shows the game as troubled; a troubled game fails closed (no reveal,
 * no move, no pick); headers this build cannot show still hold the bound on games and never cost a live opening.
 */
class GamesTamperTest {
    private fun TestScope.phones(): Triple<GamePhone, GamePhone, GameWire> {
        val a = GamePhone(rank = 0, test = this, seed = SEED)
        val b = GamePhone(rank = 1, test = this, seed = SEED + 1)
        return Triple(a, b, GameWire(a, b))
    }

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    /** Writes [payload] as a move of [game] on [phone] directly through the engine, as a modified build would. */
    private suspend fun GamePhone.forge(game: MessageId, payload: ByteArray, id: MessageId = engine.newItemId()) {
        val view = view(game)
        val value = GameMoveValue(game, view.me, view.replayed.count, view.replayed.hash, payload)
        assertTrue(
            engine.change(GameCollection.id) {
                add(id, GameCollection.ITEM_MOVE)
                setValue(id, GameCodec.encodeMove(value))
            }.isSuccess,
        )
    }

    /** A commitment for [pick] in [round] of [game] as [phone]'s slot, with a fixed [nonce]. */
    private fun GamePhone.commitment(game: MessageId, round: Int, nonce: ByteArray, pick: Int): ByteArray {
        val view = view(game)
        val context = WouldYouRather.context(view.setup.game, round, view.me)
        return WouldYouRather.commitPayload(round, CommitReveal.commitment(context, nonce, WouldYouRather.secret(pick)))
    }

    /** The move items on this phone whose value is a reveal for [round], with whether the partner wrote them. */
    private suspend fun GamePhone.reveals(round: Int): List<Pair<MessageId, Boolean>> =
        engine.items(GameCollection.id, GameTables.MAX_READ).first()
            .filter { it.type == GameCollection.ITEM_MOVE }
            .mapNotNull { item ->
                val move = item.value?.let(GameCodec::decodeMove) ?: return@mapNotNull null
                if (move.payload.isReveal(round)) item.id to item.valueByPartner else null
            }

    /** Reveal items this phone wrote that are present now. */
    private suspend fun GamePhone.ownReveals(round: Int): Int = reveals(round).count { !it.second }

    @Test
    fun `a removed reveal and a rewritten commitment never make this phone reveal again`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = a.games.begin(WouldYouRather.kind).value()
        exchange(a, b)
        assertTrue(a.games.pick(id, 1).isSuccess)
        exchange(a, b)
        // B's modified build commits without keeping an opening in its Games layer (so it never reveals on its own).
        val nonceB = ByteArray(CommitReveal.NONCE_SIZE) { 9 }
        val commitB = b.engine.newItemId()
        b.forge(id, b.commitment(id, 0, nonceB, 0), commitB)
        exchange(a, b)
        // A revealed once, as both had committed; B learns A's pick.
        assertEquals(1, a.ownReveals(0))
        assertTrue(a.openings.openings.single().revealed)
        val revealOnB = b.reveals(0).single { it.second }.first
        assertEquals(1, (b.view(id).replayed.state as RatherState).pick(0, 0))
        // B removes A's reveal and rewrites its own commitment to the pick it now wants.
        val original = b.moves().single { it.slot == 1 && it.payload.isCommit(0) }
        val rewritten = GameMoveValue(id, 1, original.basis, original.parent, b.commitment(id, 0, nonceB, 1))
        assertTrue(
            b.engine.change(GameCollection.id) {
                remove(revealOnB)
                setValue(commitB, GameCodec.encodeMove(rewritten))
            }.isSuccess,
        )
        exchange(a, b)
        // Every remaining move replays cleanly on A, yet A never writes a second reveal and stops the game.
        val onA = a.view(id)
        assertFalse(onA.replayed.troubled)
        assertTrue(onA.tampered)
        assertEquals(0, a.ownReveals(0))
        assertTrue(a.reveals(0).isEmpty())
        assertEquals(GameStatus.Troubled, GameStatus.of(onA))
        assertEquals(ErrorCode.PEER_STATE_DIVERGED, a.games.pick(id, 0).code())
        // B now reveals its new pick: A's game stays stopped, and A's opening is kept as the record.
        b.forge(id, WouldYouRather.revealPayload(0, nonceB, 1))
        exchange(a, b)
        assertEquals(GameStatus.Troubled, GameStatus.of(a.view(id)))
        assertEquals(0, a.ownReveals(0))
        assertTrue(a.openings.openings.single().revealed)
    }

    @Test
    fun `a troubled would-you-rather game never writes a reveal`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = a.games.begin(WouldYouRather.kind).value()
        exchange(a, b)
        assertTrue(a.games.pick(id, 1).isSuccess)
        exchange(a, b)
        // A malformed move (a commit for a round not in play) makes replay refuse it on both phones.
        b.forge(id, b.commitment(id, 3, ByteArray(CommitReveal.NONCE_SIZE) { 4 }, 0))
        exchange(a, b)
        assertTrue(a.view(id).troubled)
        // Then B commits for the round: both commitments are in, but A, troubled, keeps its pick to itself.
        b.forge(id, b.commitment(id, 0, ByteArray(CommitReveal.NONCE_SIZE) { 5 }, 0))
        exchange(a, b)
        val state = a.view(id).replayed.state as RatherState
        assertTrue(state.committed(0) && state.committed(1))
        assertEquals(0, a.ownReveals(0))
        assertTrue(a.moves().none { it.payload.isReveal(0) })
        assertFalse(wire.sent.any { it.contains(a.openings.openings.single().nonce) })
        assertEquals(GameStatus.Troubled, GameStatus.of(a.view(id)))
    }

    @Test
    fun `a troubled tic-tac-toe game refuses moves`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = a.games.begin(TicTacToe.kind).value()
        exchange(a, b)
        // B writes out of turn: refused on both phones, and the game stops.
        b.forge(id, TicTacToe.move(4))
        exchange(a, b)
        assertTrue(a.view(id).replayed.troubled)
        val before = a.store.allOps(GameCollection.id.text).size
        assertEquals(ErrorCode.PEER_STATE_DIVERGED, a.games.place(id, 0).code())
        assertEquals(before, a.store.allOps(GameCollection.id.text).size)
        // Ending it still works.
        assertTrue(a.games.leave(id).isSuccess)
    }

    @Test
    fun `headers this build cannot show hold the bound and never cost a live opening`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = a.games.begin(WouldYouRather.kind).value()
        exchange(a, b)
        assertTrue(a.games.pick(id, 0).isSuccess)
        exchange(a, b)
        // A newer (or modified) build adds headers of a kind this one lacks, as many as the bound on games.
        val unknown = GameCodec.encodeHeader(GameHeader(UNKNOWN_KIND, 0, null, ByteArray(0)))
        repeat(GameTables.MAX_GAMES / BATCH) {
            assertTrue(
                b.engine.change(GameCollection.id) {
                    repeat(BATCH) {
                        val header = b.engine.newItemId()
                        add(header, GameCollection.ITEM_HEADER)
                        setValue(header, unknown)
                    }
                }.isSuccess,
            )
        }
        exchange(a, b)
        val board = a.board()
        assertTrue(board.table.windowed)
        assertFalse(board.canStart)
        assertEquals(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED, a.games.begin(TicTacToe.kind).code())
        // A's game fell outside the window of the newest headers, but its unrevealed opening is kept.
        val opening = a.openings.openings.single()
        assertEquals(id, opening.game)
        assertFalse(opening.revealed)
        assertTrue(id in a.board().table.headerIds)
    }

    private companion object {
        const val SEED = 91L
        const val UNKNOWN_KIND = 200
        const val BATCH = 16
    }
}
