package nook.feature.play.daily

import nook.core.games.CommitReveal
import nook.core.protocol.shared.CollectionId
import nook.core.protocol.text.StrictUtf8
import nook.core.shared.SharedType
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer

/**
 * The daily question's shared collection (ADR-095, PROTOCOL.md section 12.5). Identifiers are stable forever: a phone
 * that does not list the type is never sent its operations, so an older partner simply does not see daily questions.
 */
object DailyCollection {
    /** Daily question answers: one singleton collection per pairing. */
    const val TYPE = 0x0301

    /** The one item type: one person's answer to one day's question (a register written only by its author). */
    const val ITEM_ANSWER = 1

    val id: CollectionId = CollectionId.singleton(TYPE)

    val sharedType: SharedType = SharedType(TYPE, setOf(ITEM_ANSWER))
}

/**
 * One answer register as it travels: first only a [Commit], then, once both partners have committed, a [Reveal] that
 * opens it. [day] is the calendar date as an epoch day (ADR-095 item 3), [question] the deck card identifier.
 */
sealed interface DailyValue {
    val day: Int
    val question: Int
    val commitment: ByteArray

    class Commit(override val day: Int, override val question: Int, commitment: ByteArray) : DailyValue {
        override val commitment: ByteArray = commitment.copyOf()

        override fun toString(): String = "Commit(redacted)"
    }

    class Reveal(
        override val day: Int,
        override val question: Int,
        commitment: ByteArray,
        nonce: ByteArray,
        val answer: String,
    ) : DailyValue {
        override val commitment: ByteArray = commitment.copyOf()
        val nonce: ByteArray = nonce.copyOf()

        override fun toString(): String = "Reveal(redacted)"
    }
}

/**
 * The value register bytes of [DailyCollection] (ADR-095, PROTOCOL.md section 12.5). Big-endian, nothing may follow:
 *
 * | Field | Size |
 * |-------|------|
 * | version | u8, 1 |
 * | phase | u8: 1 commit, 2 reveal |
 * | day | i32, epoch day within [DailyCalendar.FIRST_DAY]..[DailyCalendar.LAST_DAY] |
 * | question | u16, 1 to 65535 |
 * | commitment | 32 bytes |
 * | nonce | 32 bytes (reveal only) |
 * | answer length, answer | u16 1 to [DailyAnswer.MAX_BYTES], strict UTF-8 obeying [DailyAnswer] (reveal only) |
 *
 * A commitment carries no answer, no nonce and nothing derived from the answer except the hash. [decode] is total: any
 * other input gives null and the item is skipped, never shown. O(n) for n ≤ [MAX_BYTES] bytes.
 */
object DailyCodec {
    const val VERSION = 1
    private const val PHASE_COMMIT = 1
    private const val PHASE_REVEAL = 2
    private const val U8 = 0xFF
    private const val U16 = 0xFFFF
    private const val HEADER = 1 + 1 + Int.SIZE_BYTES + Short.SIZE_BYTES

    /** Bytes of a commit value. */
    const val COMMIT_BYTES = HEADER + CommitReveal.SIZE

    /** The largest encoding: a reveal with the longest answer. */
    const val MAX_BYTES = COMMIT_BYTES + CommitReveal.NONCE_SIZE + Short.SIZE_BYTES + DailyAnswer.MAX_BYTES

    fun encode(value: DailyValue): ByteArray {
        require(value.question in 1..U16 && DailyCalendar.inRange(value.day)) { "Invariant: day and question" }
        require(value.commitment.size == CommitReveal.SIZE) { "Invariant: commitment" }
        val answer = (value as? DailyValue.Reveal)?.let { requireNotNull(StrictUtf8.encode(it.answer)) }
        val size = COMMIT_BYTES + if (answer == null) 0 else CommitReveal.NONCE_SIZE + Short.SIZE_BYTES + answer.size
        val buffer = ByteBuffer.allocate(size)
        buffer.put(VERSION.toByte())
        buffer.put((if (value is DailyValue.Reveal) PHASE_REVEAL else PHASE_COMMIT).toByte())
        buffer.putInt(value.day)
        buffer.putShort(value.question.toShort())
        buffer.put(value.commitment)
        if (value is DailyValue.Reveal && answer != null) {
            require(value.nonce.size == CommitReveal.NONCE_SIZE && answer.size <= DailyAnswer.MAX_BYTES) {
                "Invariant: reveal"
            }
            buffer.put(value.nonce)
            buffer.putShort(answer.size.toShort())
            buffer.put(answer)
        }
        return buffer.array()
    }

    fun decode(bytes: ByteArray): DailyValue? {
        if (bytes.size < COMMIT_BYTES || bytes.size > MAX_BYTES) return null
        return try {
            read(ByteBuffer.wrap(bytes))
        } catch (_: BufferUnderflowException) {
            null
        }
    }

    private fun read(buffer: ByteBuffer): DailyValue? {
        val version = buffer.get().toInt() and U8
        val phase = buffer.get().toInt() and U8
        val day = buffer.getInt()
        val question = buffer.getShort().toInt() and U16
        val commitment = ByteArray(CommitReveal.SIZE).also { buffer.get(it) }
        val valid = version == VERSION && DailyCalendar.inRange(day) && question >= 1
        val value = when {
            !valid -> null
            phase == PHASE_COMMIT -> DailyValue.Commit(day, question, commitment)
            phase == PHASE_REVEAL -> reveal(buffer, day, question, commitment)
            else -> null
        }
        return value?.takeIf { !buffer.hasRemaining() }
    }

    private fun reveal(buffer: ByteBuffer, day: Int, question: Int, commitment: ByteArray): DailyValue.Reveal? {
        val nonce = ByteArray(CommitReveal.NONCE_SIZE).also { buffer.get(it) }
        val length = buffer.getShort().toInt() and U16
        if (length !in 1..DailyAnswer.MAX_BYTES || length > buffer.remaining()) return null
        val raw = ByteArray(length).also { buffer.get(it) }
        val text = StrictUtf8.decode(raw)?.takeIf(DailyAnswer::isCanonical) ?: return null
        return DailyValue.Reveal(day, question, commitment, nonce, text)
    }
}
