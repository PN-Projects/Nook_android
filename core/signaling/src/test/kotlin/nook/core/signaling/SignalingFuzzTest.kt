package nook.core.signaling

import io.kotest.property.RandomSource
import nook.core.common.error.ErrorCode
import nook.core.common.error.ErrorFamily
import nook.core.common.result.Outcome
import nook.core.crypto.DomainLabel
import nook.core.protocol.signaling.SignalingBodies
import nook.core.protocol.signaling.SignalingEnvelope
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.random.Random

/**
 * Fuzzes the whole inbound path (parse, plausibility, tag, signature, window, decrypt, unpad, sealed counter,
 * plaintext decode) in four modes, so every stage and its failure branch is reached:
 * 1. raw mutations of authentic frames (mostly stopped by structure, tag or signature);
 * 2. mutations of the sealed part, re-signed and re-masked with the real sender key (decryption fails);
 * 3. mutated plaintext content sealed validly by the real sender, with fresh or replayed counters (reach the replay
 *    check and [SignalingBodies.decodePlaintext]);
 * 4. validly sealed but corrupted padding (reach the unpadding failure branch).
 * Every result must be a value or a Protocol, Signaling or Crypto error, never an exception.
 * Budget: `-Pnook.fuzzSeconds=N` (default 3).
 */
class SignalingFuzzTest {
    private val seconds = System.getProperty("nook.fuzzSeconds")?.toLongOrNull() ?: 3L
    private val seed = System.getProperty("nook.fuzzSeed")?.toLongOrNull() ?: System.nanoTime()

    @Test
    fun `the opener survives mutated, re-signed and validly sealed corrupt frames`() {
        val couple = Couple(seed = 77)
        val clock = clockAt()
        val now = clock.nowEpochMillis()
        val random = SeededRandomSource(seed)
        val aliceKeyring = couple.aliceKeyring()
        val sealer = SignalingSealer(aliceKeyring, random)
        val nonce = SessionNonce.random(random)
        val messages = (0 until 32).map { SignalingArbs.messages.sample(RandomSource.seeded(seed + it)).value }
        val corpus = messages.map { sealer.seal(it, nonce, now).value() }
        // Templates with a placeholder counter; each use writes a fresh (or replayed) one.
        val contents = messages.map { SignalingBodies.encodePlaintext(nonce.bytes, 1, it).value() }
        val opener = SignalingOpener(couple.bobKeyring(), clock, ReplayWindow(capacity = 4096))
        val rng = Random(seed)
        val allowed = setOf(ErrorFamily.Protocol, ErrorFamily.Signaling, ErrorFamily.Crypto)
        val deadline = System.nanoTime() + seconds * 1_000_000_000L
        val stats = LongArray(STAT_COUNT)
        var lastCounter = 1L
        fun counter(): Long {
            if (rng.nextInt(REPLAY_ODDS) != 0) lastCounter = aliceKeyring.nextCounter(now)
            return lastCounter
        }
        do {
            val mode = rng.nextInt(MODES)
            val input = when (mode) {
                0 -> mutate(corpus[rng.nextInt(corpus.size)].copyOf(), rng)
                1 -> resign(mutateSealed(corpus[rng.nextInt(corpus.size)].copyOf(), rng), aliceKeyring)
                2 -> {
                    val content = contents[rng.nextInt(contents.size)].copyOf().withCounter(counter())
                    when (val sealed = sealer.sealContent(mutateContent(content, rng), rng.nextInt(2), now)) {
                        is Outcome.Success -> sealed.value
                        is Outcome.Failure -> continue // content grown past the largest bucket
                    }
                }
                else -> {
                    val content = contents[rng.nextInt(contents.size)].copyOf().withCounter(counter())
                    val padded = SignalingEnvelope.padding.pad(content).value()
                    sealer.sealPadded(corruptPadding(padded, content.size, rng), rng.nextInt(2), now).value()
                }
            }
            val outcome = try {
                opener.open(input)
            } catch (thrown: Throwable) {
                throw AssertionError("opener threw (seed $seed, mode $mode): $thrown", thrown)
            }
            when (outcome) {
                is Outcome.Success -> stats[ACCEPTED]++
                is Outcome.Failure -> {
                    assertTrue("unexpected ${outcome.error} (seed $seed)", outcome.error.code.family in allowed)
                    if (outcome.error.code == ErrorCode.SIGNALING_AUTHENTICATED_FRAME_INVALID) stats[POST_SIGNATURE]++
                    if (outcome.error.code == ErrorCode.SIGNALING_REPLAY_REJECTED) stats[REPLAYS]++
                }
            }
            stats[EXECUTIONS]++
        } while (System.nanoTime() < deadline)
        println(
            "fuzz[opener] seed=$seed executions=${stats[EXECUTIONS]} accepted=${stats[ACCEPTED]} " +
                "post-signature-failures=${stats[POST_SIGNATURE]} replays=${stats[REPLAYS]}",
        )
        assertTrue("decode stage reached", stats[ACCEPTED] > 0 && stats[POST_SIGNATURE] > 0)
    }

    private fun mutate(frame: ByteArray, rng: Random): ByteArray = when (rng.nextInt(4)) {
        0 -> frame.also { it[rng.nextInt(it.size)] = rng.nextInt(256).toByte() }
        1 -> frame.copyOf(rng.nextInt(frame.size))
        2 -> frame + ByteArray(rng.nextInt(1, 32)).also(rng::nextBytes)
        else -> ByteArray(rng.nextInt(SignalingEnvelope.MAX_FRAME_SIZE + 2)).also(rng::nextBytes)
    }

    /** Mutates only the sealed part, so a re-signed frame reaches decryption. */
    private fun mutateSealed(frame: ByteArray, rng: Random): ByteArray = frame.also {
        val sealedStart = SignalingEnvelope.HEADER_SIZE
        val signatureStart = it.size - SignalingEnvelope.SIGNATURE_SIZE
        repeat(rng.nextInt(1, 4)) { _ -> it[rng.nextInt(sealedStart, signatureStart)] = rng.nextInt(256).toByte() }
    }

    /** Byte changes (often in the type id or counter), truncation or extension of a valid plaintext content. */
    private fun mutateContent(content: ByteArray, rng: Random): ByteArray = when (rng.nextInt(5)) {
        0 -> content.also { it[TYPE_OFFSET] = rng.nextInt(256).toByte() }
        1 -> content.copyOf(rng.nextInt(content.size + 1))
        2 -> content + ByteArray(rng.nextInt(1, 32)).also(rng::nextBytes)
        3 -> content.also { it[rng.nextInt(COUNTER_OFFSET, TYPE_OFFSET)] = rng.nextInt(256).toByte() }
        else -> content.also { bytes ->
            repeat(rng.nextInt(1, 4)) { bytes[rng.nextInt(bytes.size)] = rng.nextInt(256).toByte() }
        }
    }

    /** A wrong length prefix, or a non-zero byte in the padding of a bucket-sized plaintext. */
    private fun corruptPadding(padded: ByteArray, contentSize: Int, rng: Random): ByteArray = padded.also {
        val paddingStart = LENGTH_PREFIX + contentSize
        if (rng.nextBoolean() || paddingStart >= it.size) {
            ByteBuffer.wrap(it, 0, LENGTH_PREFIX).putShort(rng.nextInt(contentSize + 1, 1 shl 16).toShort())
        } else {
            it[rng.nextInt(paddingStart, it.size)] = rng.nextInt(1, 256).toByte()
        }
    }

    private fun ByteArray.withCounter(counter: Long): ByteArray = also {
        ByteBuffer.wrap(it, COUNTER_OFFSET, Long.SIZE_BYTES).putLong(counter)
    }

    private fun resign(frame: ByteArray, keyring: SignalingKeyring): ByteArray {
        val parsed = SignalingEnvelope.parse(frame)
        if (parsed !is Outcome.Success) return frame
        val signed = parsed.value.signedBytes()
        val signature = keyring.sign(DomainLabel.SignalingSignature.associatedData(signed)).value()
        val salt = parsed.value.header.frameSalt.toByteArray()
        xorInPlace(signature, keyring.signatureMask(fromLocal = true, salt, signed).value())
        return SignalingEnvelope.assemble(parsed.value.headerBytes(), parsed.value.sealed(), signature)
    }

    private companion object {
        const val COUNTER_OFFSET = SignalingEnvelope.SESSION_NONCE_SIZE
        const val TYPE_OFFSET = COUNTER_OFFSET + Long.SIZE_BYTES
        const val LENGTH_PREFIX = 2
        const val MODES = 4
        const val REPLAY_ODDS = 8
        const val STAT_COUNT = 4
        const val EXECUTIONS = 0
        const val ACCEPTED = 1
        const val POST_SIGNATURE = 2
        const val REPLAYS = 3
    }
}
