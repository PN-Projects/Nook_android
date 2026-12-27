package nook.core.protocol.mailbox

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.location.LocationCodec
import nook.core.protocol.location.LocationMessage
import nook.core.protocol.location.ShareMode
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireReader
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/**
 * Which one-time key sealed a mailbox frame (ADR-067): a [tag] naming the generation for that day only (8 bytes
 * derived from the generation's secret tag key and the day, so a broker cannot link two days, or two sessions, of the
 * same couple through it), the sender's UTC [day] and the [index] within that day's chain. Sent in the clear and bound
 * into the ciphertext as associated data.
 */
class MailboxHeader(tag: ByteArray, val day: Long, val index: Long) {
    val tag: ByteArray = tag.copyOf()

    init {
        require(tag.size == MailboxCodec.TAG_SIZE) { "Invariant: tag size" }
        require(day in 0..MailboxCodec.MAX_DAY && index in 0..MailboxCodec.MAX_INDEX) { "Invariant: header ranges" }
    }

    /** The header's wire bytes, which are also the associated data of its ciphertext. */
    fun encode(): ByteArray = WireWriter(MailboxCodec.HEADER_SIZE)
        .u8(MailboxCodec.VERSION).bytes(tag).u32(day).u32(index).toByteArray()

    override fun equals(other: Any?): Boolean =
        other is MailboxHeader && other.tag.contentEquals(tag) && other.day == day && other.index == index

    override fun hashCode(): Int = (tag.contentHashCode() * 31 + day.hashCode()) * 31 + index.hashCode()

    override fun toString(): String = "MailboxHeader(day=$day, index=$index)"
}

/**
 * A mailbox frame as published to a broker: the header, the sealed, padded message, and the sender's Ed25519
 * [signature] over both under its generation's signing key, whose public half alone the receiver keeps (ADR-067), so
 * the receiving key tier cannot be used to forge frames.
 */
class MailboxFrame(val header: MailboxHeader, sealed: ByteArray, signature: ByteArray) {
    val sealed: ByteArray = sealed.copyOf()
    val signature: ByteArray = signature.copyOf()

    init {
        require(sealed.size == MailboxCodec.SEALED_SIZE) { "Invariant: sealed size" }
        require(signature.size == MailboxCodec.SIGNATURE_SIZE) { "Invariant: signature size" }
    }

    override fun toString(): String = "MailboxFrame(redacted)"
}

/**
 * A mailbox message, inside the ciphertext (PROTOCOL.md section 17). [sentAt] is the sender's clock, in
 * milliseconds since the epoch: the receiver drops frames outside its freshness window.
 */
sealed interface MailboxMessage {
    val sentAt: Long

    /** A call invitation: the session nonce of the caller's attempt, so answering joins exactly that call. */
    class Hello(override val sentAt: Long, nonce: ByteArray) : MailboxMessage {
        val nonce: ByteArray = nonce.copyOf()

        init {
            require(nonce.size == MailboxCodec.NONCE_SIZE) { "Invariant: nonce size" }
        }

        override fun equals(other: Any?): Boolean =
            other is Hello && other.sentAt == sentAt && other.nonce.contentEquals(nonce)

        override fun hashCode(): Int = 31 * sentAt.hashCode() + nonce.contentHashCode()

        override fun toString(): String = "Hello(redacted)"
    }

    /** "Thinking of you": no content at all. */
    data class Nudge(override val sentAt: Long) : MailboxMessage

    /**
     * Something new waits in Nook (ADR-083): the sender stored a message while the two phones had no session. No
     * content, no count, no kind of message: the receiver only shows its neutral "New message" notification.
     */
    data class Waiting(override val sentAt: Long) : MailboxMessage

    /** The caller gave up the call [nonce] invited to: the partner's closed Nook stops ringing for it. */
    class Cancel(override val sentAt: Long, nonce: ByteArray) : MailboxMessage {
        val nonce: ByteArray = nonce.copyOf()

        init {
            require(nonce.size == MailboxCodec.NONCE_SIZE) { "Invariant: nonce size" }
        }

        override fun equals(other: Any?): Boolean =
            other is Cancel && other.sentAt == sentAt && other.nonce.contentEquals(nonce)

        override fun hashCode(): Int = 31 * sentAt.hashCode() + nonce.contentHashCode()

        override fun toString(): String = "Cancel(redacted)"
    }

    /**
     * One part of a short text message sent to a closed Nook (ADR-086, PROTOCOL.md section 17.1): [id] names the chat
     * message (the same id the chat ratchet later delivers it under), [part] counts from 0 up to [parts] - 1, and
     * [chunk] is that part of the payload ([SmallChatCodec]). Every part but the last is exactly
     * [MailboxCodec.MAX_CHUNK] bytes. Content: never in toString.
     */
    class SmallChat(override val sentAt: Long, id: ByteArray, val part: Int, val parts: Int, chunk: ByteArray) :
        MailboxMessage {
        val id: ByteArray = id.copyOf()
        val chunk: ByteArray = chunk.copyOf()

        init {
            require(id.size == MailboxCodec.MESSAGE_ID_SIZE) { "Invariant: message id size" }
            require(parts in 1..MailboxCodec.MAX_PARTS && part in 0 until parts) { "Invariant: part range" }
            val last = part == parts - 1
            require(
                if (last) chunk.size in 1..MailboxCodec.MAX_CHUNK else chunk.size == MailboxCodec.MAX_CHUNK,
            ) { "Invariant: chunk size" }
        }

        override fun equals(other: Any?): Boolean = other is SmallChat && other.sentAt == sentAt &&
            other.id.contentEquals(id) && other.part == part && other.parts == parts &&
            other.chunk.contentEquals(chunk)

        override fun hashCode(): Int = (id.contentHashCode() * 31 + part) * 31 + parts

        override fun toString(): String = "SmallChat(part=$part/$parts)"

        /** Zeroes this part's chunk once it is used (it carries message text). */
        fun wipe() = chunk.fill(0)
    }

    /**
     * Live location while the phones have no session (kind 14, ADR-117, PROTOCOL.md section 17.1): [payload] is exactly
     * one padded location payload ([LocationCodec.PADDED_SIZE] bytes, PROTOCOL.md section 15.1) holding a Live
     * Update or a Stop, nothing else. The sender publishes the latest Update retained where a broker supports it, so
     * [sentAt] may be minutes old when it arrives: the receiver measures the share's time left from it. Redacted: it
     * carries coordinates.
     */
    class Location(override val sentAt: Long, payload: ByteArray) : MailboxMessage {
        val payload: ByteArray = payload.copyOf()

        init {
            require(MailboxCodec.locationAllowed(payload)) { "Invariant: a padded Live Update or Stop" }
        }

        override fun equals(other: Any?): Boolean =
            other is Location && other.sentAt == sentAt && other.payload.contentEquals(payload)

        override fun hashCode(): Int = 31 * sentAt.hashCode() + payload.contentHashCode()

        override fun toString(): String = "Location(redacted)"

        /** Zeroes the payload once it is read (it carries coordinates). */
        fun wipe() = payload.fill(0)
    }

    /**
     * A kind reserved for a later milestone (pulses, check-ins, location, safety alerts) or added by a newer
     * version: authenticated but not acted on. Its body is not kept.
     */
    data class Reserved(val kind: Int, override val sentAt: Long) : MailboxMessage {
        init {
            // A defined kind has its own body rules: a Reserved of that kind would encode to bytes that do not decode.
            require(kind in 1..UByte.MAX_VALUE.toInt() && kind !in MailboxCodec.DEFINED) {
                "Invariant: reserved kind"
            }
        }
    }
}

/**
 * Mailbox wire format (ADR-067, PROTOCOL.md section 17). Big-endian. Total: every input yields a value or a typed
 * error, and nothing is allocated from an unchecked length.
 *
 * Frame: version (u8, 1), tag (8 bytes), day (u32), index (u32), sealed (exactly [SEALED_SIZE] bytes: the
 * AEAD nonce, the ciphertext of the padded message and the tag), signature (64 bytes, Ed25519).
 *
 * Message (exactly [PLAINTEXT_SIZE] bytes, one size bucket): kind (u8, nonzero), sent at (i64), body length (u16),
 * body, then zeros. Hello's and Cancel's body is the 16-byte nonce, Nudge's and Waiting's are empty, SmallChat's is
 * the message id, part, parts and a chunk (ADR-086), Location's one padded location payload (ADR-117); another kind's
 * is at most [MAX_BODY] bytes.
 */
object MailboxCodec {
    const val VERSION = 1
    const val TAG_SIZE = 8
    const val HEADER_SIZE = 1 + TAG_SIZE + 4 + 4
    const val PLAINTEXT_SIZE = 256
    const val AEAD_OVERHEAD = 24 + 16
    const val SEALED_SIZE = PLAINTEXT_SIZE + AEAD_OVERHEAD
    const val SIGNATURE_SIZE = 64
    const val FRAME_SIZE = HEADER_SIZE + SEALED_SIZE + SIGNATURE_SIZE
    const val NONCE_SIZE = 16
    const val MAX_DAY = 0xFFFF_FFFFL
    const val MAX_INDEX = Int.MAX_VALUE.toLong()

    /** Kind, sent at and body length. */
    private const val MESSAGE_HEADER = 1 + 8 + 2

    /** Room for a reserved kind's body inside the bucket. */
    const val MAX_BODY = PLAINTEXT_SIZE - MESSAGE_HEADER

    const val HELLO = 1
    const val NUDGE = 2
    const val CANCEL = 11
    const val WAITING = 12
    const val SMALL_CHAT = 13
    const val LOCATION = 14

    /** SmallChat: the chat message id, part and parts before the chunk. */
    const val MESSAGE_ID_SIZE = 16
    private const val SMALL_CHAT_HEADER = MESSAGE_ID_SIZE + 1 + 1

    /** The largest chunk of one SmallChat part: every part but the last carries exactly this many bytes. */
    const val MAX_CHUNK = MAX_BODY - SMALL_CHAT_HEADER

    /** The most parts one SmallChat message is split into (ADR-086). */
    const val MAX_PARTS = 3

    /** Kinds with a defined body. */
    val DEFINED = setOf(HELLO, NUDGE, CANCEL, WAITING, SMALL_CHAT, LOCATION)

    /**
     * Pulse, CheckIn, TalkRequest, SosAlert, SafeWalkAlert, SealedReveal: later milestones. Location took kind 14
     * rather than one of these (ADR-117), as Cancel, Waiting and SmallChat took 11 to 13.
     */
    val RESERVED = 3..10

    fun encodeFrame(frame: MailboxFrame): ByteArray = frame.header.encode() + frame.sealed + frame.signature

    fun decodeFrame(bytes: ByteArray): Outcome<MailboxFrame> {
        if (bytes.size > FRAME_SIZE) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        return parseWire(bytes) { reader ->
            if (reader.u8() != VERSION) throw WireException(ErrorCode.PROTOCOL_UNSUPPORTED_VERSION)
            val tag = reader.fixed(TAG_SIZE)
            val day = reader.u32()
            val index = reader.u32()
            if (index > MAX_INDEX) throw fieldError()
            MailboxFrame(MailboxHeader(tag, day, index), reader.fixed(SEALED_SIZE), reader.fixed(SIGNATURE_SIZE))
        }
    }

    /** The message padded to [PLAINTEXT_SIZE] bytes. */
    fun encodeMessage(message: MailboxMessage): ByteArray {
        val (kind, body) = when (message) {
            is MailboxMessage.Hello -> HELLO to message.nonce
            is MailboxMessage.Nudge -> NUDGE to ByteArray(0)
            is MailboxMessage.Cancel -> CANCEL to message.nonce
            is MailboxMessage.Waiting -> WAITING to ByteArray(0)
            is MailboxMessage.SmallChat -> SMALL_CHAT to WireWriter(SMALL_CHAT_HEADER + message.chunk.size)
                .bytes(message.id).u8(message.part).u8(message.parts).bytes(message.chunk).toByteArray()
            is MailboxMessage.Location -> LOCATION to message.payload
            is MailboxMessage.Reserved -> message.kind to ByteArray(0)
        }
        val writer = WireWriter(PLAINTEXT_SIZE).u8(kind).i64(message.sentAt).u16(body.size).bytes(body)
        writer.bytes(ByteArray(PLAINTEXT_SIZE - MESSAGE_HEADER - body.size))
        return writer.toByteArray()
    }

    @Suppress("ThrowsCount") // A total parser: each bound is its own typed refusal.
    fun decodeMessage(bytes: ByteArray): Outcome<MailboxMessage> {
        if (bytes.size != PLAINTEXT_SIZE) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        return parseWire(bytes) { reader ->
            val kind = reader.u8()
            val sentAt = reader.i64()
            val length = reader.u16()
            if (length > MAX_BODY) throw fieldError()
            val message = when (kind) {
                HELLO -> {
                    if (length != NONCE_SIZE) throw fieldError()
                    MailboxMessage.Hello(sentAt, reader.fixed(NONCE_SIZE))
                }
                NUDGE -> {
                    if (length != 0) throw fieldError()
                    MailboxMessage.Nudge(sentAt)
                }
                CANCEL -> {
                    if (length != NONCE_SIZE) throw fieldError()
                    MailboxMessage.Cancel(sentAt, reader.fixed(NONCE_SIZE))
                }
                WAITING -> {
                    if (length != 0) throw fieldError()
                    MailboxMessage.Waiting(sentAt)
                }
                SMALL_CHAT -> smallChat(reader, sentAt, length)
                LOCATION -> location(reader, sentAt, length)
                0 -> throw fieldError()
                else -> {
                    reader.skip(length)
                    MailboxMessage.Reserved(kind, sentAt)
                }
            }
            reader.skipZeros(PLAINTEXT_SIZE - MESSAGE_HEADER - length)
            message
        }
    }

    /** SmallChat's body: each bound checked before the chunk is read; the invariants of the type, as typed refusals. */
    private fun smallChat(reader: WireReader, sentAt: Long, length: Int): MailboxMessage.SmallChat {
        if (length !in SMALL_CHAT_HEADER + 1..MAX_BODY) throw fieldError()
        val id = reader.fixed(MESSAGE_ID_SIZE)
        val part = reader.u8()
        val parts = reader.u8()
        val size = length - SMALL_CHAT_HEADER
        val last = part == parts - 1
        val badCount = parts !in 1..MAX_PARTS || part >= parts
        if (badCount || (!last && size != MAX_CHUNK)) throw fieldError()
        val chunk = reader.fixed(size)
        return MailboxMessage.SmallChat(sentAt, id, part, parts, chunk).also { chunk.fill(0) }
    }

    /** Location's body (ADR-117): exactly one padded Live Update or Stop, checked by the location codec itself. */
    private fun location(reader: WireReader, sentAt: Long, length: Int): MailboxMessage.Location {
        if (length != LocationCodec.PADDED_SIZE) throw fieldError()
        val payload = reader.fixed(LocationCodec.PADDED_SIZE)
        try {
            if (!locationAllowed(payload)) throw fieldError()
            return MailboxMessage.Location(sentAt, payload)
        } finally {
            payload.fill(0)
        }
    }

    /**
     * Whether [payload] may travel in the mailbox (ADR-117): a well-formed padded location payload holding a Live
     * Update or a Stop. Requests, answers, snapshots and Find each other never do: they need both phones present. O(1).
     */
    fun locationAllowed(payload: ByteArray): Boolean {
        if (payload.size != LocationCodec.PADDED_SIZE) return false
        return when (val decoded = LocationCodec.decode(payload)) {
            is Outcome.Failure -> false
            is Outcome.Success -> when (val message = decoded.value) {
                is LocationMessage.Update -> message.mode == ShareMode.Live
                is LocationMessage.Stop -> true
                else -> false
            }
        }
    }

    private fun fieldError() = WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
}
