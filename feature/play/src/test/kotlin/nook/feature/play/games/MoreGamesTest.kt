package nook.feature.play.games

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.games.CommitReveal
import nook.core.games.GameReplay
import nook.core.games.GameSetup
import nook.core.games.KnowMe
import nook.core.games.MoveError
import nook.core.games.PickRounds
import nook.core.games.PickState
import nook.core.games.SealedGame
import nook.core.games.TruthsState
import nook.core.games.TwoTruths
import nook.core.games.Wavelength
import nook.core.protocol.chat.MessageId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * The ADR-120 games between two phones over the shared collections engine: whole games of "How well do you know me",
 * "On the same wavelength" and "Two truths and a lie" end identically on both phones; no hidden answer or lie leaks
 * before the partner has committed or guessed (every payload either phone sent is inspected for the nonce, and no
 * reveal exists before); a reveal that does not open its commitment stops the game visibly on both phones; only the
 * right person can act; the decks are needed to start; the openings row of the previous version still reads.
 */
class MoreGamesTest {
    private fun TestScope.phones(): Triple<GamePhone, GamePhone, GameWire> {
        val a = GamePhone(rank = 0, test = this, seed = SEED)
        val b = GamePhone(rank = 1, test = this, seed = SEED + 1)
        return Triple(a, b, GameWire(a, b))
    }

    private fun Outcome<*>.code(): ErrorCode? = (this as? Outcome.Failure)?.error?.code

    /** Writes [payload] as a move of [game] on [phone] directly through the engine, as a modified build would. */
    private suspend fun GamePhone.forge(game: MessageId, vararg payloads: ByteArray) {
        val view = view(game)
        assertTrue(
            engine.change(GameCollection.id) {
                payloads.forEach { payload ->
                    val id = engine.newItemId()
                    val value = GameMoveValue(game, view.me, view.replayed.count, view.replayed.hash, payload)
                    add(id, GameCollection.ITEM_MOVE)
                    setValue(id, GameCodec.encodeMove(value))
                }
            }.isSuccess,
        )
    }

    /**
     * True when the sealing of [round] holds: no payload either phone sent so far carries [nonce] (the opening's
     * randomness, without which the secret cannot be checked against the commitment) and no move of [round] on either
     * phone is a reveal.
     */
    private fun sealed(
        wire: GameWire,
        phones: List<GamePhone>,
        nonce: ByteArray,
        module: SealedGame,
        round: Int,
    ): Boolean = wire.sent.none { it.contains(nonce) } &&
        phones.flatMap { it.moves() }.none { module.isReveal(it.payload, round) }

    @Test
    fun `a know-me game keeps answers sealed until both answered, then scores alike on both phones`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = a.games.begin(KnowMe.kind).value()
        exchange(a, b)
        val rounds = (a.view(id).replayed.state as PickState).rounds
        assertEquals(PickRounds.ROUNDS, rounds)
        repeat(rounds) { round ->
            assertTrue(a.games.answer(id, round % 4, (round + 1) % 4).isSuccess)
            exchange(a, b)
            val opening = a.openings.openings.single()
            assertEquals(round, opening.round)
            assertTrue(sealed(wire, listOf(a, b), opening.nonce, KnowMe, round))
            assertEquals(GameStatus.WaitingPick, GameStatus.of(a.view(id)))
            assertEquals(GameStatus.YourPick, GameStatus.of(b.view(id)))
            assertEquals(ErrorCode.STORAGE_CONSTRAINT_VIOLATION, a.games.answer(id, 0, 0).code())
            // B answers its own (round + 1) and guesses A's own answer right on even rounds.
            val guess = if (round % 2 == 0) round % 4 else (round + 2) % 4
            assertTrue(b.games.answer(id, (round + 1) % 4, guess).isSuccess)
            exchange(a, b)
        }
        val onA = a.view(id).replayed.state as PickState
        val onB = b.view(id).replayed.state as PickState
        assertTrue(onA.finished && onB.finished)
        assertEquals(onA.canonical().toList(), onB.canonical().toList())
        assertEquals(a.view(id).replayed.hash.toList(), b.view(id).replayed.hash.toList())
        // A always guessed B's own answer ((round + 1) % 4): all right. B was right on rounds 0, 2 and 4.
        assertEquals(rounds, KnowMe.score(onA, 0))
        assertEquals(3, KnowMe.score(onA, 1))
        assertEquals(GameStatus.Finished, GameStatus.of(a.view(id)))
        assertFalse(a.view(id).troubled)
    }

    @Test
    fun `a wavelength game finishes with the same matches on both phones`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = b.games.begin(Wavelength.kind).value()
        exchange(a, b)
        repeat(PickRounds.ROUNDS) { round ->
            assertTrue(b.games.pick(id, round % PickRounds.OPTIONS).isSuccess)
            exchange(a, b)
            assertTrue(sealed(wire, listOf(a, b), b.openings.openings.single().nonce, Wavelength, round))
            assertTrue(a.games.pick(id, 1).isSuccess)
            exchange(a, b)
        }
        val onA = a.view(id).replayed.state as PickState
        assertTrue(onA.finished)
        assertEquals(1, Wavelength.matches(onA))
        assertEquals(onA.canonical().toList(), (b.view(id).replayed.state as PickState).canonical().toList())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.games.pick(id, 0).code())
    }

    @Test
    fun `two truths and a lie never shows the lie before the guess, and both phones agree on the result`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = a.games.begin(TwoTruths.kind).value()
        exchange(a, b)
        assertEquals(GameStatus.YourTell, GameStatus.of(a.view(id)))
        assertEquals(GameStatus.WaitingTell, GameStatus.of(b.view(id)))
        // Only the teller tells and only the guesser guesses.
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, b.games.tell(id, LINES, 0).code())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, b.games.guess(id, 0).code())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.games.tell(id, listOf("One", "Two"), 0).code())
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.games.tell(id, LINES.dropLast(1) + "a\nb", 0).code())
        assertTrue(a.store.allOps(GameCollection.id.text).none { op -> op.value?.let(GameCodec::decodeMove) != null })
        assertTrue(a.games.tell(id, LINES, 2).isSuccess)
        exchange(a, b)
        val opening = a.openings.openings.single()
        assertTrue(sealed(wire, listOf(a, b), opening.nonce, TwoTruths, 0))
        assertEquals(GameStatus.WaitingGuess, GameStatus.of(a.view(id)))
        assertEquals(GameStatus.YourGuess, GameStatus.of(b.view(id)))
        assertEquals(LINES[1], (b.view(id).replayed.state as TruthsState).statement(0, 1))
        assertEquals(ErrorCode.PROTOCOL_INVALID_FIELD, a.games.guess(id, 1).code())
        // B guesses: A reveals on its own and the next round has B telling.
        assertTrue(b.games.guess(id, 2).isSuccess)
        exchange(a, b)
        listOf(a, b).forEach { phone ->
            val state = phone.view(id).replayed.state as TruthsState
            assertEquals(1, state.round)
            assertEquals(2, state.lie(0))
            assertTrue(state.caught(0))
        }
        assertEquals(GameStatus.YourTell, GameStatus.of(b.view(id)))
        assertTrue(b.games.tell(id, LINES.reversed(), 0).isSuccess)
        exchange(a, b)
        assertTrue(sealed(wire, listOf(a, b), b.openings.openings.single().nonce, TwoTruths, 1))
        assertTrue(a.games.guess(id, 1).isSuccess)
        exchange(a, b)
        val onA = a.view(id).replayed.state as TruthsState
        assertTrue(onA.finished)
        assertEquals(onA.canonical().toList(), (b.view(id).replayed.state as TruthsState).canonical().toList())
        assertEquals(0, onA.found(0))
        assertEquals(1, onA.found(1))
        assertEquals(GameStatus.Finished, GameStatus.of(a.view(id)))
    }

    @Test
    fun `cheating - a know-me reveal that does not open its commitment stops the game on both phones`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = a.games.begin(KnowMe.kind).value()
        exchange(a, b)
        assertTrue(a.games.answer(id, 1, 1).isSuccess)
        exchange(a, b)
        // B's modified build commits to (0, 0), then, having seen A's reveal, "reveals" (2, 1) with the same nonce.
        val nonce = ByteArray(CommitReveal.NONCE_SIZE) { 6 }
        val context = KnowMe.context(b.view(id).setup.game, 0, 1)
        b.forge(id, KnowMe.commitPayload(0, CommitReveal.commitment(context, nonce, KnowMe.secret(0, 0))))
        exchange(a, b)
        assertEquals(1, KnowMe.self(a.view(id).replayed.state as PickState, 0, 0))
        b.forge(id, KnowMe.revealPayload(0, nonce, KnowMe.secret(2, 1)))
        exchange(a, b)
        listOf(a, b).forEach { phone ->
            val view = phone.view(id)
            assertTrue(view.replayed.rejected.any { it.error == MoveError.BadReveal })
            assertEquals(GameStatus.Troubled, GameStatus.of(view))
            assertEquals(-1, KnowMe.self(view.replayed.state as PickState, 0, 1))
        }
        assertEquals(ErrorCode.PEER_STATE_DIVERGED, a.games.answer(id, 0, 0).code())
    }

    @Test
    fun `cheating - a teller who moves the lie after the guess stops the game on both phones`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        // B creates the game, so B (slot 0) tells first; B's modified build writes its moves by hand.
        val id = b.games.begin(TwoTruths.kind).value()
        exchange(a, b)
        val nonce = ByteArray(CommitReveal.NONCE_SIZE) { 2 }
        val context = TwoTruths.context(b.view(id).setup.game, 0, 0)
        val commit = TwoTruths.commitPayload(0, CommitReveal.commitment(context, nonce, TwoTruths.secret(0)))
        b.forge(id, commit, *LINES.mapIndexed { i, line -> TwoTruths.statementPayload(0, i, line) }.toTypedArray())
        exchange(a, b)
        assertEquals(GameStatus.YourGuess, GameStatus.of(a.view(id)))
        assertTrue(a.games.guess(id, 0).isSuccess)
        exchange(a, b)
        // A found it, so B claims the lie was the third statement.
        b.forge(id, TwoTruths.revealPayload(0, nonce, TwoTruths.secret(2)))
        exchange(a, b)
        listOf(a, b).forEach { phone ->
            val view = phone.view(id)
            assertTrue(view.replayed.rejected.any { it.error == MoveError.BadReveal })
            assertEquals(GameStatus.Troubled, GameStatus.of(view))
            assertEquals(-1, (view.replayed.state as TruthsState).lie(0))
        }
        assertTrue(a.games.leave(id).isSuccess)
        exchange(a, b)
        assertNull(b.board().game(id))
    }

    @Test
    fun `a lie reveal removed by the partner is never written again and stops the game`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = a.games.begin(TwoTruths.kind).value()
        exchange(a, b)
        assertTrue(a.games.tell(id, LINES, 1).isSuccess)
        exchange(a, b)
        assertTrue(b.games.guess(id, 0).isSuccess)
        exchange(a, b)
        assertTrue(a.openings.openings.single().revealed)
        // B's modified build removes A's reveal, hoping A reveals again (perhaps differently).
        val reveal = b.engine.items(GameCollection.id, GameTables.MAX_READ).first().single { item ->
            val payload = item.value?.let(GameCodec::decodeMove)?.payload
            item.valueByPartner && payload != null && TwoTruths.isReveal(payload, 0)
        }
        assertTrue(b.engine.change(GameCollection.id) { remove(reveal.id) }.isSuccess)
        exchange(a, b)
        assertTrue(a.view(id).tampered)
        assertEquals(GameStatus.Troubled, GameStatus.of(a.view(id)))
        assertTrue(a.moves().none { TwoTruths.isReveal(it.payload, 0) })
    }

    /** The ids of the items on [phone] whose move payload matches [which]. */
    private suspend fun GamePhone.itemsWhere(which: (ByteArray) -> Boolean): List<MessageId> =
        engine.items(GameCollection.id, GameTables.MAX_READ).first().filter { item ->
            item.value?.let(GameCodec::decodeMove)?.payload?.let(which) == true
        }.map { it.id }

    /** B (slot 0, a modified build) tells round 0 with the lie at the first statement; A guesses it right. */
    private suspend fun TestScope.guessedRound(a: GamePhone, b: GamePhone): MessageId {
        val id = b.games.begin(TwoTruths.kind).value()
        exchange(a, b)
        val nonce = ByteArray(CommitReveal.NONCE_SIZE) { 4 }
        val context = TwoTruths.context(b.view(id).setup.game, 0, 0)
        val commit = TwoTruths.commitPayload(0, CommitReveal.commitment(context, nonce, TwoTruths.secret(0)))
        b.forge(id, commit, *LINES.mapIndexed { i, line -> TwoTruths.statementPayload(0, i, line) }.toTypedArray())
        exchange(a, b)
        assertTrue(a.games.guess(id, 0).isSuccess)
        exchange(a, b)
        val record = a.openings.openings.single()
        assertTrue(record.isGuess && record.round == 0 && record.pick == 0 && !record.revealed)
        assertFalse(a.view(id).troubled)
        return id
    }

    @Test
    fun `cheating - a teller who removes the guess and commits to another lie stops the game on the guesser`() =
        runTest {
            val (a, b, wire) = phones()
            wire.connect()
            val id = guessedRound(a, b)
            // A found the lie, so B's build removes A's guess and its own commitment, then seals the lie elsewhere.
            val removed = b.itemsWhere { TwoTruths.isCommit(it, 0) || it.contentEquals(TwoTruths.guessPayload(0, 0)) }
            assertEquals(2, removed.size)
            assertTrue(b.engine.change(GameCollection.id) { removed.forEach { remove(it) } }.isSuccess)
            exchange(a, b)
            val nonce = ByteArray(CommitReveal.NONCE_SIZE) { 5 }
            val context = TwoTruths.context(b.view(id).setup.game, 0, 0)
            b.forge(id, TwoTruths.commitPayload(0, CommitReveal.commitment(context, nonce, TwoTruths.secret(2))))
            exchange(a, b)
            // Replay alone accepts the new round (nothing refused); A's own record of its guess catches it.
            val view = a.view(id)
            assertFalse(view.replayed.troubled)
            assertEquals(-1, (view.replayed.state as TruthsState).guess())
            assertTrue(view.tampered)
            assertEquals(GameStatus.Troubled, GameStatus.of(view))
            // A never guesses that round a second time.
            assertEquals(ErrorCode.PEER_STATE_DIVERGED, a.games.guess(id, 1).code())
            // The removed guess is gone from A's store, and no new one was written.
            assertTrue(a.moves().none { it.payload.size == 3 && it.payload[0].toInt() == TAG_GUESS })
        }

    @Test
    fun `cheating - a guess removed by the teller is noticed by the guesser and never made again`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = guessedRound(a, b)
        // The guess alone removed: replay is back to "Your guess", which A's record contradicts.
        val guess = b.itemsWhere { it.contentEquals(TwoTruths.guessPayload(0, 0)) }
        assertTrue(b.engine.change(GameCollection.id) { guess.forEach { remove(it) } }.isSuccess)
        exchange(a, b)
        assertTrue(a.view(id).tampered)
        assertEquals(GameStatus.Troubled, GameStatus.of(a.view(id)))
        assertEquals(ErrorCode.PEER_STATE_DIVERGED, a.games.guess(id, 0).code())
    }

    @Test
    fun `cheating - a commitment removed after the guess is noticed by the guesser`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = guessedRound(a, b)
        // The commitment alone removed and nothing written again: the round has no commitment at all.
        val commit = b.itemsWhere { TwoTruths.isCommit(it, 0) }
        assertTrue(b.engine.change(GameCollection.id) { commit.forEach { remove(it) } }.isSuccess)
        exchange(a, b)
        assertTrue(a.view(id).tampered)
        assertEquals(GameStatus.Troubled, GameStatus.of(a.view(id)))
    }

    @Test
    fun `an honest guesser's record never troubles the game, and is superseded by its next opening`() = runTest {
        val (a, b, wire) = phones()
        wire.connect()
        val id = b.games.begin(TwoTruths.kind).value()
        exchange(a, b)
        assertTrue(b.games.tell(id, LINES, 1).isSuccess)
        exchange(a, b)
        assertTrue(a.games.guess(id, 2).isSuccess)
        // Before the guess reaches B, and after it has been revealed: never troubled. A guess is never shown as a
        // sealed secret of A's own.
        assertTrue(a.openings.openings.single().isGuess)
        assertFalse(a.view(id).troubled)
        assertNull(a.board().pendingSecret(a.view(id)))
        exchange(a, b)
        assertEquals(1, (a.view(id).replayed.state as TruthsState).round)
        assertFalse(a.view(id).troubled)
        // A tells round 1: its opening replaces the guess record (one per game).
        assertTrue(a.games.tell(id, LINES.reversed(), 0).isSuccess)
        val opening = a.openings.openings.single()
        assertTrue(!opening.isGuess && opening.round == 1)
        assertEquals(listOf<Byte>(0), a.board().pendingSecret(a.view(id))?.toList())
        exchange(a, b)
        assertTrue(b.games.guess(id, 0).isSuccess)
        exchange(a, b)
        listOf(a, b).forEach { phone ->
            assertTrue(phone.view(id).finished)
            assertFalse(phone.view(id).troubled)
        }
    }

    @Test
    fun `the new games need their bundled decks to start`() = runTest {
        val a = GamePhone(rank = 0, test = this, seed = SEED, optionDecks = { null })
        a.games.refresh()
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, a.games.begin(KnowMe.kind).code())
        assertEquals(ErrorCode.STORAGE_NOT_FOUND, a.games.begin(Wavelength.kind).code())
        // "Two truths and a lie" needs no deck: the statements are the players' own.
        assertTrue(a.games.begin(TwoTruths.kind).isSuccess)
    }

    @Test
    fun `an openings row of the previous version still reads, and secrets are bounded`() {
        val game = requireNotNull(MessageId.fromBytes(ByteArray(MessageId.SIZE) { (it + 1).toByte() }))
        val nonce = ByteArray(CommitReveal.NONCE_SIZE) { 7 }
        // Version 2: version, count, then game (16), round, nonce (32), pick, flags.
        val v2 = byteArrayOf(2, 1) + game.bytes + byteArrayOf(3) + nonce + byteArrayOf(1, 1)
        val read = GameOpeningCodec.decode(Base64.getEncoder().encodeToString(v2)).single()
        assertEquals(3, read.round)
        assertEquals(listOf<Byte>(1), read.secret.toList())
        assertTrue(read.revealed)
        // Round trip of a two-byte secret in version 3.
        val two = GameOpening(game, 4, nonce, KnowMe.secret(3, 2))
        val back = GameOpeningCodec.decode(GameOpeningCodec.encode(listOf(two))).single()
        assertEquals(listOf<Byte>(3, 2), back.secret.toList())
        // A secret longer than any game's, or a round beyond every game's, is refused (fail closed).
        val long = Base64.getDecoder().decode(GameOpeningCodec.encode(listOf(two)))
        long[2 + 16 + 1 + 32] = (SealedGame.MAX_SECRET + 1).toByte()
        assertTrue(GameOpeningCodec.decode(Base64.getEncoder().encodeToString(long)).isEmpty())
        val far = Base64.getDecoder().decode(GameOpeningCodec.encode(listOf(two)))
        far[2 + 16] = SealedGame.MAX_ROUNDS.toByte()
        assertTrue(GameOpeningCodec.decode(Base64.getEncoder().encodeToString(far)).isEmpty())
    }

    @Test
    fun `a guess record round-trips, and flags it cannot have are refused`() {
        val game = requireNotNull(MessageId.fromBytes(ByteArray(MessageId.SIZE) { (it + 2).toByte() }))
        val commitment = ByteArray(CommitReveal.SIZE) { 9 }
        val record = GameOpening.guessed(game, 1, 2, commitment)
        val back = GameOpeningCodec.decode(GameOpeningCodec.encode(listOf(record))).single()
        assertTrue(back.isGuess && !back.revealed)
        assertEquals(1, back.round)
        assertEquals(2, back.pick)
        assertEquals(commitment.toList(), back.commitment?.toList())
        assertNull(GameOpening(game, 1, commitment, byteArrayOf(2)).commitment)
        val flagsAt = 2 + 16 + 1 + 32 + 1 + 1
        // Both bits, or an unknown bit: the whole row is refused (fail closed).
        listOf(3, 4).forEach { flags ->
            val bytes = Base64.getDecoder().decode(GameOpeningCodec.encode(listOf(record)))
            bytes[flagsAt] = flags.toByte()
            assertTrue(GameOpeningCodec.decode(Base64.getEncoder().encodeToString(bytes)).isEmpty())
        }
        // Version 2 rows predate guess records.
        val v2 = byteArrayOf(2, 1) + game.bytes + byteArrayOf(1) + commitment + byteArrayOf(1, 2)
        assertTrue(GameOpeningCodec.decode(Base64.getEncoder().encodeToString(v2)).isEmpty())
    }

    @Test
    fun `a guess record of another game kind or an impossible pick counts as tampering`() {
        val game = requireNotNull(MessageId.fromBytes(ByteArray(MessageId.SIZE) { (it + 3).toByte() }))
        val setup = GameSetup(game.bytes, 0, TwoTruths.params(TwoTruths.ROUNDS))
        val replayed = requireNotNull(GameReplay.replay(TwoTruths, setup, emptyList()))
        val wrong = GameOpening.guessed(game, 0, 7, ByteArray(CommitReveal.SIZE))
        assertTrue(GameTables.tampered(TwoTruths, replayed, wrong, emptyList()))
        // Round 0 with no commitment yet but a record of a guess in it: the commitment went away.
        val right = GameOpening.guessed(game, 0, 1, ByteArray(CommitReveal.SIZE))
        assertTrue(GameTables.tampered(TwoTruths, replayed, right, emptyList()))
        // A record of a later round than replay shows: replay went back.
        val later = GameOpening.guessed(game, 1, 1, ByteArray(CommitReveal.SIZE))
        assertTrue(GameTables.tampered(TwoTruths, replayed, later, emptyList()))
    }

    private companion object {
        const val SEED = 120L
        const val TAG_GUESS = 3
        val LINES = listOf("I have held a baby owl", "I can whistle with two fingers", "I once won a pie contest")
    }
}
