package nook.feature.together

import nook.core.common.result.Outcome
import nook.core.protocol.chat.MessageId
import nook.core.protocol.together.PulsePattern
import nook.core.protocol.together.TalkAnswer
import nook.core.protocol.together.TogetherCodec
import nook.core.protocol.together.TogetherMessage
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer

/**
 * How [TogetherBook] is kept in the encrypted database between runs (ADR-087). Local only, never sent. Layout,
 * big-endian: version (u8, 2), flags (u8: bit 1 a free window follows), [from i64, until i64], outbox count (u8) and
 * per entry left (u8 0 or 1), length (u8) and one Together wire message; card count (u8) and per card kind (u8:
 * 1 pulse, 2 ask, 3 reply), id (16), at (i64), received (i64), then pattern (u8) and count (u16), nothing, or answer
 * (u8) and free (u8); seen count (u8) and ids (16 each); open question count (u8) and ids (16 each). Version 1 (an
 * "asking" flag without the question ids) was never released and reads as empty.
 *
 * [decode] is total: anything it cannot read whole (another version, a bound exceeded, a torn write) gives null, and
 * the state starts empty rather than wrong. O(n) in the state, which the book's limits bound to about 3.5 KiB.
 */
internal object TogetherStateCodec {
    private const val VERSION = 2
    private const val HAS_FREE = 2
    private const val PULSE = 1
    private const val ASK = 2
    private const val REPLY = 3
    private const val BYTE_MASK = 0xFF
    private const val SHORT_MASK = 0xFFFF

    /** Version, flags, the window, four counts, and each list at its bound with its largest entries. */
    private const val MAX_SIZE = 2 + 16 + 4 +
        TogetherLimits.MAX_OUTBOX * (2 + TogetherCodec.MAX_MESSAGE) +
        TogetherLimits.MAX_CARDS * (1 + MessageId.SIZE + 16 + 3) +
        TogetherLimits.MAX_SEEN * MessageId.SIZE +
        TogetherLimits.MAX_OPEN_ASKS * MessageId.SIZE

    fun encode(book: TogetherBook): ByteArray {
        val out = ByteBuffer.allocate(MAX_SIZE)
        val free = book.free
        out.put(VERSION.toByte())
        out.put((if (free != null) HAS_FREE else 0).toByte())
        free?.let { out.putLong(it.fromMillis).putLong(it.untilMillis) }
        val outbox = book.outbox
        out.put(outbox.size.toByte())
        outbox.forEach { entry ->
            val wire = (TogetherCodec.encode(entry.message) as Outcome.Success).value
            out.put((if (entry.left) 1 else 0).toByte()).put(wire.size.toByte()).put(wire)
        }
        val cards = book.cards
        out.put(cards.size.toByte())
        cards.forEach { card -> putCard(out, card) }
        val seen = book.seen
        out.put(seen.size.toByte())
        seen.forEach { out.put(it.bytes) }
        val asked = book.asked
        out.put(asked.size.toByte())
        asked.forEach { out.put(it.bytes) }
        return out.array().copyOf(out.position())
    }

    fun decode(bytes: ByteArray): TogetherBook? {
        if (bytes.size > MAX_SIZE) return null
        val input = ByteBuffer.wrap(bytes)
        return try {
            read(input).takeIf { !input.hasRemaining() }
        } catch (_: BufferUnderflowException) {
            null
        }
    }

    private fun read(input: ByteBuffer): TogetherBook? {
        val flags = readHeader(input) ?: return null
        val free = if (flags and HAS_FREE != 0) FreeWindow(input.long, input.long) else null
        val outbox = input.list(TogetherLimits.MAX_OUTBOX) { readOutgoing(it) } ?: return null
        val cards = input.list(TogetherLimits.MAX_CARDS) { readCard(it) } ?: return null
        val seen = input.list(TogetherLimits.MAX_SEEN) { it.id() } ?: return null
        val asked = input.list(TogetherLimits.MAX_OPEN_ASKS) { it.id() } ?: return null
        return TogetherBook(outbox, cards, seen, free, asked)
    }

    /** Reads the version byte and the flags; null for another version or an unknown flag bit. */
    private fun readHeader(input: ByteBuffer): Int? {
        if (input.u8() != VERSION) return null
        return input.u8().takeIf { it and HAS_FREE.inv() == 0 }
    }

    /** Reads a count (at most [max]) then that many items; null when the count or any item is invalid. O(count). */
    private inline fun <T : Any> ByteBuffer.list(max: Int, item: (ByteBuffer) -> T?): List<T>? {
        val size = count(max) ?: return null
        val items = ArrayList<T>(size)
        repeat(size) { items += item(this) ?: return null }
        return items
    }

    private fun readOutgoing(input: ByteBuffer): Outgoing? {
        val left = when (input.u8()) {
            0 -> false
            1 -> true
            else -> return null
        }
        val wire = ByteArray(input.u8())
        input.get(wire)
        val message = (TogetherCodec.decode(wire) as? Outcome.Success)?.value ?: return null
        return Outgoing(message, left).takeIf { message !is TogetherMessage.Ack }
    }

    private fun putCard(out: ByteBuffer, card: TogetherCard) {
        val kind = when (card) {
            is TogetherCard.Pulse -> PULSE
            is TogetherCard.Ask -> ASK
            is TogetherCard.Reply -> REPLY
        }
        out.put(kind.toByte()).put(card.id.bytes).putLong(card.atMillis).putLong(card.receivedAtMillis)
        when (card) {
            is TogetherCard.Pulse -> out.put(card.pattern.wire.toByte()).putShort(card.count.toShort())
            is TogetherCard.Ask -> Unit
            is TogetherCard.Reply -> out.put(card.answer.wire.toByte()).put((if (card.freeToTalk) 1 else 0).toByte())
        }
    }

    private fun readCard(input: ByteBuffer): TogetherCard? {
        val kind = input.u8()
        val id = input.id()
        val at = input.long
        val received = input.long
        return when (kind) {
            PULSE -> {
                val pattern = PulsePattern.of(input.u8()) ?: return null
                val count = input.short.toInt() and SHORT_MASK
                if (count !in 1..TogetherLimits.MAX_CARD_COUNT) return null
                TogetherCard.Pulse(id, at, received, pattern, count)
            }
            ASK -> TogetherCard.Ask(id, at, received)
            REPLY -> {
                val answer = TalkAnswer.of(input.u8()) ?: return null
                val free = when (input.u8()) {
                    0 -> false
                    1 -> true
                    else -> return null
                }
                TogetherCard.Reply(id, at, received, answer, free)
            }
            else -> null
        }
    }

    private fun ByteBuffer.u8(): Int = get().toInt() and BYTE_MASK

    private fun ByteBuffer.count(max: Int): Int? = u8().takeIf { it <= max }

    private fun ByteBuffer.id(): MessageId {
        val raw = ByteArray(MessageId.SIZE)
        get(raw)
        return checkNotNull(MessageId.fromBytes(raw))
    }
}
