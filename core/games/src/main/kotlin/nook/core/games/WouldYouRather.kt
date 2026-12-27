package nook.core.games

/**
 * The state of a "Would you rather" game: the [cards] of its rounds, the current [round], the commitments of the
 * current round, the accepted-move count once both committed ([committedAt], -1 before), and every pick revealed so
 * far ([pick]: 0 the first option, 1 the second, -1 not revealed).
 */
class RatherState internal constructor(
    game: ByteArray,
    cards: IntArray,
    val round: Int,
    commits: Array<ByteArray?>,
    val committedAt: Int,
    picks: IntArray,
) : GameState {
    private val gameBytes = game.copyOf()
    private val cardIds = cards.copyOf()
    private val commitments: Array<ByteArray?> = Array(commits.size) { commits[it]?.copyOf() }
    private val pickList = picks.copyOf()

    val rounds: Int get() = cardIds.size

    val cards: List<Int> get() = cardIds.toList()

    override val finished: Boolean get() = round >= rounds

    /** True when [slot] has committed in the current round. */
    fun committed(slot: Int): Boolean = commitments.getOrNull(slot) != null

    /** [slot]'s revealed pick in [round] (0 or 1), or -1. */
    fun pick(round: Int, slot: Int): Int {
        val known = round in 0 until rounds && slot in GameSetup.SLOTS
        return if (known) pickList[round * 2 + slot] else -1
    }

    /** Rounds where both picked the same option. */
    val matches: Int get() = (0 until rounds).count { pick(it, 0) >= 0 && pick(it, 0) == pick(it, 1) }

    internal fun commitment(slot: Int): ByteArray? = commitments[slot]

    internal fun gameId(): ByteArray = gameBytes

    internal fun picksCopy(): IntArray = pickList.copyOf()

    internal fun cardsCopy(): IntArray = cardIds.copyOf()

    override fun canonical(): ByteArray {
        val size = 2 + cardIds.size * 2 + 1 + commitments.sumOf { it?.size ?: 0 } + Int.SIZE_BYTES + pickList.size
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
        pickList.forEach { out[i++] = it.toByte() }
        return out
    }

    override fun toString(): String = "RatherState($round of $rounds, redacted)"

    private companion object {
        const val BYTE_BITS = 8
    }
}

/**
 * "Would you rather" (FUN_ACTIVITIES.md section 2.1, FR-FUN-4, ADR-099), kind 2: both partners pick one of two
 * options for each card, secretly, then both picks are revealed. Hidden picks use commit-reveal ([CommitReveal],
 * ADR-095): in each round each player first commits to `SHA-256(... context || nonce || pick)` with the context
 * `kind || game (16) || round || slot`, and reveals (nonce, pick) only after both commitments are accepted.
 *
 * Parameters: the round cards as big-endian u16 deck identifiers, 1 to [MAX_ROUNDS], distinct and non-zero (the
 * header carries them, so the reducer never needs the deck and two editions still agree on the game).
 *
 * Payloads: Commit = `1, round (u8), commitment (32)`; Reveal = `2, round (u8), nonce (32), pick (u8, 0 or 1)`.
 * A commit is accepted once per player per round, in the current round only. A reveal is accepted only when both
 * have committed, only from an author who had seen both commitments (its basis is at least [RatherState.committedAt],
 * so an honest phone can never be shown to have revealed early), and only when it opens the author's commitment
 * ([MoveError.BadReveal] otherwise, and the round then waits). When both picks are in, the next round begins.
 *
 * Cost: O(1) per move plus one SHA-256 for a reveal; the canonical state is at most 111 bytes.
 */
object WouldYouRather : SealedGame {
    override val kind: Int = 2
    override val style: GameStyle = GameStyle.Simultaneous

    /** Rounds per game at most. */
    const val MAX_ROUNDS = 10

    /** Rounds in a game this build starts. */
    const val ROUNDS = 5

    override val maxMoves: Int = MAX_ROUNDS * 4
    override val maxPayload: Int = REVEAL_SIZE
    override val maxRounds: Int = MAX_ROUNDS

    /** The setup parameters for [cards] (deck identifiers 1 to 65535). */
    fun params(cards: List<Int>): ByteArray {
        require(cards.size in 1..MAX_ROUNDS && cards.all { it in 1..MAX_CARD } && cards.toSet().size == cards.size) {
            "Invariant: cards"
        }
        val out = ByteArray(cards.size * 2)
        cards.forEachIndexed { i, id ->
            out[i * 2] = (id ushr BYTE_BITS).toByte()
            out[i * 2 + 1] = id.toByte()
        }
        return out
    }

    /** The commit-reveal context of [slot]'s pick in [round] of [game]. */
    override fun context(game: ByteArray, round: Int, slot: Int): ByteArray {
        require(game.size == GameSetup.GAME_SIZE && round in 0 until MAX_ROUNDS && slot in GameSetup.SLOTS) {
            "Invariant: context"
        }
        val out = ByteArray(CONTEXT_SIZE)
        out[0] = kind.toByte()
        game.copyInto(out, 1)
        out[1 + GameSetup.GAME_SIZE] = round.toByte()
        out[2 + GameSetup.GAME_SIZE] = slot.toByte()
        return out
    }

    /** The secret committed to for [pick] (0 or 1). */
    fun secret(pick: Int): ByteArray {
        require(pick in PICKS) { "Invariant: pick" }
        return byteArrayOf(pick.toByte())
    }

    override fun commitPayload(round: Int, commitment: ByteArray): ByteArray {
        require(round in 0 until MAX_ROUNDS && commitment.size == CommitReveal.SIZE) { "Invariant: commit" }
        return byteArrayOf(TAG_COMMIT.toByte(), round.toByte()) + commitment
    }

    fun revealPayload(round: Int, nonce: ByteArray, pick: Int): ByteArray {
        require(round in 0 until MAX_ROUNDS && nonce.size == CommitReveal.NONCE_SIZE && pick in PICKS) {
            "Invariant: reveal"
        }
        return byteArrayOf(TAG_REVEAL.toByte(), round.toByte()) + nonce + byteArrayOf(pick.toByte())
    }

    override fun revealPayload(round: Int, nonce: ByteArray, secret: ByteArray): ByteArray {
        require(validSecret(secret)) { "Invariant: secret" }
        return revealPayload(round, nonce, secret[0].toInt())
    }

    override fun validSecret(secret: ByteArray): Boolean = secret.size == 1 && secret[0].toInt() in PICKS

    override fun round(state: GameState): Int = (state as? RatherState)?.round ?: 0

    override fun rounds(state: GameState): Int = (state as? RatherState)?.rounds ?: 0

    override fun mayCommit(state: GameState, slot: Int): Boolean =
        state is RatherState && !state.finished && slot in GameSetup.SLOTS && !state.committed(slot)

    override fun committed(state: GameState, slot: Int): Boolean =
        state is RatherState && slot in GameSetup.SLOTS && state.committed(slot)

    override fun revealDue(state: GameState, slot: Int): Boolean = state is RatherState && !state.finished &&
        slot in GameSetup.SLOTS && state.committed(0) && state.committed(1) && state.pick(state.round, slot) < 0

    override fun isCommit(payload: ByteArray, round: Int): Boolean =
        payload.size >= 2 && payload[0].toInt() == TAG_COMMIT && payload[1].toInt() == round

    override fun isReveal(payload: ByteArray, round: Int): Boolean =
        payload.size >= 2 && payload[0].toInt() == TAG_REVEAL && payload[1].toInt() == round

    override fun initial(setup: GameSetup): GameState? {
        if (!setup.wellFormed) return null
        val cards = cardsOf(setup.params) ?: return null
        return RatherState(setup.game, cards, 0, arrayOfNulls(2), NOT_YET, IntArray(cards.size * 2) { -1 })
    }

    override fun reduce(state: GameState, move: GameMove): Step {
        val current = state as? RatherState ?: return Step.Rejected(MoveError.Malformed)
        return when (move.byteAt(0)) {
            TAG_COMMIT -> commit(current, move)
            TAG_REVEAL -> reveal(current, move)
            else -> Step.Rejected(MoveError.Malformed)
        }
    }

    override fun canAct(state: GameState, slot: Int): Boolean {
        val current = state as? RatherState ?: return false
        if (current.finished || slot !in GameSetup.SLOTS) return false
        val bothIn = current.committed(0) && current.committed(1)
        return !current.committed(slot) || (bothIn && current.pick(current.round, slot) < 0)
    }

    private fun commit(state: RatherState, move: GameMove): Step {
        val error = when {
            move.size != COMMIT_SIZE -> MoveError.Malformed
            state.finished -> MoveError.Finished
            move.byteAt(1) != state.round -> MoveError.WrongRound
            state.committed(move.slot) -> MoveError.AlreadyDone
            else -> null
        }
        if (error != null) return Step.Rejected(error)
        val commits = Array(2) { state.commitment(it) }
        commits[move.slot] = move.slice(2, COMMIT_SIZE)
        val both = commits.all { it != null }
        val at = if (both) move.at + 1 else NOT_YET
        return Step.Applied(RatherState(state.gameId(), state.cardsCopy(), state.round, commits, at, state.picksCopy()))
    }

    private fun reveal(state: RatherState, move: GameMove): Step {
        val pick = move.byteAt(REVEAL_SIZE - 1)
        val error = when {
            move.size != REVEAL_SIZE || pick !in PICKS -> MoveError.Malformed
            state.finished -> MoveError.Finished
            move.byteAt(1) != state.round -> MoveError.WrongRound
            state.pick(state.round, move.slot) >= 0 -> MoveError.AlreadyDone
            !state.committed(0) || !state.committed(1) || move.basis < state.committedAt -> MoveError.TooEarly
            !opens(state, move, pick) -> MoveError.BadReveal
            else -> null
        }
        if (error != null) return Step.Rejected(error)
        val picks = state.picksCopy()
        picks[state.round * 2 + move.slot] = pick
        val done = picks[state.round * 2] >= 0 && picks[state.round * 2 + 1] >= 0
        return if (done) {
            Step.Applied(
                RatherState(state.gameId(), state.cardsCopy(), state.round + 1, arrayOfNulls(2), NOT_YET, picks)
            )
        } else {
            val commits = Array(2) { state.commitment(it) }
            Step.Applied(RatherState(state.gameId(), state.cardsCopy(), state.round, commits, state.committedAt, picks))
        }
    }

    private fun opens(state: RatherState, move: GameMove, pick: Int): Boolean {
        val commitment = state.commitment(move.slot) ?: return false
        val context = context(state.gameId(), state.round, move.slot)
        return CommitReveal.verify(commitment, context, move.slice(2, 2 + CommitReveal.NONCE_SIZE), secret(pick))
    }

    private fun cardsOf(params: ByteArray): IntArray? {
        if (params.isEmpty() || params.size % 2 != 0 || params.size / 2 > MAX_ROUNDS) return null
        val cards = IntArray(params.size / 2) {
            ((params[it * 2].toInt() and BYTE) shl BYTE_BITS) or (params[it * 2 + 1].toInt() and BYTE)
        }
        return cards.takeIf { c -> c.all { it in 1..MAX_CARD } && c.toSet().size == c.size }
    }

    private const val TAG_COMMIT = 1
    private const val TAG_REVEAL = 2
    private const val COMMIT_SIZE = 2 + CommitReveal.SIZE
    private const val REVEAL_SIZE = 2 + CommitReveal.NONCE_SIZE + 1
    private const val CONTEXT_SIZE = 3 + GameSetup.GAME_SIZE
    private const val NOT_YET = -1
    private const val MAX_CARD = 0xFFFF
    private const val BYTE = 0xFF
    private const val BYTE_BITS = 8
    private val PICKS = 0..1
}
