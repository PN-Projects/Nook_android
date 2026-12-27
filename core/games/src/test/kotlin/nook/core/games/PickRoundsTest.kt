package nook.core.games

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * "How well do you know me" and "On the same wavelength" (ADR-120): honest games score as expected; no reveal before
 * both commitments or from an author who had not seen both; a reveal that does not open its commitment (cheating) is
 * refused and makes replay troubled; malformed secrets and setups are refused; commitments do not depend on the
 * secret; random input never throws.
 */
class PickRoundsTest {
    private val game = ByteArray(16) { (it + 70).toByte() }
    private val cards = listOf(4, 9, 21)
    private val random = Random(11)

    private class Opening(val nonce: ByteArray, val secret: ByteArray)

    private fun setup(module: PickRounds) = setupOf(params = module.params(cards), game = game)

    private fun commit(view: TestGame, slot: Int, round: Int, secret: ByteArray): Opening {
        val module = view.module as PickRounds
        val nonce = random.nextBytes(CommitReveal.NONCE_SIZE)
        val commitment = CommitReveal.commitment(module.context(game, round, slot), nonce, secret)
        view.write(slot, module.commitPayload(round, commitment))
        return Opening(nonce, secret)
    }

    private fun reveal(view: TestGame, slot: Int, round: Int, opening: Opening): LoggedMove =
        view.write(slot, (view.module as PickRounds).revealPayload(round, opening.nonce, opening.secret))

    private fun state(view: TestGame): PickState = view.replayed().state as PickState

    @Test
    fun `an honest know-me game scores each person's right guesses`() {
        val view = TestGame(KnowMe, setup(KnowMe))
        // (self, guess) for A and B per round. A guesses B right in rounds 0 and 2; B guesses A right in round 1.
        val rounds = listOf((1 to 3) to (3 to 0), (0 to 2) to (1 to 0), (2 to 3) to (3 to 1))
        rounds.forEachIndexed { round, (a, b) ->
            val oa = commit(view, 0, round, KnowMe.secret(a.first, a.second))
            assertTrue(KnowMe.mayCommit(state(view), 1))
            assertFalse(KnowMe.revealDue(state(view), 0))
            val ob = commit(view, 1, round, KnowMe.secret(b.first, b.second))
            assertTrue(KnowMe.revealDue(state(view), 0) && KnowMe.revealDue(state(view), 1))
            assertEquals(-1, KnowMe.self(state(view), round, 0))
            reveal(view, 0, round, oa)
            reveal(view, 1, round, ob)
            assertEquals(a.first, KnowMe.self(state(view), round, 0))
            assertEquals(b.second, KnowMe.guess(state(view), round, 1))
        }
        val end = state(view)
        assertTrue(end.finished)
        assertTrue(view.replayed().rejected.isEmpty())
        assertEquals(2, KnowMe.score(end, 0))
        assertEquals(1, KnowMe.score(end, 1))
        assertTrue(KnowMe.right(end, 0, 0) && KnowMe.right(end, 1, 1) && !KnowMe.right(end, 1, 0))
        assertFalse(KnowMe.canAct(end, 0))
    }

    @Test
    fun `an honest wavelength game counts matches`() {
        val view = TestGame(Wavelength, setup(Wavelength))
        listOf(0 to 0, 3 to 1, 2 to 2).forEachIndexed { round, (a, b) ->
            val oa = commit(view, 0, round, Wavelength.secret(a))
            val ob = commit(view, 1, round, Wavelength.secret(b))
            reveal(view, 1, round, ob)
            reveal(view, 0, round, oa)
        }
        val end = state(view)
        assertTrue(end.finished)
        assertEquals(2, Wavelength.matches(end))
        assertEquals(3, Wavelength.pick(end, 1, 0))
    }

    @Test
    fun `no reveal before both commitments, nor from an author who had not seen both`() {
        listOf(KnowMe to KnowMe.secret(1, 1), Wavelength to Wavelength.secret(2)).forEach { (module, secret) ->
            val view = TestGame(module, setup(module))
            val oa = commit(view, 0, 0, secret)
            val early = reveal(view, 0, 0, oa)
            commit(view, 1, 0, secret)
            val replayed = view.replayed()
            assertEquals(MoveError.TooEarly, replayed.rejected.single { it.key.contentEquals(early.key) }.error)
            assertEquals(-1, state(view).value(0, 0))
        }
    }

    @Test
    fun `cheating - a reveal that does not open the commitment is refused and the game shows troubled`() {
        val view = TestGame(KnowMe, setup(KnowMe))
        val oa = commit(view, 0, 0, KnowMe.secret(1, 2))
        commit(view, 1, 0, KnowMe.secret(0, 0))
        // A changes its own answer after seeing nothing: the commitment does not open with the new secret.
        val changed = view.write(0, KnowMe.revealPayload(0, oa.nonce, KnowMe.secret(3, 2)))
        val replayed = view.replayed()
        assertEquals(MoveError.BadReveal, replayed.rejected.single { it.key.contentEquals(changed.key) }.error)
        assertTrue(replayed.troubled)
        assertEquals(-1, KnowMe.self(state(view), 0, 0))
        // A wrong nonce fails the same way.
        val wrongNonce = view.write(0, KnowMe.revealPayload(0, ByteArray(CommitReveal.NONCE_SIZE), oa.secret))
        val refused = view.replayed().rejected.single { it.key.contentEquals(wrongNonce.key) }
        assertEquals(MoveError.BadReveal, refused.error)
    }

    @Test
    fun `a commitment from another game kind never opens here`() {
        // The same nonce and secret committed under "Would you rather"'s context do not open a wavelength round.
        val view = TestGame(Wavelength, setup(Wavelength))
        val nonce = random.nextBytes(CommitReveal.NONCE_SIZE)
        val foreign = CommitReveal.commitment(WouldYouRather.context(game, 0, 0), nonce, byteArrayOf(1))
        view.write(0, Wavelength.commitPayload(0, foreign))
        commit(view, 1, 0, Wavelength.secret(0))
        val reveal = view.write(0, Wavelength.revealPayload(0, nonce, Wavelength.secret(1)))
        assertEquals(MoveError.BadReveal, view.replayed().rejected.single { it.key.contentEquals(reveal.key) }.error)
    }

    @Test
    fun `secrets out of range, wrong sizes, rounds and duplicates are refused`() {
        val view = TestGame(KnowMe, setup(KnowMe))
        assertFalse(KnowMe.validSecret(byteArrayOf(4, 0)))
        assertFalse(KnowMe.validSecret(byteArrayOf(1)))
        assertFalse(Wavelength.validSecret(byteArrayOf(-1)))
        val oa = commit(view, 0, 0, KnowMe.secret(0, 0))
        val second = commit(view, 0, 0, KnowMe.secret(1, 1))
        commit(view, 1, 0, KnowMe.secret(0, 0))
        val wrongRound = view.write(0, KnowMe.commitPayload(1, ByteArray(CommitReveal.SIZE)))
        val short = view.write(0, byteArrayOf(2, 0) + oa.nonce + byteArrayOf(0))
        val outOfRange = view.write(0, byteArrayOf(2, 0) + oa.nonce + byteArrayOf(0, 9))
        val junk = view.write(1, byteArrayOf(7))
        val errors = view.replayed().rejected.associate { it.key.hex() to it.error }
        assertEquals(MoveError.WrongRound, errors[wrongRound.key.hex()])
        assertEquals(MoveError.Malformed, errors[short.key.hex()])
        assertEquals(MoveError.Malformed, errors[outOfRange.key.hex()])
        assertEquals(MoveError.Malformed, errors[junk.key.hex()])
        assertTrue(second.secret.isNotEmpty())
        assertEquals(1, view.replayed().rejected.count { it.error == MoveError.AlreadyDone })
    }

    @Test
    fun `setups are validated`() {
        assertNull(KnowMe.initial(setupOf(params = ByteArray(0))))
        assertNull(KnowMe.initial(setupOf(params = byteArrayOf(0, 1, 0, 1))))
        assertNull(Wavelength.initial(setupOf(params = byteArrayOf(0, 0))))
        val tooMany = ByteArray(2 * (PickRounds.MAX_ROUNDS + 1)) { if (it % 2 == 0) 0 else (it / 2 + 1).toByte() }
        assertNull(Wavelength.initial(setupOf(params = tooMany)))
        assertTrue(runCatching { KnowMe.params(List(PickRounds.MAX_ROUNDS + 1) { it + 1 }) }.isFailure)
        assertEquals(3, (KnowMe.initial(setup(KnowMe)) as PickState).rounds)
    }

    @Test
    fun `a commitment does not depend on the secret in size, and never carries the nonce`() {
        val nonce = ByteArray(CommitReveal.NONCE_SIZE) { 3 }
        val payloads = (0 until PickRounds.OPTIONS).flatMap { self ->
            (0 until PickRounds.OPTIONS).map { guess ->
                val commitment = CommitReveal.commitment(KnowMe.context(game, 0, 0), nonce, KnowMe.secret(self, guess))
                KnowMe.commitPayload(0, commitment)
            }
        } + Wavelength.commitPayload(0, CommitReveal.commitment(Wavelength.context(game, 0, 0), nonce, byteArrayOf(2)))
        assertEquals(setOf(SealedGame.COMMIT_SIZE), payloads.map { it.size }.toSet())
        assertEquals(payloads.size, payloads.map { it.hex() }.toSet().size)
        assertTrue(payloads.none { it.hex().contains(nonce.hex()) })
    }

    @Test
    fun `the move log is bounded`() {
        val view = TestGame(Wavelength, setup(Wavelength))
        assertEquals(PickRounds.MAX_ROUNDS * 4, Wavelength.maxMoves)
        assertEquals(2 + CommitReveal.NONCE_SIZE + 2, KnowMe.maxPayload)
        // An oversized payload is refused before the reducer.
        val oversized = view.write(0, ByteArray(KnowMe.maxPayload + 1) { 1 })
        assertEquals(MoveError.Malformed, view.replayed().rejected.single { it.key.contentEquals(oversized.key) }.error)
    }

    @Test
    fun `random move sequences never throw`() {
        val random = Random(5)
        listOf(KnowMe, Wavelength).forEach { module ->
            repeat(RANDOM_GAMES) {
                val view = TestGame(module, setup(module), random)
                repeat(random.nextInt(1, 30)) {
                    val slot = random.nextInt(3)
                    val payload = when (random.nextInt(3)) {
                        0 -> module.commitPayload(random.nextInt(3), random.nextBytes(CommitReveal.SIZE))
                        1 -> byteArrayOf(2, random.nextInt(3).toByte()) + random.nextBytes(32 + module.width)
                        else -> random.nextBytes(random.nextInt(0, module.maxPayload + 1))
                    }
                    view.write(slot, payload)
                }
                val state = state(view)
                assertTrue(state.round in 0..state.rounds)
            }
        }
    }

    private companion object {
        const val RANDOM_GAMES = 200
    }
}
