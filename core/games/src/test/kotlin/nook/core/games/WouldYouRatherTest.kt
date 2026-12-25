package nook.core.games

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * "Would you rather" (FR-FUN-4, ADR-099): an honest game through the replay, commit-reveal rules (no reveal before
 * both commitments, none from an author who had not seen both, none that fails to open), setup validation, and the
 * no-leak property: a commitment's bytes and size never depend on the pick.
 */
class WouldYouRatherTest {
    private val game = ByteArray(16) { (it + 40).toByte() }
    private val cards = listOf(3, 17, 42)
    private val setup = setupOf(params = WouldYouRather.params(cards), game = game)
    private val random = Random(7)

    private class Opening(val nonce: ByteArray, val pick: Int)

    private fun commit(view: TestGame, slot: Int, round: Int, pick: Int): Opening {
        val nonce = random.nextBytes(CommitReveal.NONCE_SIZE)
        val commitment =
            CommitReveal.commitment(WouldYouRather.context(game, round, slot), nonce, WouldYouRather.secret(pick))
        view.write(slot, WouldYouRather.commitPayload(round, commitment))
        return Opening(nonce, pick)
    }

    private fun reveal(view: TestGame, slot: Int, round: Int, opening: Opening): LoggedMove =
        view.write(slot, WouldYouRather.revealPayload(round, opening.nonce, opening.pick))

    private fun state(view: TestGame): RatherState = view.replayed().state as RatherState

    @Test
    fun `an honest game reveals both picks round by round`() {
        val view = TestGame(WouldYouRather, setup)
        val picks = listOf(0 to 1, 1 to 1, 0 to 0)
        picks.forEachIndexed { round, (a, b) ->
            assertTrue(WouldYouRather.canAct(state(view), 0))
            val oa = commit(view, 0, round, a)
            val ob = commit(view, 1, round, b)
            assertEquals(-1, state(view).pick(round, 0))
            reveal(view, 0, round, oa)
            reveal(view, 1, round, ob)
            assertEquals(a, state(view).pick(round, 0))
            assertEquals(b, state(view).pick(round, 1))
        }
        val end = state(view)
        assertTrue(end.finished)
        assertEquals(2, end.matches)
        assertTrue(view.replayed().rejected.isEmpty())
        assertFalse(WouldYouRather.canAct(end, 0))
    }

    @Test
    fun `no reveal is accepted before both have committed`() {
        val view = TestGame(WouldYouRather, setup)
        val oa = commit(view, 0, 0, 1)
        val early = reveal(view, 0, 0, oa)
        val replayed = view.replayed()
        assertEquals(MoveError.TooEarly, replayed.rejected.single { it.key.contentEquals(early.key) }.error)
        assertEquals(-1, state(view).pick(0, 0))
    }

    @Test
    fun `a reveal from an author who had not seen both commitments is refused even once both are in`() {
        val view = TestGame(WouldYouRather, setup)
        val oa = commit(view, 0, 0, 1)
        // Written on a view with only its own commitment (basis 1), the reveal leaked before the partner committed.
        val leaked = reveal(view, 0, 0, oa)
        commit(view, 1, 0, 0)
        val replayed = view.replayed()
        assertEquals(MoveError.TooEarly, replayed.rejected.single { it.key.contentEquals(leaked.key) }.error)
        assertEquals(-1, state(view).pick(0, 0))
    }

    @Test
    fun `a reveal that does not open the commitment is refused`() {
        val view = TestGame(WouldYouRather, setup)
        val oa = commit(view, 0, 0, 1)
        commit(view, 1, 0, 0)
        val changed = reveal(view, 0, 0, Opening(oa.nonce, 0))
        val forged = reveal(view, 0, 0, Opening(ByteArray(CommitReveal.NONCE_SIZE), 1))
        val rejected = view.replayed().rejected
        assertEquals(MoveError.BadReveal, rejected.single { it.key.contentEquals(changed.key) }.error)
        assertEquals(MoveError.BadReveal, rejected.single { it.key.contentEquals(forged.key) }.error)
        // The honest opening still works afterwards.
        reveal(view, 0, 0, oa)
        assertEquals(1, state(view).pick(0, 0))
    }

    @Test
    fun `a second commitment, the wrong round and malformed payloads are refused`() {
        val view = TestGame(WouldYouRather, setup)
        commit(view, 0, 0, 1)
        val again = commit(view, 0, 0, 0).let { view.log.last() }
        val wrongRound = commit(view, 1, 1, 0).let { view.log.last() }
        val junk = view.write(1, byteArrayOf(9, 0))
        val short = view.write(1, byteArrayOf(1, 0, 1))
        val errors = view.replayed().rejected.associate { it.key.hex() to it.error }
        assertEquals(MoveError.AlreadyDone, errors[again.key.hex()])
        assertEquals(MoveError.WrongRound, errors[wrongRound.key.hex()])
        assertEquals(MoveError.Malformed, errors[junk.key.hex()])
        assertEquals(MoveError.Malformed, errors[short.key.hex()])
    }

    @Test
    fun `setups are validated`() {
        assertNotNull(WouldYouRather.initial(setup))
        assertNull(WouldYouRather.initial(setupOf(params = ByteArray(0))))
        assertNull(WouldYouRather.initial(setupOf(params = byteArrayOf(0, 1, 0))))
        assertNull(WouldYouRather.initial(setupOf(params = byteArrayOf(0, 0))))
        assertNull(WouldYouRather.initial(setupOf(params = byteArrayOf(0, 5, 0, 5))))
        assertNull(WouldYouRather.initial(setupOf(params = ByteArray(2 * (WouldYouRather.MAX_ROUNDS + 1)) { 1 })))
    }

    @Test
    fun `a commitment does not depend on the pick in size and is unlinkable without the nonce`() {
        val context = WouldYouRather.context(game, 0, 0)
        val sizes = mutableSetOf<Int>()
        val seen = mutableSetOf<String>()
        repeat(200) {
            val pick = it % 2
            val commitment =
                CommitReveal.commitment(context, random.nextBytes(CommitReveal.NONCE_SIZE), WouldYouRather.secret(pick))
            val payload = WouldYouRather.commitPayload(0, commitment)
            sizes += payload.size
            // Never contains the pick in the clear beyond the fixed header, and never repeats.
            assertTrue(seen.add(commitment.hex()))
        }
        assertEquals(setOf(2 + CommitReveal.SIZE), sizes)
    }

    @Test
    fun `random move sequences never throw`() {
        val r = Random(SEED)
        repeat(1000) {
            var state: GameState = WouldYouRather.initial(setup)!!
            repeat(r.nextInt(20)) { at ->
                val payload = when (r.nextInt(3)) {
                    0 -> WouldYouRather.commitPayload(r.nextInt(3), r.nextBytes(CommitReveal.SIZE))
                    1 -> WouldYouRather.revealPayload(r.nextInt(3), r.nextBytes(CommitReveal.NONCE_SIZE), r.nextInt(2))
                    else -> r.nextBytes(r.nextInt(40))
                }
                val result = WouldYouRather.reduce(state, GameMove(r.nextInt(2), r.nextInt(at + 1), at, payload))
                if (result is Step.Applied) state = result.state
            }
            val rather = state as RatherState
            assertTrue(rather.round in 0..rather.rounds)
        }
    }

    private companion object {
        const val SEED = 5L
    }
}
