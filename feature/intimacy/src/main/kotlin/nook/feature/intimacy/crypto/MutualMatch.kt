package nook.feature.intimacy.crypto

import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.crypto.ConstantTime
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.Sha256
import nook.core.crypto.primitive.X25519
import java.math.BigInteger

/**
 * The boundaries map's mutual match (INTIMACY_MODE.md section 3.3, ADR-109 item 6): each phone learns, for every topic,
 * only whether both people marked it Yes or Maybe, and nothing else about the partner's answers.
 *
 * It is the Diffie-Hellman private set intersection of Meadows (1986) and Huberman, Franklin and Hogg (1999), on X25519
 * (RFC 7748), with every value kept in one group (security review: a value's side, curve or twist, must say nothing):
 * - A topic t maps to a point on curve25519 itself, never its twist, by try-and-increment over public input: H(t) is
 *   the first u = SHA-256(L("nook/v1/intimacy/match") || u16 t || u8 c), c = 0, 1, ..., with the top bit cleared,
 *   that [onCurve] accepts (half of all candidates; the expected number of tries is 2). Clamped X25519 scalars are
 *   multiples of the cofactor 8, so X25519(a, H(t)) lies in the prime-order subgroup of the curve.
 * - Round 1: with a fresh secret scalar a, a phone sends X25519(a, H(t_i)) for every topic it marked Yes or Maybe, and
 *   a dummy X25519(r_i, 9) (a fresh scalar r_i times the base point) for every other topic. Every value is a point of
 *   the same prime-order subgroup, so the Legendre side of a value is the same whatever the answer (a raw random
 *   u-coordinate would land on the twist half the time and prove a No). Under the decisional Diffie-Hellman
 *   assumption in that group a real value cannot be told from a dummy, so neither the count nor the positions of the
 *   person's Yes and Maybe answers show.
 * - Round 2: each phone applies its own scalar to the partner's round-1 values: X25519(b, X25519(a, H)) =
 *   X25519(a, X25519(b, H)), because X25519 scalar multiplication commutes. A partner value that is not on the curve
 *   is refused before this (the ledger voids that run, failing closed).
 * - Topic i is mutual exactly when the partner's round-2 value for this phone's round-1 value i equals this phone's
 *   round-2 value for the partner's round-1 value i (compared in constant time).
 *
 * What it does not hide (honest claims, CLAUDE.md rule 20): a person who marked a topic Yes or Maybe and does not see
 * it as mutual can infer that the partner did not; that is inherent in any mutual-match reveal. A partner who marks
 * every topic Yes learns this person's set, as with any mutual match. A partner build that sends wrong round-2 values
 * can only hide matches (the same as answering No); one that never replies learns the mutual set from this phone's
 * reply while this phone keeps waiting (a one-sided abort, ADR-109 item 6).
 *
 * Cost: per topic and round one or two SHA-256 (expected), one Legendre symbol (a 255-bit modular exponentiation, on
 * public values only) and one X25519; O(n) for n topics (at most [MAX_TOPICS]).
 */
internal object MutualMatch {
    const val VALUE_SIZE = X25519.KEY_SIZE

    /** Topics in one exchange: the value of two rounds must fit one shared register (PROTOCOL.md section 12.4). */
    const val MAX_TOPICS = 24

    /** Candidates tried per topic: the chance that 256 all fall on the twist is 2^-256. */
    private const val MAX_TRIES = 256

    private const val DUMMY_TRIES = 4
    private const val TOP_BIT_MASK = 0x7F
    private const val TOP_BIT = 0x80
    private val FIELD: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val MONTGOMERY_A: BigInteger = BigInteger.valueOf(486_662)
    private val EULER: BigInteger = FIELD.subtract(BigInteger.ONE).shiftRight(1)

    /** The base point's u-coordinate (RFC 7748 section 4.1), little-endian. */
    private val BASE = ByteArray(VALUE_SIZE).also { it[0] = 9 }

    /** The u-coordinate of topic [topic] (1-based identifier), always on the curve. Public input: not constant time. */
    fun point(topic: Int): ByteArray {
        for (counter in 0 until MAX_TRIES) {
            val context = byteArrayOf((topic ushr Byte.SIZE_BITS).toByte(), topic.toByte(), counter.toByte())
            val u = Sha256.digest(DomainLabel.IntimacyMatch.associatedData(context))
            u[VALUE_SIZE - 1] = (u[VALUE_SIZE - 1].toInt() and TOP_BIT_MASK).toByte()
            if (onCurve(u)) return u
        }
        // 2^-256 per topic, and the 24 topics are fixed and checked by MutualMatchTest.
        error("Invariant: topic maps onto the curve")
    }

    /**
     * True when [u] is a canonical u-coordinate (32 bytes, top bit clear, below p) of a point on curve25519 itself:
     * u^3 + 486662 u^2 + u is zero or a square mod p (one Legendre symbol, Euler's criterion). Used on public values
     * only (topic hashes and the partner's round 1), so it need not be constant time. O(1): one 255-bit exponentiation.
     */
    fun onCurve(u: ByteArray): Boolean {
        if (u.size != VALUE_SIZE || u[VALUE_SIZE - 1].toInt() and TOP_BIT != 0) return false
        val x = BigInteger(1, u.reversedArray())
        if (x >= FIELD) return false
        val rhs = x.multiply(x).add(MONTGOMERY_A.multiply(x)).add(BigInteger.ONE).multiply(x).mod(FIELD)
        return rhs.signum() == 0 || rhs.modPow(EULER, FIELD) == BigInteger.ONE
    }

    /**
     * Round 1 for [topics] (identifiers in exchange order) where [inSet] marks Yes or Maybe. A value whose X25519 fails
     * (a point of low order, practically never) is replaced by a dummy, which can only mean "no match".
     */
    fun round1(
        scalar: SecretBytes,
        topics: IntArray,
        inSet: BooleanArray,
        random: SecureRandomSource,
    ): List<ByteArray> {
        require(topics.size == inSet.size && topics.size <= MAX_TOPICS) { "Invariant: topic count" }
        return topics.indices.map { i ->
            if (inSet[i]) blind(scalar, point(topics[i])) ?: dummy(random) else dummy(random)
        }
    }

    /**
     * Round 2: this phone's scalar over the partner's round-1 values, in their order. The caller has checked them with
     * [onCurve]; a value X25519 refuses becomes a dummy (no match).
     */
    fun round2(scalar: SecretBytes, partnerRound1: List<ByteArray>, random: SecureRandomSource): List<ByteArray> =
        partnerRound1.map { value -> blind(scalar, value) ?: dummy(random) }

    /** True when every value of a partner's round 1 is on the curve; anything else voids the run. O(n). */
    fun allOnCurve(values: List<ByteArray>): Boolean = values.all(::onCurve)

    /**
     * Topic i is mutual when [partnerReply] (the partner's round 2 over this phone's round 1) equals [myReply] (this
     * phone's round 2 over the partner's round 1) at i. Lists of another length match nothing.
     */
    fun matches(myReply: List<ByteArray>, partnerReply: List<ByteArray>): BooleanArray {
        if (myReply.size != partnerReply.size) return BooleanArray(myReply.size)
        return BooleanArray(myReply.size) { i -> ConstantTime.equals(myReply[i], partnerReply[i]) }
    }

    /** X25519(scalar, u) as plain bytes, or null when X25519 refuses (wrong size, low order, all-zero result). */
    fun blind(scalar: SecretBytes, u: ByteArray): ByteArray? = when (val agreed = X25519.agree(scalar, u)) {
        is Outcome.Failure -> null
        is Outcome.Success -> agreed.value.use { it.read { bytes -> bytes.copyOf() } }
    }

    /**
     * A dummy value: a fresh secret scalar times the base point, a uniformly random element of the same prime-order
     * subgroup as every real value (never raw random bytes, which fall on the twist half the time).
     */
    private fun dummy(random: SecureRandomSource): ByteArray {
        repeat(DUMMY_TRIES) {
            SecretBytes.random(VALUE_SIZE, random).use { r -> blind(r, BASE) }?.let { return it }
        }
        // A clamped scalar times the base point is never the identity: X25519 cannot refuse a fresh key here.
        error("Invariant: the base point blinds")
    }
}
