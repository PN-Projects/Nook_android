package nook.core.games

/**
 * The state of a "Two truths and a lie" game. Rounds alternate tellers ([teller]); in the current [round] the teller's
 * [commitment] to the lie's position, the three statements written so far, the accepted-move count once the
 * commitment and all three statements were in ([toldAt], -1 before), the guesser's pick ([guess], -1 before) and the
 * count once it was in ([guessAt]). Past rounds keep their statements, [lie] and [guess].
 */
class TruthsState internal constructor(
    game: ByteArray,
    private val first: Int,
    val round: Int,
    commitment: ByteArray?,
    val toldAt: Int,
    val guessAt: Int,
    statements: Array<ByteArray?>,
    /** Per round the lie's position, then the guess; -1 while unknown. */
    outcomes: IntArray,
) : GameState {
    private val gameBytes = game.copyOf()
    private val commitmentBytes = commitment?.copyOf()
    private val statementBytes: Array<ByteArray?> = Array(statements.size) { statements[it]?.copyOf() }
    private val outcomeList = outcomes.copyOf()

    /** Rounds in this game: two outcomes (lie, guess) per round. */
    val rounds: Int get() = outcomeList.size / 2

    override val finished: Boolean get() = round >= rounds

    /** The slot telling in [round]: the first teller, then alternating. */
    fun teller(round: Int = this.round): Int = (first + round) % 2

    /** True when the teller has committed in the current round. */
    val committed: Boolean get() = commitmentBytes != null

    /**
     * The teller's commitment in the current round (a copy), or null before it. Public on the wire already; the
     * guesser keeps it with its guess so a commitment replaced after the guess is noticed (ADR-120 amendment A).
     */
    val commitment: ByteArray? get() = commitmentBytes?.copyOf()

    /** True when the commitment and all three statements of the current round are in. */
    val told: Boolean get() = toldAt >= 0

    /** Statement [index] (0 to 2) of [round], or null when not written yet. */
    fun statement(round: Int, index: Int): String? {
        if (round !in 0 until rounds || index !in 0 until TwoTruths.STATEMENTS) return null
        return statementBytes[round * TwoTruths.STATEMENTS + index]?.let { String(it, Charsets.UTF_8) }
    }

    /** The lie's position in [round] once revealed, else -1. */
    fun lie(round: Int): Int = if (round in 0 until rounds) outcomeList[round * 2] else -1

    /** The guesser's pick in [round], else -1. */
    fun guess(round: Int = this.round): Int = if (round in 0 until rounds) outcomeList[round * 2 + 1] else -1

    /** True when the guesser found the lie in [round] (revealed). */
    fun caught(round: Int): Boolean = lie(round) >= 0 && lie(round) == guess(round)

    /** Rounds where [slot] guessed and found the lie. O(rounds). */
    fun found(slot: Int): Int = (0 until rounds).count { teller(it) != slot && caught(it) }

    internal fun hasStatement(index: Int): Boolean = statementBytes[round * TwoTruths.STATEMENTS + index] != null

    internal fun commitmentCopy(): ByteArray? = commitmentBytes?.copyOf()

    internal fun gameId(): ByteArray = gameBytes

    internal fun with(
        round: Int = this.round,
        commitment: ByteArray? = commitmentBytes,
        toldAt: Int = this.toldAt,
        guessAt: Int = this.guessAt,
        statement: Pair<Int, ByteArray>? = null,
        lie: Int = -1,
        guess: Int = -1,
    ): TruthsState {
        val statements = Array(statementBytes.size) { statementBytes[it] }
        statement?.let { (index, bytes) -> statements[this.round * TwoTruths.STATEMENTS + index] = bytes }
        val outcomes = outcomeList.copyOf()
        if (lie >= 0) outcomes[this.round * 2] = lie
        if (guess >= 0) outcomes[this.round * 2 + 1] = guess
        return TruthsState(gameBytes, first, round, commitment, toldAt, guessAt, statements, outcomes)
    }

    /**
     * round, rounds, first, commitment flag and bytes, toldAt and guessAt (i32 each), then every statement as a length
     * byte and its UTF-8 bytes (0 for not written), then per round the lie and the guess (0xFF for unknown). At most
     * 3 + 33 + 8 + 12 × 61 + 8 = 784 bytes.
     */
    override fun canonical(): ByteArray {
        val size = FIXED + (commitmentBytes?.size ?: 0) + statementBytes.sumOf { 1 + (it?.size ?: 0) } +
            outcomeList.size
        val out = ByteArray(size)
        var i = 0
        out[i++] = round.toByte()
        out[i++] = rounds.toByte()
        out[i++] = first.toByte()
        out[i++] = (if (commitmentBytes != null) 1 else 0).toByte()
        commitmentBytes?.copyInto(out, i)
        i += commitmentBytes?.size ?: 0
        for (value in intArrayOf(toldAt, guessAt)) {
            for (shift in Int.SIZE_BYTES - 1 downTo 0) out[i++] = (value ushr (shift * BYTE_BITS)).toByte()
        }
        for (bytes in statementBytes) {
            out[i++] = (bytes?.size ?: 0).toByte()
            bytes?.copyInto(out, i)
            i += bytes?.size ?: 0
        }
        outcomeList.forEach { out[i++] = it.toByte() }
        return out
    }

    override fun toString(): String = "TruthsState($round of $rounds, redacted)"

    private companion object {
        const val BYTE_BITS = 8

        /** round, rounds, first, commitment flag, toldAt and guessAt. */
        const val FIXED = 4 + 2 * Int.SIZE_BYTES
    }
}

/**
 * "Two truths and a lie" (FUN_ACTIVITIES.md section 2.1, FR-FUN-4, ADR-120), kind 4. Each round one partner, the
 * teller, writes three short statements about themselves, two true and one not, and the other guesses which is the
 * lie. Tellers alternate, starting with the setup's first slot.
 *
 * The lie's position is the hidden information. The teller commits to it ([CommitReveal], context
 * `4 || game || round || slot`) before the guess can be made, and reveals it (nonce and position) only after the
 * guess, so the teller cannot move the lie once they have seen the guess. A reveal that does not open the commitment
 * is refused ([MoveError.BadReveal]), and replay then shows the game as troubled on both phones.
 *
 * Parameters: the number of rounds (u8, 1 to [MAX_ROUNDS]).
 *
 * Payloads (all from the authenticated slot):
 * - Commit `1, round, commitment (32)`, from the teller, once per round;
 * - Statement `2, round, index (0..2), text` (1 to [MAX_STATEMENT_BYTES] bytes of well-formed UTF-8 that is trimmed
 *   and free of control, direction and separator characters, as deck text, and also of the invisible format
 *   characters of [INVISIBLE_FORMATS], with at least one code point that is not blank ([validStatement])), from the
 *   teller, once per index. The commitment and statements may arrive in any order (they are written in one change);
 * - Guess `3, round, pick (0..2)`, from the guesser, once, only when the commitment and all three statements are in
 *   and only from an author who had seen them all (basis at least [TruthsState.toldAt]);
 * - Reveal `4, round, nonce (32), lie (0..2)`, from the teller, only after the guess and from an author who had seen
 *   it (basis at least [TruthsState.guessAt]), and only when it opens the commitment. The next round then begins.
 *
 * Cost: O(1) per move plus one SHA-256 for a reveal and O(n) to check a statement of n bytes; the canonical state is
 * at most 784 bytes.
 */
object TwoTruths : SealedGame {
    override val kind: Int = 4
    override val style: GameStyle = GameStyle.TurnBased

    /** Rounds per game at most. */
    const val MAX_ROUNDS = 4

    /** Rounds in a game this build starts: each partner tells once. */
    const val ROUNDS = 2

    /** Statements per round. */
    const val STATEMENTS = 3

    /** UTF-8 bytes of one statement at most (it travels in one move of at most 64 payload bytes). */
    const val MAX_STATEMENT_BYTES = 60

    override val maxRounds: Int = MAX_ROUNDS
    override val maxMoves: Int = MAX_ROUNDS * MOVES_PER_ROUND
    override val maxPayload: Int = STATEMENT_HEADER + MAX_STATEMENT_BYTES

    fun params(rounds: Int): ByteArray {
        require(rounds in 1..MAX_ROUNDS) { "Invariant: rounds" }
        return byteArrayOf(rounds.toByte())
    }

    /** The secret for the lie at [index] (0 to 2). */
    fun secret(index: Int): ByteArray {
        require(index in 0 until STATEMENTS) { "Invariant: lie" }
        return byteArrayOf(index.toByte())
    }

    /**
     * True when [text] can be a statement: non-empty, short enough in UTF-8, safe deck-style text, free of invisible
     * format characters ([INVISIBLE_FORMATS]: direction marks, zero-width space, soft hyphen, byte order mark, blank
     * fillers) and with at least one code point that is not blank (not a space, joiner, variation selector or tag), so
     * a statement never shows empty or reorders the badges beside it. Fixed code point lists, not the platform's
     * Unicode tables, so both phones decide alike whatever their Unicode version. Zero-width joiners stay allowed:
     * emoji sequences need them. O(n).
     */
    fun validStatement(text: String): Boolean {
        if (!DeckFormat.safeText(text) || text.toByteArray(Charsets.UTF_8).size > MAX_STATEMENT_BYTES) return false
        var visible = false
        var i = 0
        while (i < text.length) {
            val point = text.codePointAt(i)
            if (INVISIBLE_FORMATS.any { point in it }) return false
            if (BLANKS.none { point in it }) visible = true
            i += Character.charCount(point)
        }
        return visible
    }

    fun statementPayload(round: Int, index: Int, text: String): ByteArray {
        require(round in 0 until MAX_ROUNDS && index in 0 until STATEMENTS && validStatement(text)) {
            "Invariant: statement"
        }
        return byteArrayOf(TAG_STATEMENT.toByte(), round.toByte(), index.toByte()) + text.toByteArray(Charsets.UTF_8)
    }

    fun guessPayload(round: Int, pick: Int): ByteArray {
        require(round in 0 until MAX_ROUNDS && pick in 0 until STATEMENTS) { "Invariant: guess" }
        return byteArrayOf(TAG_GUESS.toByte(), round.toByte(), pick.toByte())
    }

    override fun context(game: ByteArray, round: Int, slot: Int): ByteArray =
        SealedGame.standardContext(kind, game, round, slot, MAX_ROUNDS)

    override fun commitPayload(round: Int, commitment: ByteArray): ByteArray {
        require(round in 0 until MAX_ROUNDS && commitment.size == CommitReveal.SIZE) { "Invariant: commit" }
        return byteArrayOf(TAG_COMMIT.toByte(), round.toByte()) + commitment
    }

    override fun revealPayload(round: Int, nonce: ByteArray, secret: ByteArray): ByteArray {
        require(round in 0 until MAX_ROUNDS && nonce.size == CommitReveal.NONCE_SIZE && validSecret(secret)) {
            "Invariant: reveal"
        }
        return byteArrayOf(TAG_REVEAL.toByte(), round.toByte()) + nonce + secret
    }

    override fun validSecret(secret: ByteArray): Boolean = secret.size == 1 && secret[0].toInt() in 0 until STATEMENTS

    override fun round(state: GameState): Int = (state as? TruthsState)?.round ?: 0

    override fun rounds(state: GameState): Int = (state as? TruthsState)?.rounds ?: 0

    override fun mayCommit(state: GameState, slot: Int): Boolean =
        state is TruthsState && !state.finished && slot == state.teller() && !state.committed

    override fun committed(state: GameState, slot: Int): Boolean =
        state is TruthsState && !state.finished && slot == state.teller() && state.committed

    override fun revealDue(state: GameState, slot: Int): Boolean = state is TruthsState && !state.finished &&
        slot == state.teller() && state.committed && state.guess() >= 0 && state.lie(state.round) < 0

    override fun isCommit(payload: ByteArray, round: Int): Boolean =
        payload.size >= 2 && payload[0].toInt() == TAG_COMMIT && payload[1].toInt() == round

    override fun isReveal(payload: ByteArray, round: Int): Boolean =
        payload.size >= 2 && payload[0].toInt() == TAG_REVEAL && payload[1].toInt() == round

    override fun initial(setup: GameSetup): GameState? {
        val params = setup.params
        if (!setup.wellFormed || params.size != 1 || params[0].toInt() !in 1..MAX_ROUNDS) return null
        val rounds = params[0].toInt()
        return TruthsState(
            game = setup.game,
            first = setup.first,
            round = 0,
            commitment = null,
            toldAt = NOT_YET,
            guessAt = NOT_YET,
            statements = arrayOfNulls(rounds * STATEMENTS),
            outcomes = IntArray(rounds * 2) { -1 },
        )
    }

    override fun reduce(state: GameState, move: GameMove): Step {
        val current = state as? TruthsState ?: return Step.Rejected(MoveError.Malformed)
        val tag = move.byteAt(0)
        if (tag !in TAG_COMMIT..TAG_REVEAL) return Step.Rejected(MoveError.Malformed)
        val error = when {
            current.finished -> MoveError.Finished
            move.byteAt(1) != current.round -> MoveError.WrongRound
            (move.slot == current.teller()) != (tag != TAG_GUESS) -> MoveError.NotYourTurn
            else -> null
        }
        if (error != null) return Step.Rejected(error)
        return when (tag) {
            TAG_COMMIT -> commit(current, move)
            TAG_STATEMENT -> statement(current, move)
            TAG_GUESS -> guess(current, move)
            else -> reveal(current, move)
        }
    }

    override fun canAct(state: GameState, slot: Int): Boolean {
        val current = state as? TruthsState ?: return false
        if (current.finished || slot !in GameSetup.SLOTS) return false
        return when (slot) {
            current.teller() -> !current.told || revealDue(current, slot)
            else -> current.told && current.guess() < 0
        }
    }

    private fun commit(state: TruthsState, move: GameMove): Step = when {
        move.size != SealedGame.COMMIT_SIZE -> Step.Rejected(MoveError.Malformed)
        state.committed -> Step.Rejected(MoveError.AlreadyDone)
        else -> Step.Applied(told(state.with(commitment = move.slice(2, SealedGame.COMMIT_SIZE)), move))
    }

    private fun statement(state: TruthsState, move: GameMove): Step {
        val index = move.byteAt(2)
        val bytes = if (move.size in STATEMENT_HEADER + 1..maxPayload) move.slice(STATEMENT_HEADER, move.size) else null
        val text = bytes?.let(StrictUtf8::decode)
        return when {
            index !in 0 until STATEMENTS || bytes == null || text == null || !validStatement(text) ->
                Step.Rejected(MoveError.Malformed)
            state.hasStatement(index) -> Step.Rejected(MoveError.AlreadyDone)
            else -> Step.Applied(told(state.with(statement = index to bytes), move))
        }
    }

    /** [state] with [TruthsState.toldAt] set when [move] completed the commitment and the three statements. */
    private fun told(state: TruthsState, move: GameMove): TruthsState {
        val complete = state.committed && (0 until STATEMENTS).all(state::hasStatement)
        return if (complete) state.with(toldAt = move.at + 1) else state
    }

    private fun guess(state: TruthsState, move: GameMove): Step {
        val pick = move.byteAt(2)
        val error = when {
            move.size != GUESS_SIZE || pick !in 0 until STATEMENTS -> MoveError.Malformed
            state.guess() >= 0 -> MoveError.AlreadyDone
            !state.told || move.basis < state.toldAt -> MoveError.TooEarly
            else -> null
        }
        if (error != null) return Step.Rejected(error)
        return Step.Applied(state.with(guess = pick, guessAt = move.at + 1))
    }

    private fun reveal(state: TruthsState, move: GameMove): Step {
        val lie = move.byteAt(REVEAL_SIZE - 1)
        val error = when {
            move.size != REVEAL_SIZE || lie !in 0 until STATEMENTS -> MoveError.Malformed
            state.guess() < 0 || move.basis < state.guessAt -> MoveError.TooEarly
            !opens(state, move, lie) -> MoveError.BadReveal
            else -> null
        }
        if (error != null) return Step.Rejected(error)
        return Step.Applied(
            state.with(lie = lie).with(round = state.round + 1, commitment = null, toldAt = NOT_YET, guessAt = NOT_YET),
        )
    }

    private fun opens(state: TruthsState, move: GameMove, lie: Int): Boolean {
        val commitment = state.commitmentCopy() ?: return false
        val context = context(state.gameId(), state.round, move.slot)
        return CommitReveal.verify(commitment, context, move.slice(2, 2 + CommitReveal.NONCE_SIZE), secret(lie))
    }

    /**
     * Invisible format characters refused in a statement: soft hyphen, Arabic letter mark, Hangul fillers, Khmer
     * inherent vowels, Mongolian vowel separator, zero-width space, left-to-right and right-to-left marks, word joiner
     * and invisible operators, deprecated format controls, byte order mark and interlinear annotation controls.
     */
    private val INVISIBLE_FORMATS = listOf(
        0x00AD..0x00AD, 0x061C..0x061C, 0x115F..0x1160, 0x17B4..0x17B5, 0x180E..0x180E, 0x200B..0x200B,
        0x200E..0x200F, 0x2060..0x2064, 0x206A..0x206F, 0x3164..0x3164, 0xFEFF..0xFEFF, 0xFFA0..0xFFA0,
        0xFFF9..0xFFFB,
    )

    /**
     * Allowed but blank on their own: spaces, zero-width non-joiner and joiner, combining grapheme joiner, Braille
     * blank, variation selectors and tag characters. A statement needs at least one code point outside these.
     */
    private val BLANKS = listOf(
        0x0020..0x0020, 0x00A0..0x00A0, 0x034F..0x034F, 0x1680..0x1680, 0x2000..0x200A, 0x200C..0x200D,
        0x202F..0x202F, 0x205F..0x205F, 0x2800..0x2800, 0x3000..0x3000, 0xFE00..0xFE0F, 0xE0000..0xE007F,
        0xE0100..0xE01EF,
    )

    private const val TAG_COMMIT = 1
    private const val TAG_STATEMENT = 2
    private const val TAG_GUESS = 3
    private const val TAG_REVEAL = 4
    private const val STATEMENT_HEADER = 3
    private const val GUESS_SIZE = 3
    private const val REVEAL_SIZE = 2 + CommitReveal.NONCE_SIZE + 1
    private const val MOVES_PER_ROUND = 6
    private const val NOT_YET = -1
}
