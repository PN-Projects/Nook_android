package nook.core.games

import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * A game whose hidden information uses commit-reveal ([CommitReveal], ADR-095, ADR-099, ADR-120): "Would you rather",
 * "How well do you know me", "Two truths and a lie" and "On the same wavelength". It lets the Play feature keep one
 * generic flow for every such game: keep the opening (nonce and secret) on this phone, write only the commitment, and
 * write the reveal on its own once replay shows that the reveal is due ([revealDue]). The reducer, not this
 * interface, decides what is legal; these functions only read a state and build payloads.
 *
 * Every commitment payload of every sealed game has the same size whatever the secret (`tag, round, commitment`), and
 * every context starts with the game's kind, so a commitment from one game, round or slot never opens in another.
 */
interface SealedGame : GameModule {
    /** Rounds per game at most; every round number is below this and below [MAX_ROUNDS]. */
    val maxRounds: Int

    /** The commit-reveal context of [slot]'s secret in [round] of [game] (16 bytes). */
    fun context(game: ByteArray, round: Int, slot: Int): ByteArray

    /** The commit payload for [round]. */
    fun commitPayload(round: Int, commitment: ByteArray): ByteArray

    /** The reveal payload for [round]: the [nonce] and the [secret] that open the commitment. */
    fun revealPayload(round: Int, nonce: ByteArray, secret: ByteArray): ByteArray

    /** True for a secret of the right size and values for this game (for example a pick 0 or 1). O(1). */
    fun validSecret(secret: ByteArray): Boolean

    /** The round in play; equal to [rounds] once the game is over. */
    fun round(state: GameState): Int

    /** Rounds in this game. */
    fun rounds(state: GameState): Int

    /** True when [slot] may commit in the current round (its secret is asked for and not yet committed). */
    fun mayCommit(state: GameState, slot: Int): Boolean

    /** True when [slot] has committed in the current round. */
    fun committed(state: GameState, slot: Int): Boolean

    /**
     * True when [slot] committed in the current round, everything that must happen before its reveal has happened
     * (both commitments, or the partner's guess), and its secret is not revealed yet.
     */
    fun revealDue(state: GameState, slot: Int): Boolean

    /** True when [payload] is this game's commit for [round]. */
    fun isCommit(payload: ByteArray, round: Int): Boolean

    /** True when [payload] is this game's reveal for [round]. */
    fun isReveal(payload: ByteArray, round: Int): Boolean

    companion object {
        /** Rounds at most in any sealed game: bounds what a phone keeps about its own commitments. */
        const val MAX_ROUNDS = 10

        /** Bytes of a secret at most in any sealed game (an answer and a guess, a pick, a lie's position). */
        const val MAX_SECRET = 4

        /** Bytes of every sealed game's commit payload: tag, round, commitment. */
        const val COMMIT_SIZE = 2 + CommitReveal.SIZE

        /** The standard context: `kind || game (16) || round || slot`. */
        internal fun standardContext(kind: Int, game: ByteArray, round: Int, slot: Int, maxRounds: Int): ByteArray {
            require(game.size == GameSetup.GAME_SIZE && round in 0 until maxRounds && slot in GameSetup.SLOTS) {
                "Invariant: context"
            }
            val out = ByteArray(CONTEXT_SIZE)
            out[0] = kind.toByte()
            game.copyInto(out, 1)
            out[1 + GameSetup.GAME_SIZE] = round.toByte()
            out[2 + GameSetup.GAME_SIZE] = slot.toByte()
            return out
        }

        private const val CONTEXT_SIZE = 3 + GameSetup.GAME_SIZE
    }
}

/** Card identifiers in a header's parameters: big-endian u16, 1 to 65535, distinct (ADR-099, ADR-120). */
internal object CardParams {
    private const val MAX_CARD = 0xFFFF
    private const val BYTE = 0xFF
    private const val BYTE_BITS = 8

    fun encode(cards: List<Int>, maxRounds: Int): ByteArray {
        require(cards.size in 1..maxRounds && cards.all { it in 1..MAX_CARD } && cards.toSet().size == cards.size) {
            "Invariant: cards"
        }
        val out = ByteArray(cards.size * 2)
        cards.forEachIndexed { i, id ->
            out[i * 2] = (id ushr BYTE_BITS).toByte()
            out[i * 2 + 1] = id.toByte()
        }
        return out
    }

    /** The cards, or null when the parameters are not 1 to [maxRounds] distinct non-zero identifiers. Total. */
    fun decode(params: ByteArray, maxRounds: Int): IntArray? {
        if (params.isEmpty() || params.size % 2 != 0 || params.size / 2 > maxRounds) return null
        val cards = IntArray(params.size / 2) {
            ((params[it * 2].toInt() and BYTE) shl BYTE_BITS) or (params[it * 2 + 1].toInt() and BYTE)
        }
        return cards.takeIf { c -> c.all { it in 1..MAX_CARD } && c.toSet().size == c.size }
    }
}

/** Strict UTF-8 for text carried in moves: malformed bytes are refused, never replaced, so both phones agree. */
internal object StrictUtf8 {
    /** The text of [bytes], or null when they are not well-formed UTF-8. Total; O(n). */
    fun decode(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: CharacterCodingException) {
        null
    }
}
