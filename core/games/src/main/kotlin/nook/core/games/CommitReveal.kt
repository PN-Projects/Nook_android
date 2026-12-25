package nook.core.games

import nook.core.common.platform.SecureRandomSource
import nook.core.crypto.DomainLabel
import nook.core.crypto.primitive.Sha256
import java.security.MessageDigest

/**
 * The commit-reveal primitive for hidden information (FUN_ACTIVITIES.md section 1, FR-FUN-2, ADR-095). A player first
 * shares only a commitment
 *
 * `H = SHA-256(u32 len(L) || L || u32 len(context) || context || nonce || secret)`, with L = `nook/v1/game/commit`,
 *
 * where the nonce is [NONCE_SIZE] fresh random bytes and the context names the game, the round and the player's slot
 * (so a commitment cannot be replayed in another round or copied by the other player). Once both players have
 * committed, each reveals (nonce, secret) and the other checks it with [verify]. The nonce hides low-entropy secrets
 * ("yes", a die face) from a guess-and-hash attack; SHA-256's collision resistance stops a player opening one
 * commitment two ways. Every field before the secret has a fixed or prefixed length, and the secret is last, so the
 * encoding is unambiguous.
 *
 * Cost: O(|context| + |secret|) for either function, one SHA-256 pass; no allocation beyond the hash input.
 */
object CommitReveal {
    /** Bytes of fresh randomness in every commitment. */
    const val NONCE_SIZE = 32

    /** Bytes of a commitment. */
    const val SIZE = Sha256.SIZE

    /** Largest context accepted: contexts are small fixed layouts (game, round, slot). */
    const val MAX_CONTEXT = 256

    /** Largest secret accepted: hidden information is short (an answer, a pick, a die face). */
    const val MAX_SECRET = 4096

    /** A fresh nonce from the platform's secure random source. */
    fun nonce(random: SecureRandomSource): ByteArray = random.nextBytes(NONCE_SIZE)

    /**
     * The commitment to [secret] under [context] and [nonce]. The arguments come from this phone, so a wrong size is a
     * programming error (IllegalArgumentException); partner input goes through [verify], which is total.
     */
    fun commitment(context: ByteArray, nonce: ByteArray, secret: ByteArray): ByteArray {
        require(context.size <= MAX_CONTEXT) { "Invariant: context size" }
        require(nonce.size == NONCE_SIZE) { "Invariant: nonce size" }
        require(secret.size <= MAX_SECRET) { "Invariant: secret size" }
        return digest(context, nonce, secret)
    }

    /**
     * True only when ([nonce], [secret]) opens [commitment] under [context]. Total: any wrong size is false, never an
     * exception. The comparison is constant time ([MessageDigest.isEqual]).
     */
    fun verify(commitment: ByteArray, context: ByteArray, nonce: ByteArray, secret: ByteArray): Boolean {
        val sizesOk = commitment.size == SIZE && context.size <= MAX_CONTEXT && nonce.size == NONCE_SIZE &&
            secret.size <= MAX_SECRET
        return sizesOk && MessageDigest.isEqual(commitment, digest(context, nonce, secret))
    }

    private fun digest(context: ByteArray, nonce: ByteArray, secret: ByteArray): ByteArray {
        val prefixed = ByteArray(Int.SIZE_BYTES + context.size)
        for (i in 0 until Int.SIZE_BYTES) {
            prefixed[i] = (context.size ushr ((Int.SIZE_BYTES - 1 - i) * Byte.SIZE_BITS)).toByte()
        }
        context.copyInto(prefixed, Int.SIZE_BYTES)
        return Sha256.digest(DomainLabel.GameCommit.associatedData(prefixed), nonce, secret)
    }
}
