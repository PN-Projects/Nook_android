package nook.core.games

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Replay of the ADR-120 games: a property over random games (honest play mixed with out-of-turn, repeated, early and
 * junk moves) that any delivery order, with duplicates, gives the same state, hash, accepted moves and refusals; and
 * two phones that play apart (each with only its own moves) converge once they exchange logs.
 */
class MoreGamesReplayTest {
    private val cards = listOf(2, 5, 8, 13, 21)

    /** Openings this test player keeps, by (round, slot). */
    private class Secrets {
        val byRoundSlot = HashMap<Pair<Int, Int>, Pair<ByteArray, ByteArray>>()
    }

    /** One honest or noisy step of a [PickRounds] game on [view]. */
    private fun pickStep(view: TestGame, module: PickRounds, secrets: Secrets, random: Random) {
        val state = view.replayed().state as PickState
        val slot = random.nextInt(2)
        val noisy = random.nextInt(6) == 0
        when {
            !noisy && module.mayCommit(state, slot) -> {
                val nonce = random.nextBytes(CommitReveal.NONCE_SIZE)
                val secret = ByteArray(module.width) { random.nextInt(PickRounds.OPTIONS).toByte() }
                val context = module.context(view.setup.game, state.round, slot)
                secrets.byRoundSlot[state.round to slot] = nonce to secret
                view.write(slot, module.commitPayload(state.round, CommitReveal.commitment(context, nonce, secret)))
            }
            // A noise commitment may have been accepted: this player then has no opening and writes noise.
            !noisy && module.revealDue(state, slot) && (state.round to slot) in secrets.byRoundSlot -> {
                val (nonce, secret) = secrets.byRoundSlot.getValue(state.round to slot)
                view.write(slot, module.revealPayload(state.round, nonce, secret))
            }
            else -> view.write(slot, noise(random, module.maxPayload))
        }
    }

    /** One honest or noisy step of a "Two truths and a lie" game on [view]. */
    private fun truthsStep(view: TestGame, secrets: Secrets, random: Random) {
        val state = view.replayed().state as TruthsState
        val slot = random.nextInt(2)
        val noisy = random.nextInt(6) == 0
        val round = state.round
        when {
            noisy || state.finished -> view.write(slot, noise(random, TwoTruths.maxPayload))
            TwoTruths.mayCommit(state, slot) -> {
                val nonce = random.nextBytes(CommitReveal.NONCE_SIZE)
                val secret = TwoTruths.secret(random.nextInt(TwoTruths.STATEMENTS))
                secrets.byRoundSlot[round to slot] = nonce to secret
                val commitment = CommitReveal.commitment(TwoTruths.context(view.setup.game, round, slot), nonce, secret)
                view.write(slot, TwoTruths.commitPayload(round, commitment))
                repeat(TwoTruths.STATEMENTS) {
                    view.write(slot, TwoTruths.statementPayload(round, it, "Line ${it + 1}"))
                }
            }
            slot != state.teller() && state.told && state.guess() < 0 ->
                view.write(slot, TwoTruths.guessPayload(round, random.nextInt(TwoTruths.STATEMENTS)))
            TwoTruths.revealDue(state, slot) && (round to slot) in secrets.byRoundSlot -> {
                val (nonce, secret) = secrets.byRoundSlot.getValue(round to slot)
                view.write(slot, TwoTruths.revealPayload(round, nonce, secret))
            }
            else -> view.write(slot, TwoTruths.guessPayload(round, 0))
        }
    }

    private fun noise(random: Random, max: Int): ByteArray = when (random.nextInt(3)) {
        0 -> random.nextBytes(random.nextInt(1, max + 1))
        1 -> byteArrayOf(1, random.nextInt(3).toByte()) + random.nextBytes(CommitReveal.SIZE)
        else -> byteArrayOf(2, 0) + random.nextBytes(random.nextInt(CommitReveal.NONCE_SIZE + 2))
    }

    private fun randomGame(random: Random, kind: Int): TestGame {
        val first = random.nextInt(2)
        val game = random.nextBytes(GameSetup.GAME_SIZE)
        val secrets = Secrets()
        return when (kind) {
            TwoTruths.kind -> {
                val view = TestGame(TwoTruths, setupOf(first, TwoTruths.params(TwoTruths.ROUNDS), game), random)
                repeat(random.nextInt(4, 30)) { truthsStep(view, secrets, random) }
                view
            }
            else -> {
                val module = GameRegistry.standard[kind] as PickRounds
                val view = TestGame(module, setupOf(first, module.params(cards), game), random)
                repeat(random.nextInt(4, 60)) { pickStep(view, module, secrets, random) }
                view
            }
        }
    }

    @Test
    fun `property - any delivery order with duplicates gives the same state on every phone`() {
        val random = Random(SEED)
        listOf(KnowMe.kind, TwoTruths.kind, Wavelength.kind).forEach { kind ->
            var finished = 0
            repeat(GAMES) {
                val view = randomGame(random, kind)
                val reference = view.replayed()
                if (reference.state.finished) finished++
                repeat(REPLICAS) {
                    val delivered = view.log.flatMap { move -> List(1 + random.nextInt(3)) { move } }.shuffled(random)
                    val replica = GameReplay.replay(view.module, view.setup, delivered)!!
                    assertEquals(reference.fingerprint(), replica.fingerprint())
                }
            }
            // The generator reaches the end of real games, so the property covers whole games, not just openings.
            assertTrue("kind $kind finished $finished", finished > 0)
        }
    }

    @Test
    fun `two phones playing apart converge once they exchange their moves`() {
        val random = Random(SEED + 1)
        val game = random.nextBytes(GameSetup.GAME_SIZE)
        val setup = setupOf(0, Wavelength.params(cards.take(1)), game)
        val onA = TestGame(Wavelength, setup, random)
        val onB = TestGame(Wavelength, setup, random)
        // Both commit while apart: each phone has only its own commitment, written on the empty game.
        val nonceA = random.nextBytes(CommitReveal.NONCE_SIZE)
        val nonceB = random.nextBytes(CommitReveal.NONCE_SIZE)
        val commitA = CommitReveal.commitment(Wavelength.context(game, 0, 0), nonceA, Wavelength.secret(1))
        val commitB = CommitReveal.commitment(Wavelength.context(game, 0, 1), nonceB, Wavelength.secret(1))
        onA.write(0, Wavelength.commitPayload(0, commitA))
        onB.write(1, Wavelength.commitPayload(0, commitB))
        // They meet: each takes the other's moves; both see both commitments and reveal.
        onA.log += onB.log
        onB.log.clear()
        onB.log += onA.log
        assertEquals(onA.replayed().fingerprint(), onB.replayed().fingerprint())
        onA.write(0, Wavelength.revealPayload(0, nonceA, Wavelength.secret(1)))
        onB.write(1, Wavelength.revealPayload(0, nonceB, Wavelength.secret(1)))
        val union = (onA.log + onB.log).distinctBy { it.key.hex() }
        val a = GameReplay.replay(Wavelength, setup, union)!!
        val b = GameReplay.replay(Wavelength, setup, union.reversed())!!
        assertEquals(a.fingerprint(), b.fingerprint())
        assertTrue(a.state.finished)
        assertEquals(1, Wavelength.matches(a.state as PickState))
        assertTrue(a.rejected.isEmpty())
    }

    private companion object {
        const val SEED = 120L
        const val GAMES = 150
        const val REPLICAS = 3
    }
}
