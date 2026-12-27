package nook.core.games

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * "Two truths and a lie" (ADR-120): tellers alternate; the guess waits for the commitment and all three statements;
 * the reveal waits for the guess and must open the commitment (moving the lie after the guess is cheating, refused and
 * shown as troubled); statements are bounded, strict UTF-8 and safe text; only the right person may act; the lie is
 * never in any payload before the guess; random input never throws.
 */
class TwoTruthsTest {
    private val game = ByteArray(16) { (it + 3).toByte() }
    private val setup = setupOf(first = 0, params = TwoTruths.params(TwoTruths.ROUNDS), game = game)
    private val random = Random(19)
    private val lines = listOf("I have met a famous chef", "I can juggle three oranges", "I once slept in a tent")

    private class Opening(val nonce: ByteArray, val lie: Int)

    /** The teller's commitment and three statements, as the app writes them: one change, one basis. */
    private fun tell(view: TestGame, slot: Int, round: Int, lie: Int, statements: List<String> = lines): Opening {
        val nonce = random.nextBytes(CommitReveal.NONCE_SIZE)
        val commitment = CommitReveal.commitment(TwoTruths.context(game, round, slot), nonce, TwoTruths.secret(lie))
        val now = view.replayed()
        val payloads = listOf(TwoTruths.commitPayload(round, commitment)) +
            statements.mapIndexed { i, text -> TwoTruths.statementPayload(round, i, text) }
        payloads.forEach { view.log += LoggedMove(random.nextBytes(TestGame.KEY), slot, now.count, now.hash, it) }
        return Opening(nonce, lie)
    }

    private fun reveal(view: TestGame, slot: Int, round: Int, opening: Opening): LoggedMove =
        view.write(slot, TwoTruths.revealPayload(round, opening.nonce, TwoTruths.secret(opening.lie)))

    private fun state(view: TestGame): TruthsState = view.replayed().state as TruthsState

    private fun error(view: TestGame, move: LoggedMove): MoveError? =
        view.replayed().rejected.firstOrNull { it.key.contentEquals(move.key) }?.error

    @Test
    fun `an honest game alternates tellers and counts found lies`() {
        val view = TestGame(TwoTruths, setup)
        assertTrue(TwoTruths.canAct(state(view), 0))
        assertFalse(TwoTruths.canAct(state(view), 1))
        val first = tell(view, 0, 0, lie = 2)
        assertTrue(state(view).told)
        assertEquals(lines[1], state(view).statement(0, 1))
        assertTrue(TwoTruths.canAct(state(view), 1))
        view.write(1, TwoTruths.guessPayload(0, 2))
        assertTrue(TwoTruths.revealDue(state(view), 0))
        assertFalse(TwoTruths.revealDue(state(view), 1))
        reveal(view, 0, 0, first)
        assertEquals(1, state(view).round)
        assertEquals(1, state(view).teller())
        val second = tell(view, 1, 1, lie = 0)
        view.write(0, TwoTruths.guessPayload(1, 1))
        reveal(view, 1, 1, second)
        val end = state(view)
        assertTrue(end.finished)
        assertTrue(view.replayed().rejected.isEmpty())
        assertTrue(end.caught(0))
        assertFalse(end.caught(1))
        assertEquals(1, end.found(1))
        assertEquals(0, end.found(0))
        assertEquals(2, end.lie(0))
    }

    @Test
    fun `statements and commitment arrive in any order`() {
        val view = TestGame(TwoTruths, setup)
        tell(view, 0, 0, lie = 1)
        val reversed = GameReplay.replay(TwoTruths, setup, view.log.reversed())!!
        assertEquals(view.replayed().fingerprint(), reversed.fingerprint())
        assertTrue((reversed.state as TruthsState).told)
    }

    @Test
    fun `the guess waits for all three statements and the commitment`() {
        val view = TestGame(TwoTruths, setup)
        val now = view.replayed()
        val nonce = random.nextBytes(CommitReveal.NONCE_SIZE)
        val commitment = CommitReveal.commitment(TwoTruths.context(game, 0, 0), nonce, TwoTruths.secret(0))
        view.log += LoggedMove(random.nextBytes(16), 0, now.count, now.hash, TwoTruths.commitPayload(0, commitment))
        view.write(0, TwoTruths.statementPayload(0, 0, lines[0]))
        val early = view.write(1, TwoTruths.guessPayload(0, 0))
        assertEquals(MoveError.TooEarly, error(view, early))
        view.write(0, TwoTruths.statementPayload(0, 1, lines[1]))
        view.write(0, TwoTruths.statementPayload(0, 2, lines[2]))
        val late = view.write(1, TwoTruths.guessPayload(0, 1))
        assertEquals(null, error(view, late))
        assertEquals(1, state(view).guess())
    }

    @Test
    fun `no reveal before the guess, nor from an author who had not seen it`() {
        val view = TestGame(TwoTruths, setup)
        val opening = tell(view, 0, 0, lie = 1)
        val early = reveal(view, 0, 0, opening)
        view.write(1, TwoTruths.guessPayload(0, 0))
        assertEquals(MoveError.TooEarly, error(view, early))
        assertEquals(-1, state(view).lie(0))
    }

    @Test
    fun `cheating - moving the lie after the guess is refused and the game shows troubled`() {
        val view = TestGame(TwoTruths, setup)
        val opening = tell(view, 0, 0, lie = 1)
        view.write(1, TwoTruths.guessPayload(0, 1))
        // The guess was right: the teller now claims the lie was statement 3 instead.
        val moved = view.write(0, TwoTruths.revealPayload(0, opening.nonce, TwoTruths.secret(2)))
        assertEquals(MoveError.BadReveal, error(view, moved))
        assertTrue(view.replayed().troubled)
        assertEquals(0, state(view).round)
        assertEquals(-1, state(view).lie(0))
    }

    @Test
    fun `only the teller tells and reveals, only the guesser guesses, once each`() {
        val view = TestGame(TwoTruths, setup)
        val stolen = view.write(1, TwoTruths.statementPayload(0, 0, "Not mine to write"))
        assertEquals(MoveError.NotYourTurn, error(view, stolen))
        tell(view, 0, 0, lie = 0)
        val again = view.write(0, TwoTruths.statementPayload(0, 0, "A second first line"))
        assertEquals(MoveError.AlreadyDone, error(view, again))
        val selfGuess = view.write(0, TwoTruths.guessPayload(0, 0))
        assertEquals(MoveError.NotYourTurn, error(view, selfGuess))
        view.write(1, TwoTruths.guessPayload(0, 2))
        val second = view.write(1, TwoTruths.guessPayload(0, 1))
        assertEquals(MoveError.AlreadyDone, error(view, second))
        val wrongRound = view.write(1, TwoTruths.guessPayload(1, 1))
        assertEquals(MoveError.WrongRound, error(view, wrongRound))
    }

    @Test
    fun `statements are bounded, strict UTF-8 and safe text`() {
        assertTrue(TwoTruths.validStatement("I have seen a whale 🐋"))
        assertFalse(TwoTruths.validStatement(""))
        assertFalse(TwoTruths.validStatement(" padded "))
        assertFalse(TwoTruths.validStatement("a".repeat(TwoTruths.MAX_STATEMENT_BYTES + 1)))
        assertTrue(TwoTruths.validStatement("a".repeat(TwoTruths.MAX_STATEMENT_BYTES)))
        assertFalse(TwoTruths.validStatement("line\nbreak"))
        assertFalse(TwoTruths.validStatement("over\u202Eride"))
        // 16 emoji of 4 bytes each are 64 bytes: too long, although only 32 UTF-16 units.
        assertFalse(TwoTruths.validStatement("🐋".repeat(16)))
        // Invisible format characters are refused anywhere; a statement must show something.
        listOf("\u200B", "\u200E", "\u200F", "\u061C", "\uFEFF", "\u00AD", "\u2060", "\u3164").forEach { mark ->
            assertFalse(TwoTruths.validStatement("left${mark}right"))
        }
        assertFalse(TwoTruths.validStatement("\u200D"))
        assertFalse(TwoTruths.validStatement("\u2800"))
        assertFalse(TwoTruths.validStatement("\uFE0F\u200D\uFE0F"))
        // Emoji sequences with joiners and variation selectors, and non-Latin text, stay allowed.
        assertTrue(TwoTruths.validStatement("We \u2764\uFE0F \uD83D\uDC69\u200D\u2764\uFE0F\u200D\uD83D\uDC68"))
        assertTrue(TwoTruths.validStatement("मैंने हाथी देखा"))
        val view = TestGame(TwoTruths, setup)
        val invalidUtf8 = view.write(0, byteArrayOf(2, 0, 0, 0xC3.toByte(), 0x28))
        val empty = view.write(0, byteArrayOf(2, 0, 1))
        val control = view.write(0, byteArrayOf(2, 0, 2, 'a'.code.toByte(), 0x07))
        val badIndex = view.write(0, byteArrayOf(2, 0, 3, 'a'.code.toByte()))
        // A right-to-left mark (U+200F, UTF-8 E2 80 8F) inside an otherwise fine statement: refused by the reducer too.
        val rlm = view.write(0, byteArrayOf(2, 0, 0) + "a\u200Fb".toByteArray(Charsets.UTF_8))
        listOf(invalidUtf8, empty, control, badIndex, rlm).forEach {
            assertEquals(MoveError.Malformed, error(view, it))
        }
        assertTrue(runCatching { TwoTruths.statementPayload(0, 0, "x".repeat(61)) }.isFailure)
    }

    @Test
    fun `the lie is in no payload before the guess, and commitments do not depend on it`() {
        val nonce = ByteArray(CommitReveal.NONCE_SIZE) { 8 }
        val commits = (0 until TwoTruths.STATEMENTS).map { lie ->
            val context = TwoTruths.context(game, 0, 0)
            TwoTruths.commitPayload(0, CommitReveal.commitment(context, nonce, TwoTruths.secret(lie)))
        }
        assertEquals(setOf(SealedGame.COMMIT_SIZE), commits.map { it.size }.toSet())
        val view = TestGame(TwoTruths, setup)
        val opening = tell(view, 0, 0, lie = 2)
        view.log.forEach { move ->
            assertFalse(move.payload.hex().contains(opening.nonce.hex()))
            assertFalse(TwoTruths.isReveal(move.payload, 0))
        }
    }

    @Test
    fun `setups and bounds are enforced`() {
        assertNull(TwoTruths.initial(setupOf(params = ByteArray(0))))
        assertNull(TwoTruths.initial(setupOf(params = byteArrayOf(0))))
        assertNull(TwoTruths.initial(setupOf(params = byteArrayOf((TwoTruths.MAX_ROUNDS + 1).toByte()))))
        assertNull(TwoTruths.initial(setupOf(params = byteArrayOf(1, 1))))
        assertEquals(TwoTruths.MAX_ROUNDS * 6, TwoTruths.maxMoves)
        assertTrue(TwoTruths.statementPayload(0, 2, "a".repeat(TwoTruths.MAX_STATEMENT_BYTES)).size <= 64)
        // A full game at the maximum size fits the move bound with nothing to spare beyond it.
        val big = setupOf(params = TwoTruths.params(TwoTruths.MAX_ROUNDS), game = game)
        val view = TestGame(TwoTruths, big)
        repeat(TwoTruths.MAX_ROUNDS) { round ->
            val teller = round % 2
            val opening = tell(view, teller, round, lie = round % 3)
            view.write(1 - teller, TwoTruths.guessPayload(round, 0))
            reveal(view, teller, round, opening)
        }
        assertTrue(state(view).finished)
        assertEquals(TwoTruths.maxMoves, view.replayed().count)
        val extra = view.write(0, TwoTruths.guessPayload(0, 0))
        assertEquals(MoveError.TooMany, error(view, extra))
    }

    @Test
    fun `random move sequences never throw`() {
        val random = Random(23)
        repeat(RANDOM_GAMES) {
            val view = TestGame(TwoTruths, setup, random)
            repeat(random.nextInt(1, 30)) {
                val payload = when (random.nextInt(4)) {
                    0 -> TwoTruths.commitPayload(random.nextInt(2), random.nextBytes(CommitReveal.SIZE))
                    1 -> byteArrayOf(2, 0, random.nextInt(4).toByte()) + random.nextBytes(random.nextInt(0, 62))
                    2 -> byteArrayOf(3, random.nextInt(2).toByte(), random.nextInt(4).toByte())
                    else -> random.nextBytes(random.nextInt(0, TwoTruths.maxPayload + 1))
                }
                view.write(random.nextInt(2), payload)
            }
            val state = state(view)
            assertTrue(state.round in 0..state.rounds)
        }
    }

    private companion object {
        const val RANDOM_GAMES = 300
    }
}
