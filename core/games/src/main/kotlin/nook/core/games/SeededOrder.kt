package nook.core.games

import nook.core.crypto.DomainLabel
import nook.core.crypto.primitive.Sha256

/**
 * Orders both phones agree on without talking (FUN_ACTIVITIES.md section 1, ADR-095): a permutation is a pure function
 * of a shared seed, so the daily question, a Housie ticket or a deck shuffle comes out the same on both phones.
 *
 * The stream is SHA-256 in counter mode, `SHA-256(u32 len(L) || L || seed || u32 counter)` with L =
 * `nook/v1/game/order`, read as big-endian u32 words. [permutation] is a Fisher-Yates shuffle whose draws use rejection
 * sampling, so every permutation is equally likely (no modulo bias). Not secret: anyone with the seed gets the order.
 *
 * Cost: [permutation] is O(n) time (one SHA-256 per 8 draws, rejection adds a constant factor below 2) and O(n) space.
 */
object SeededOrder {
    /** Largest order computed: decks and boards are small, so a larger request is a programming error. */
    const val MAX_SIZE = 4096

    /** Largest seed accepted (seeds are a digest plus a short round number). */
    const val MAX_SEED = 256

    /** A permutation of 0 until [size] determined by [seed] alone. */
    fun permutation(seed: ByteArray, size: Int): IntArray {
        require(size in 0..MAX_SIZE) { "Invariant: order size" }
        require(seed.size <= MAX_SEED) { "Invariant: seed size" }
        val order = IntArray(size) { it }
        val stream = Stream(seed)
        for (i in size - 1 downTo 1) {
            val j = stream.below(i + 1)
            val swap = order[i]
            order[i] = order[j]
            order[j] = swap
        }
        return order
    }

    /** Deterministic u32 words from SHA-256 in counter mode. */
    private class Stream(seed: ByteArray) {
        private val prefix = DomainLabel.GameOrder.associatedData(seed)
        private var counter = 0
        private var block = ByteArray(0)
        private var offset = 0

        /** A uniform integer in 0 until [bound] (1..2^31-1), by rejection from 32-bit words. */
        fun below(bound: Int): Int {
            val range = 1L shl Int.SIZE_BITS
            val limit = range - range % bound
            while (true) {
                val word = next()
                if (word < limit) return (word % bound).toInt()
            }
        }

        private fun next(): Long {
            if (offset == block.size) {
                val count = ByteArray(Int.SIZE_BYTES)
                for (i in 0 until Int.SIZE_BYTES) count[i] = (counter ushr ((Int.SIZE_BYTES - 1 - i) * BITS)).toByte()
                counter++
                block = Sha256.digest(prefix, count)
                offset = 0
            }
            var word = 0L
            repeat(Int.SIZE_BYTES) { word = (word shl BITS) or (block[offset++].toLong() and MASK) }
            return word
        }
    }

    private const val BITS = 8
    private const val MASK = 0xFFL
}

/**
 * A seed both partners compute alike from the pairing (ADR-095): SHA-256 over `nook/v1/game/pair-seed` and the two
 * identity signing public keys in unsigned byte order, so the result does not depend on which phone computes it. The
 * keys are public, so the seed is not secret; it only makes the couple's order their own.
 */
object PairSeed {
    /** Bytes of the seed. */
    const val SIZE = Sha256.SIZE

    /** Largest public key accepted (Ed25519 keys are 32 bytes). */
    const val MAX_KEY = 128

    /** The pairing's seed, or null when a key is empty or larger than [MAX_KEY]. O(key size). */
    fun of(keyA: ByteArray, keyB: ByteArray): ByteArray? {
        if (keyA.size !in 1..MAX_KEY || keyB.size !in 1..MAX_KEY) return null
        val (low, high) = if (compareUnsigned(keyA, keyB) <= 0) keyA to keyB else keyB to keyA
        val context = ByteArray(2 + low.size + high.size)
        context[0] = low.size.toByte()
        low.copyInto(context, 1)
        context[1 + low.size] = high.size.toByte()
        high.copyInto(context, 2 + low.size)
        return Sha256.digest(DomainLabel.GamePairSeed.associatedData(context))
    }

    private fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
        for (i in 0 until minOf(a.size, b.size)) {
            val diff = (a[i].toInt() and BYTE) - (b[i].toInt() and BYTE)
            if (diff != 0) return diff
        }
        return a.size - b.size
    }

    private const val BYTE = 0xFF
}
