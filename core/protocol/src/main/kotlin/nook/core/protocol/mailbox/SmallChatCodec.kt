package nook.core.protocol.mailbox

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.text.StrictUtf8

/**
 * A short text message for a closed Nook (ADR-086): the chat message's [id], the message it answers ([replyTo], or
 * null) and its [body]. [earlierWaiting]: something the sender wrote earlier while apart did not go this way and
 * arrives at the next session. The same message is delivered again later under the chat ratchet, with the same id.
 * Content: never in toString.
 */
class SmallText(id: ByteArray, replyTo: ByteArray?, val body: String, val earlierWaiting: Boolean = false) {
    val id: ByteArray = id.copyOf()
    val replyTo: ByteArray? = replyTo?.copyOf()

    init {
        require(id.size == MailboxCodec.MESSAGE_ID_SIZE) { "Invariant: message id size" }
        require(replyTo == null || replyTo.size == MailboxCodec.MESSAGE_ID_SIZE) { "Invariant: reply id size" }
        require(body.isNotEmpty()) { "Invariant: body" }
    }

    override fun equals(other: Any?): Boolean = other is SmallText && other.id.contentEquals(id) &&
        other.replyTo.contentEquals(replyTo) && other.body == body && other.earlierWaiting == earlierWaiting

    /** The same message with [earlierWaiting] set. */
    fun withEarlierWaiting(): SmallText = SmallText(id, replyTo, body, earlierWaiting = true)

    override fun hashCode(): Int = id.contentHashCode()

    override fun toString(): String = "SmallText(redacted)"
}

/**
 * SmallChat's payload and its parts (ADR-086, PROTOCOL.md section 17.1). Payload: flags (u8; bit 0, a reply id
 * follows; bit 1, earlier messages wait for the next session; other bits 0), the reply id (16 bytes, only with
 * bit 0), then the text in strict UTF-8 (at least one byte). At most [MAX_PAYLOAD] bytes, split into at most
 * [MailboxCodec.MAX_PARTS] parts, every part but the last exactly [MailboxCodec.MAX_CHUNK] bytes.
 *
 * Total: [join] yields a [SmallText] or a typed error for any input. O(payload) time and memory in both directions;
 * intermediate buffers are zeroed.
 */
object SmallChatCodec {
    const val MAX_PAYLOAD = MailboxCodec.MAX_CHUNK * MailboxCodec.MAX_PARTS
    private const val FLAG_REPLY = 1
    private const val FLAG_EARLIER = 2
    private const val ALL_FLAGS = FLAG_REPLY or FLAG_EARLIER

    /** The payload's size, or null when the text is not well-formed UTF-8 or does not fit (it goes as Waiting). */
    fun payloadSize(text: SmallText): Int? {
        val body = StrictUtf8.encode(text.body) ?: return null
        val size = 1 + (if (text.replyTo != null) MailboxCodec.MESSAGE_ID_SIZE else 0) + body.size
        body.fill(0)
        return size.takeIf { it <= MAX_PAYLOAD }
    }

    /** The parts of [text], in order, all stamped [sentAt], or null when it does not fit ([payloadSize]). */
    fun split(text: SmallText, sentAt: Long): List<MailboxMessage.SmallChat>? {
        val chunks = chunks(text) ?: return null
        return chunks.mapIndexed { part, chunk ->
            MailboxMessage.SmallChat(sentAt, text.id, part, chunks.size, chunk).also { chunk.fill(0) }
        }
    }

    /**
     * The payload of [text] cut into part-sized chunks, or null when it does not fit; the sender stamps each part as
     * it goes (protocol review L7). The caller zeroes the chunks.
     */
    fun chunks(text: SmallText): List<ByteArray>? {
        val payload = payloadOf(text) ?: return null
        return try {
            val parts = (payload.size + MailboxCodec.MAX_CHUNK - 1) / MailboxCodec.MAX_CHUNK
            List(parts) { part ->
                val from = part * MailboxCodec.MAX_CHUNK
                payload.copyOfRange(from, minOf(payload.size, from + MailboxCodec.MAX_CHUNK))
            }
        } finally {
            payload.fill(0)
        }
    }

    /**
     * The message whose parts' chunks are [chunks], in part order. PROTOCOL_INVALID_FIELD for unknown flags, an empty
     * or malformed text, or a payload over [MAX_PAYLOAD]; never throws.
     */
    fun join(id: ByteArray, chunks: List<ByteArray>): Outcome<SmallText> {
        if (id.size != MailboxCodec.MESSAGE_ID_SIZE) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val size = chunks.sumOf { it.size }
        if (size !in 2..MAX_PAYLOAD) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val payload = ByteArray(size)
        var at = 0
        for (chunk in chunks) {
            chunk.copyInto(payload, at)
            at += chunk.size
        }
        return try {
            textOf(id, payload)
        } finally {
            payload.fill(0)
        }
    }

    /** The payload of [text] (the caller zeroes it), or null when it does not fit. */
    fun payloadOf(text: SmallText): ByteArray? {
        val body = StrictUtf8.encode(text.body) ?: return null
        val reply = text.replyTo
        val head = 1 + (reply?.size ?: 0)
        if (head + body.size > MAX_PAYLOAD) return null.also { body.fill(0) }
        val out = ByteArray(head + body.size)
        out[0] = ((if (reply != null) FLAG_REPLY else 0) or (if (text.earlierWaiting) FLAG_EARLIER else 0)).toByte()
        reply?.copyInto(out, 1)
        body.copyInto(out, head)
        body.fill(0)
        return out
    }

    /** The message with [id] whose payload is [payload]: total, never throws. */
    fun textOf(id: ByteArray, payload: ByteArray): Outcome<SmallText> {
        if (id.size != MailboxCodec.MESSAGE_ID_SIZE || payload.size !in 2..MAX_PAYLOAD) {
            return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        }
        val flags = payload[0].toInt() and BYTE_MASK
        if (flags and ALL_FLAGS.inv() != 0) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val replied = flags and FLAG_REPLY != 0
        val head = 1 + if (replied) MailboxCodec.MESSAGE_ID_SIZE else 0
        if (payload.size <= head) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val reply = if (replied) payload.copyOfRange(1, head) else null
        val body = StrictUtf8.decode(payload, head, payload.size - head)
            ?: return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        return Outcome.Success(SmallText(id, reply, body, earlierWaiting = flags and FLAG_EARLIER != 0))
    }

    private const val BYTE_MASK = 0xFF
}
