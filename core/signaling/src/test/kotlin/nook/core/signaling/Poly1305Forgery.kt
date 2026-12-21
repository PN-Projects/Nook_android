package nook.core.signaling

import java.math.BigInteger

/**
 * Test-only attack tool (re-review 5, H-1): anyone who knows an XChaCha20-Poly1305 key can change a sealed frame and
 * keep its tag, because Poly1305 is a polynomial in the message blocks evaluated at a point r that the key holder can
 * compute. Changing one ciphertext block and solving for a compensating block leaves the polynomial, and so the tag,
 * unchanged; the result still passes AEAD. Every holder of a pairing invitation can derive the direction keys, so a
 * frame's tag is not its identity.
 *
 * Implements HChaCha20 and the ChaCha20 block function (RFC 8439 section 2.3, draft-irtf-cfrg-xchacha section 2.2)
 * only to derive r; the AEAD layout is RFC 8439 section 2.8 with Tink's sealed form nonce ‖ ciphertext ‖ tag.
 */
internal object Poly1305Forgery {
    private const val BLOCK = 16
    private const val NONCE = 24
    private const val TAG = 16
    private const val MAX_TRIES = 255
    private val P: BigInteger = BigInteger.ONE.shiftLeft(130).subtract(BigInteger.valueOf(5))
    private val HIGH_BIT: BigInteger = BigInteger.ONE.shiftLeft(128)

    /**
     * Returns a copy of [sealed] whose ciphertext blocks [first] and [second] (0-based, within the ciphertext) differ
     * but whose tag is unchanged, so it still opens under [key] with [associatedData].
     */
    fun sameTag(key: ByteArray, sealed: ByteArray, associatedData: ByteArray, first: Int, second: Int): ByteArray {
        require(second > first) { "blocks in order" }
        val nonce = sealed.copyOfRange(0, NONCE)
        val ciphertext = sealed.copyOfRange(NONCE, sealed.size - TAG)
        val r = polyR(key, nonce)
        val blocks = macBlocks(associatedData, ciphertext)
        val adBlocks = (associatedData.size + BLOCK - 1) / BLOCK
        val a = adBlocks + first
        val b = adBlocks + second
        val ratio = r.modPow(BigInteger.valueOf((b - a).toLong()), P)
        for (flip in 1..MAX_TRIES) {
            val changed = blocks[a].xor(BigInteger.valueOf(flip.toLong()))
            val delta = changed.subtract(blocks[a])
            val compensated = blocks[b].subtract(delta.multiply(ratio)).mod(P)
            if (compensated >= HIGH_BIT && compensated < HIGH_BIT.shiftLeft(1)) {
                val out = sealed.copyOf()
                le(changed.subtract(HIGH_BIT)).copyInto(out, NONCE + first * BLOCK)
                le(compensated.subtract(HIGH_BIT)).copyInto(out, NONCE + second * BLOCK)
                return out
            }
        }
        error("no compensating block found in $MAX_TRIES tries")
    }

    /** The Poly1305 blocks of RFC 8439 section 2.8, each with its 2^128 marker bit, as integers. */
    private fun macBlocks(ad: ByteArray, ciphertext: ByteArray): List<BigInteger> {
        val data = padded(ad) + padded(ciphertext) + le64(ad.size.toLong()) + le64(ciphertext.size.toLong())
        return (data.indices step BLOCK).map { fromLe(data.copyOfRange(it, it + BLOCK)).add(HIGH_BIT) }
    }

    private fun polyR(key: ByteArray, nonce: ByteArray): BigInteger {
        val subkey = hChaCha(key, nonce.copyOfRange(0, BLOCK))
        val words = intArrayOf(0, 0, word(nonce, BLOCK), word(nonce, BLOCK + 4))
        val block0 = chachaBlock(subkey, words)
        val clamp = BigInteger("0ffffffc0ffffffc0ffffffc0fffffff", BLOCK)
        return fromLe(block0.copyOfRange(0, BLOCK)).and(clamp)
    }

    private fun hChaCha(key: ByteArray, nonce16: ByteArray): ByteArray {
        val state = initial(key, IntArray(4) { word(nonce16, 4 * it) })
        rounds(state)
        return (intArrayOf(0, 1, 2, 3, 12, 13, 14, 15).map { state[it] }).flatMap { le32(it).toList() }.toByteArray()
    }

    private fun chachaBlock(key: ByteArray, words: IntArray): ByteArray {
        val start = initial(key, words)
        val state = start.copyOf()
        rounds(state)
        return IntArray(16) { state[it] + start[it] }.flatMap { le32(it).toList() }.toByteArray()
    }

    private fun initial(key: ByteArray, words: IntArray): IntArray = IntArray(16).also { s ->
        intArrayOf(0x61707865, 0x3320646e, 0x79622d32, 0x6b206574).copyInto(s)
        for (i in 0 until 8) s[4 + i] = word(key, 4 * i)
        words.copyInto(s, 12)
    }

    private fun rounds(s: IntArray) = repeat(10) {
        quarter(s, 0, 4, 8, 12)
        quarter(s, 1, 5, 9, 13)
        quarter(s, 2, 6, 10, 14)
        quarter(s, 3, 7, 11, 15)
        quarter(s, 0, 5, 10, 15)
        quarter(s, 1, 6, 11, 12)
        quarter(s, 2, 7, 8, 13)
        quarter(s, 3, 4, 9, 14)
    }

    private fun quarter(s: IntArray, a: Int, b: Int, c: Int, d: Int) {
        s[a] += s[b]
        s[d] = (s[d] xor s[a]).rotateLeft(16)
        s[c] += s[d]
        s[b] = (s[b] xor s[c]).rotateLeft(12)
        s[a] += s[b]
        s[d] = (s[d] xor s[a]).rotateLeft(8)
        s[c] += s[d]
        s[b] = (s[b] xor s[c]).rotateLeft(7)
    }

    private fun word(b: ByteArray, o: Int): Int =
        (b[o].toInt() and 0xff) or ((b[o + 1].toInt() and 0xff) shl 8) or
            ((b[o + 2].toInt() and 0xff) shl 16) or ((b[o + 3].toInt() and 0xff) shl 24)

    private fun le32(v: Int) = ByteArray(4) { (v ushr (8 * it)).toByte() }

    private fun le64(v: Long) = ByteArray(8) { (v ushr (8 * it)).toByte() }

    private fun padded(b: ByteArray) = b.copyOf((b.size + BLOCK - 1) / BLOCK * BLOCK)

    private fun fromLe(b: ByteArray) = BigInteger(1, b.reversedArray())

    private fun le(v: BigInteger): ByteArray {
        val big = v.toByteArray().let { if (it.size > BLOCK) it.copyOfRange(it.size - BLOCK, it.size) else it }
        return ByteArray(BLOCK).also { out -> big.reversedArray().copyInto(out) }
    }
}
