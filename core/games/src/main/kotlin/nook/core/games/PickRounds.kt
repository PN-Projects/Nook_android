package nook.core.games

/**
 * The state of a [PickRounds] game: the [cards] of its rounds, the current [round], the commitments of the current
 * round, the accepted-move count once both committed ([committedAt], -1 before), and every secret revealed so far
 * ([value]: one byte per field, -1 while not revealed).
 */
class PickState internal constructor(
    game: ByteArray,
    cards: IntArray,
    val round: Int,
    commits: Array<ByteArray?>,
    val committedAt: Int,
    /** Revealed secrets, [width] bytes per round and slot, -1 where not revealed. */
    values: IntArray,
    /** Bytes per secret. */
    val width: Int,
) : GameState {
    private val gameBytes = game.copyOf()
    private val cardIds = cards.copyOf()
    private val commitments: Array<ByteArray?> = Array(commits.size) { commits[it]?.copyOf() }
    private val valueList = values.copyOf()

    val rounds: Int get() = cardIds.size

    val cards: List<Int> get() = cardIds.toList()

    override val finished: Boolean get() = round >= rounds

    /** True when [slot] has committed in the current round. */
    fun committed(slot: Int): Boolean = commitments.getOrNull(slot) != null

    /** Field [field] of [slot]'s revealed secret in [round], or -1 when not revealed (or out of range). O(1). */
    fun value(round: Int, slot: Int, field: Int = 0): Int {
        val known = round in 0 until rounds && slot in GameSetup.SLOTS && field in 0 until width
        return if (known) valueList[(round * 2 + slot) * width + field] else -1
    }

    /** True when both secrets of [round] are revealed. */
    fun revealed(round: Int): Boolean = value(round, 0) >= 0 && value(round, 1) >= 0

    internal fun commitment(slot: Int): ByteArray? = commitments[slot]

    internal fun gameId(): ByteArray = gameBytes

    internal fun valuesCopy(): IntArray = valueList.copyOf()

    internal fun cardsCopy(): IntArray = cardIds.copyOf()

    /**
     * round, card count, cards (u16 each), commit flags, commitments present, committedAt (i32), then every value as
     * one byte (0xFF for not revealed). At most 2 + 20 + 1 + 64 + 4 + 40 = 131 bytes.
     */
    override fun canonical(): ByteArray {
        val size = 2 + cardIds.size * 2 + 1 + commitments.sumOf { it?.size ?: 0 } + Int.SIZE_BYTES + valueList.size
        val out = ByteArray(size)
        var i = 0
        out[i++] = round.toByte()
        out[i++] = cardIds.size.toByte()
        cardIds.forEach { id ->
            out[i++] = (id ushr BYTE_BITS).toByte()
            out[i++] = id.toByte()
        }
        out[i++] = ((if (committed(0)) 1 else 0) or (if (committed(1)) 2 else 0)).toByte()
        for (c in commitments) {
            if (c == null) continue
            c.copyInto(out, i)
            i += c.size
        }
        for (shift in Int.SIZE_BYTES - 1 downTo 0) out[i++] = (committedAt ushr (shift * BYTE_BITS)).toByte()
        valueList.forEach { out[i++] = it.toByte() }
        return out
    }

    override fun toString(): String = "PickState($round of $rounds, redacted)"

    private companion object {
        const val BYTE_BITS = 8
    }
}

/**
 * A simultaneous game of card rounds where both partners seal a small secret each round (ADR-120), the shape shared
 * by "How well do you know me" ([KnowMe]) and "On the same wavelength" ([Wavelength]). It follows "Would you
 * rather" (ADR-099 item 6) exactly, with a secret of [width] bytes, each a value in 0 until [OPTIONS]:
 *
 * - Parameters: the round cards as big-endian u16 deck identifiers, 1 to [MAX_ROUNDS], distinct and non-zero.
 * - Commit = `1, round (u8), commitment (32)` (34 bytes whatever the secret); Reveal = `2, round (u8), nonce (32),
 *   secret (width)`.
 * - Context `kind || game (16) || round || slot`, so a commitment never opens in another game, round or slot.
 * - A commit is accepted once per player in the current round. A reveal is accepted only when both have committed,
 *   only from an author who had seen both commitments (basis at least [PickState.committedAt]), and only when it
 *   opens the author's commitment ([MoveError.BadReveal] otherwise: cheating stops the game visibly). When both
 *   secrets are in, the next round begins.
 *
 * Cost: O(1) per move plus one SHA-256 for a reveal; the canonical state is at most 131 bytes.
 */
abstract class PickRounds(final override val kind: Int, val width: Int) : SealedGame {
    final override val style: GameStyle = GameStyle.Simultaneous
    final override val maxRounds: Int = MAX_ROUNDS
    final override val maxMoves: Int = MAX_ROUNDS * 4
    final override val maxPayload: Int get() = 2 + CommitReveal.NONCE_SIZE + width

    init {
        require(width in 1..SealedGame.MAX_SECRET) { "Invariant: width" }
    }

    /** The setup parameters for [cards] (deck identifiers 1 to 65535). */
    fun params(cards: List<Int>): ByteArray = CardParams.encode(cards, MAX_ROUNDS)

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

    override fun validSecret(secret: ByteArray): Boolean =
        secret.size == width && secret.all { it.toInt() in 0 until OPTIONS }

    override fun round(state: GameState): Int = (state as? PickState)?.round ?: 0

    override fun rounds(state: GameState): Int = (state as? PickState)?.rounds ?: 0

    override fun mayCommit(state: GameState, slot: Int): Boolean =
        state is PickState && !state.finished && slot in GameSetup.SLOTS && !state.committed(slot)

    override fun committed(state: GameState, slot: Int): Boolean =
        state is PickState && slot in GameSetup.SLOTS && state.committed(slot)

    override fun revealDue(state: GameState, slot: Int): Boolean = state is PickState && !state.finished &&
        slot in GameSetup.SLOTS && state.committed(0) && state.committed(1) && state.value(state.round, slot) < 0

    override fun isCommit(payload: ByteArray, round: Int): Boolean =
        payload.size >= 2 && payload[0].toInt() == TAG_COMMIT && payload[1].toInt() == round

    override fun isReveal(payload: ByteArray, round: Int): Boolean =
        payload.size >= 2 && payload[0].toInt() == TAG_REVEAL && payload[1].toInt() == round

    override fun initial(setup: GameSetup): GameState? {
        if (!setup.wellFormed) return null
        val cards = CardParams.decode(setup.params, MAX_ROUNDS) ?: return null
        return PickState(setup.game, cards, 0, arrayOfNulls(2), NOT_YET, IntArray(cards.size * 2 * width) { -1 }, width)
    }

    override fun reduce(state: GameState, move: GameMove): Step {
        val current = state as? PickState ?: return Step.Rejected(MoveError.Malformed)
        if (current.width != width) return Step.Rejected(MoveError.Malformed)
        return when (move.byteAt(0)) {
            TAG_COMMIT -> commit(current, move)
            TAG_REVEAL -> reveal(current, move)
            else -> Step.Rejected(MoveError.Malformed)
        }
    }

    override fun canAct(state: GameState, slot: Int): Boolean {
        val current = state as? PickState ?: return false
        if (current.finished || slot !in GameSetup.SLOTS) return false
        return !current.committed(slot) || revealDue(current, slot)
    }

    private fun commit(state: PickState, move: GameMove): Step {
        val error = when {
            move.size != SealedGame.COMMIT_SIZE -> MoveError.Malformed
            state.finished -> MoveError.Finished
            move.byteAt(1) != state.round -> MoveError.WrongRound
            state.committed(move.slot) -> MoveError.AlreadyDone
            else -> null
        }
        if (error != null) return Step.Rejected(error)
        val commits = Array(2) { state.commitment(it) }
        commits[move.slot] = move.slice(2, SealedGame.COMMIT_SIZE)
        val at = if (commits.all { it != null }) move.at + 1 else NOT_YET
        return Step.Applied(
            PickState(state.gameId(), state.cardsCopy(), state.round, commits, at, state.valuesCopy(), width),
        )
    }

    private fun reveal(state: PickState, move: GameMove): Step {
        val secret = if (move.size == maxPayload) move.slice(2 + CommitReveal.NONCE_SIZE, maxPayload) else null
        val error = when {
            secret == null || !validSecret(secret) -> MoveError.Malformed
            state.finished -> MoveError.Finished
            move.byteAt(1) != state.round -> MoveError.WrongRound
            state.value(state.round, move.slot) >= 0 -> MoveError.AlreadyDone
            !state.committed(0) || !state.committed(1) || move.basis < state.committedAt -> MoveError.TooEarly
            !opens(state, move, secret) -> MoveError.BadReveal
            else -> null
        }
        if (error != null || secret == null) return Step.Rejected(error ?: MoveError.Malformed)
        val values = state.valuesCopy()
        val base = (state.round * 2 + move.slot) * width
        secret.forEachIndexed { i, b -> values[base + i] = b.toInt() }
        val done = (0 until 2).all { values[(state.round * 2 + it) * width] >= 0 }
        val round = if (done) state.round + 1 else state.round
        val commits: Array<ByteArray?> = if (done) arrayOfNulls(2) else Array(2) { state.commitment(it) }
        val at = if (done) NOT_YET else state.committedAt
        return Step.Applied(PickState(state.gameId(), state.cardsCopy(), round, commits, at, values, width))
    }

    private fun opens(state: PickState, move: GameMove, secret: ByteArray): Boolean {
        val commitment = state.commitment(move.slot) ?: return false
        val context = context(state.gameId(), state.round, move.slot)
        return CommitReveal.verify(commitment, context, move.slice(2, 2 + CommitReveal.NONCE_SIZE), secret)
    }

    companion object {
        /** Rounds per game at most. */
        const val MAX_ROUNDS = SealedGame.MAX_ROUNDS

        /** Rounds in a game this build starts. */
        const val ROUNDS = 5

        /** Options on every card, so every secret value is 0 to 3. */
        const val OPTIONS = 4

        private const val TAG_COMMIT = 1
        private const val TAG_REVEAL = 2
        private const val NOT_YET = -1
    }
}

/**
 * "How well do you know me" (FUN_ACTIVITIES.md section 2.1, FR-FUN-4, ADR-120), kind 3. Each round shows a question
 * card with four options. Both partners seal two answers at once: what is true for themselves, and their guess of the
 * partner's own answer. After both have committed, both are revealed; a guess that matches the partner's own answer
 * scores a point. Neither person sees the other's answers before sealing their own (commit-reveal), so nobody can
 * adjust a guess after the fact.
 *
 * Secret: `self (u8, 0..3), guess (u8, 0..3)`.
 */
object KnowMe : PickRounds(kind = 3, width = 2) {
    /** The secret for this person's own answer [self] and their [guess] of the partner's answer. */
    fun secret(self: Int, guess: Int): ByteArray {
        require(self in 0 until OPTIONS && guess in 0 until OPTIONS) { "Invariant: answer" }
        return byteArrayOf(self.toByte(), guess.toByte())
    }

    /** [slot]'s own answer in [round], or -1. */
    fun self(state: PickState, round: Int, slot: Int): Int = state.value(round, slot, FIELD_SELF)

    /** [slot]'s guess of the partner's answer in [round], or -1. */
    fun guess(state: PickState, round: Int, slot: Int): Int = state.value(round, slot, FIELD_GUESS)

    /** True when [slot] guessed the partner right in [round] (both revealed). */
    fun right(state: PickState, round: Int, slot: Int): Boolean {
        val guess = guess(state, round, slot)
        return guess >= 0 && guess == self(state, round, 1 - slot)
    }

    /** How many partner answers [slot] guessed right. O(rounds). */
    fun score(state: PickState, slot: Int): Int = (0 until state.rounds).count { right(state, it, slot) }

    private const val FIELD_SELF = 0
    private const val FIELD_GUESS = 1
}

/**
 * "On the same wavelength" (FUN_ACTIVITIES.md section 2.1 and 2.3, a word and emoji association game, ADR-120),
 * kind 5. Each round shows a prompt with four words or emoji; both partners pick the one they associate most with the
 * prompt, in secret, then both picks are revealed. Rounds where both chose the same one are "on the same wavelength".
 *
 * Secret: `pick (u8, 0..3)`.
 */
object Wavelength : PickRounds(kind = 5, width = 1) {
    fun secret(pick: Int): ByteArray {
        require(pick in 0 until OPTIONS) { "Invariant: pick" }
        return byteArrayOf(pick.toByte())
    }

    /** [slot]'s pick in [round], or -1. */
    fun pick(state: PickState, round: Int, slot: Int): Int = state.value(round, slot)

    /** Rounds where both picked the same. O(rounds). */
    fun matches(state: PickState): Int =
        (0 until state.rounds).count { state.revealed(it) && state.value(it, 0) == state.value(it, 1) }
}
