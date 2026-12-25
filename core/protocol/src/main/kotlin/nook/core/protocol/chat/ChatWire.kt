package nook.core.protocol.chat

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.PaddingBuckets
import nook.core.protocol.ProtocolVersion
import nook.core.protocol.WireBytes
import nook.core.protocol.buddy.BuddyCodec
import nook.core.protocol.history.RestoreCodec
import nook.core.protocol.text.StrictUtf8
import nook.core.protocol.together.TogetherCodec
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireReader
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/**
 * A chat item's identifier (PROTOCOL.md section 6): 48 bits of the sender's clock in milliseconds, then 80 random
 * bits, so identifiers sort by creation time and never collide in practice. The text form is 26 characters of
 * Crockford base32 (uppercase, ASCII order, so text order is byte order), as stored in the database.
 */
class MessageId private constructor(private val value: ByteArray) : Comparable<MessageId> {
    val bytes: ByteArray get() = value.copyOf()

    /** The sender's clock when it was made (milliseconds since the epoch); a hint only, never trusted for safety. */
    val timeMillis: Long
        get() = (0 until TIME_BYTES).fold(0L) { acc, i -> (acc shl BYTE_BITS) or (value[i].toLong() and BYTE_MASK) }

    /** 26 characters, O(1). */
    val text: String by lazy(LazyThreadSafetyMode.PUBLICATION) { Crockford.encode128(value) }

    override fun compareTo(other: MessageId): Int {
        for (i in 0 until SIZE) {
            val diff = (value[i].toInt() and BYTE_MASK_INT) - (other.value[i].toInt() and BYTE_MASK_INT)
            if (diff != 0) return diff
        }
        return 0
    }

    override fun equals(other: Any?): Boolean = other is MessageId && value.contentEquals(other.value)

    override fun hashCode(): Int = value.contentHashCode()

    override fun toString(): String = text

    companion object {
        const val SIZE = 16
        const val TEXT_LENGTH = 26
        private const val TIME_BYTES = 6
        private const val BYTE_BITS = 8
        private const val BYTE_MASK = 0xFFL
        private const val BYTE_MASK_INT = 0xFF
        private const val MAX_TIME = (1L shl (TIME_BYTES * BYTE_BITS)) - 1

        /** [randomPart] must be 10 bytes; [timeMillis] is clamped to 48 bits. */
        fun of(timeMillis: Long, randomPart: ByteArray): MessageId {
            require(randomPart.size == SIZE - TIME_BYTES) { "Invariant: 10 random bytes" }
            val out = ByteArray(SIZE)
            val time = timeMillis.coerceIn(0, MAX_TIME)
            for (i in 0 until TIME_BYTES) out[i] = (time ushr ((TIME_BYTES - 1 - i) * BYTE_BITS)).toByte()
            randomPart.copyInto(out, TIME_BYTES)
            return MessageId(out)
        }

        fun fromBytes(bytes: ByteArray): MessageId? = if (bytes.size == SIZE) MessageId(bytes.copyOf()) else null

        /** Strict: exactly the form [text] produces, else null. O(1). */
        fun parse(text: String): MessageId? = Crockford.decode128(text)?.let(::MessageId)

        /**
         * The identifier that follows [previous] when both are made in the same millisecond, so one phone's own
         * identifiers are strictly increasing (ULID monotonic rule); null only when the random part would overflow.
         */
        fun successor(previous: MessageId): MessageId? {
            val out = previous.value.copyOf()
            for (i in SIZE - 1 downTo TIME_BYTES) {
                val next = (out[i].toInt() and BYTE_MASK_INT) + 1
                out[i] = next.toByte()
                if (next <= BYTE_MASK_INT) return MessageId(out)
            }
            return null
        }
    }
}

/** Crockford base32 for 128-bit values: two zero bits in front, then 130 bits in 26 characters. */
internal object Crockford {
    private const val ALPHABET = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"
    private const val BITS = 5
    private const val MASK = 0x1F
    private const val FIRST_MAX = 7
    private const val HALF = 8
    private const val BYTE_BITS = 8
    private const val BYTE_MASK = 0xFFL
    private val VALUES = IntArray(128) { -1 }.also { table -> ALPHABET.forEachIndexed { i, c -> table[c.code] = i } }

    fun encode128(bytes: ByteArray): String {
        val chars = CharArray(MessageId.TEXT_LENGTH)
        var high = 0L
        var low = 0L
        for (i in 0 until HALF) high = (high shl BYTE_BITS) or (bytes[i].toLong() and BYTE_MASK)
        for (i in HALF until MessageId.SIZE) low = (low shl BYTE_BITS) or (bytes[i].toLong() and BYTE_MASK)
        for (index in MessageId.TEXT_LENGTH - 1 downTo 0) {
            chars[index] = ALPHABET[(low and MASK.toLong()).toInt()]
            low = (low ushr BITS) or ((high and MASK.toLong()) shl (Long.SIZE_BITS - BITS))
            high = high ushr BITS
        }
        return String(chars)
    }

    fun decode128(text: String): ByteArray? {
        if (text.length != MessageId.TEXT_LENGTH) return null
        var high = 0L
        var low = 0L
        for ((index, char) in text.withIndex()) {
            val value = if (char.code < VALUES.size) VALUES[char.code] else -1
            if (value < 0 || (index == 0 && value > FIRST_MAX)) return null
            high = (high shl BITS) or (low ushr (Long.SIZE_BITS - BITS))
            low = (low shl BITS) or value.toLong()
        }
        val out = ByteArray(MessageId.SIZE)
        for (i in 0 until HALF) out[i] = (high ushr ((HALF - 1 - i) * BYTE_BITS)).toByte()
        for (i in 0 until HALF) out[HALF + i] = (low ushr ((HALF - 1 - i) * BYTE_BITS)).toByte()
        return out
    }
}

/**
 * A phone's ratchet pre-key bundle (ADR-064, PROTOCOL.md section 6.1): what the partner needs to start a post-quantum
 * Signal session (PQXDH) with this phone. Fixed sizes: an identity key and an X25519 pre-key of 33 bytes, ML-KEM-1024
 * (Kyber-1024) public key of 1,569 bytes, XEdDSA signatures of 64 bytes. It travels only inside the confirmed,
 * mutually authenticated session (chat channel), which is what makes the identity key trustworthy.
 */
data class RatchetBundle(
    /** This phone has no ratchet session with the partner (first contact or lost state): please start one. */
    val needSession: Boolean,
    val registrationId: Int,
    val identityKey: WireBytes,
    val signedPreKeyId: Int,
    val signedPreKey: WireBytes,
    val signedPreKeySignature: WireBytes,
    val kyberPreKeyId: Int,
    val kyberPreKey: WireBytes,
    val kyberPreKeySignature: WireBytes,
    val oneTimePreKeyId: Int?,
    val oneTimePreKey: WireBytes?,
) {
    init {
        require(registrationId in 1..MAX_REGISTRATION_ID) { "Invariant: registration id" }
        require(identityKey.size == EC_KEY_SIZE && signedPreKey.size == EC_KEY_SIZE) { "Invariant: EC key size" }
        require(signedPreKeySignature.size == SIGNATURE_SIZE && kyberPreKeySignature.size == SIGNATURE_SIZE) {
            "Invariant: signature size"
        }
        require(kyberPreKey.size == KYBER_KEY_SIZE) { "Invariant: Kyber key size" }
        require(signedPreKeyId in 0..MAX_PRE_KEY_ID && kyberPreKeyId in 0..MAX_PRE_KEY_ID) { "Invariant: key id" }
        require((oneTimePreKeyId == null) == (oneTimePreKey == null)) { "Invariant: one-time pre-key pair" }
        require(oneTimePreKeyId == null || oneTimePreKeyId in 0..MAX_PRE_KEY_ID) { "Invariant: key id" }
        require(oneTimePreKey == null || oneTimePreKey.size == EC_KEY_SIZE) { "Invariant: EC key size" }
    }

    override fun toString(): String = "RatchetBundle(needSession=$needSession, redacted)"

    companion object {
        const val EC_KEY_SIZE = 33
        const val SIGNATURE_SIZE = 64
        const val KYBER_KEY_SIZE = 1569

        /** libsignal's 14-bit registration identifiers. */
        const val MAX_REGISTRATION_ID = 0x3FFF

        /** libsignal pre-key identifiers are 24-bit ("medium") values. */
        const val MAX_PRE_KEY_ID = 0xFFFFFF
    }
}

/** What one chat-channel plaintext carries (inside the session's channel sealing, PROTOCOL.md section 6.1). */
sealed interface ChatFrame {
    data class Bundle(val bundle: RatchetBundle) : ChatFrame

    /**
     * A piece of one ratchet envelope: [first] starts it and [last] completes it (one piece may be both). Pieces arrive
     * in order (the chat channel is ordered); the explicit start lets the receiver refuse a splice of two envelopes.
     */
    class Fragment(val first: Boolean, val last: Boolean, data: ByteArray) : ChatFrame {
        val data: ByteArray = data.copyOf()

        override fun toString(): String = "Fragment(first=$first, last=$last, size=${data.size})"
    }
}

/** Decoded chat frame: a frame, or a type from a newer minor that is ignored. */
sealed interface DecodedChatFrame {
    data class Frame(val frame: ChatFrame) : DecodedChatFrame

    data class IgnoredUnknown(val typeId: Int) : DecodedChatFrame
}

object ChatFrames {
    /**
     * The largest chat plaintext the session can seal: a 4 KiB frame less the 12-byte header, 24-byte nonce and
     * 16-byte tag (PROTOCOL.md section 4).
     */
    const val MAX_PLAINTEXT = 4096 - 12 - 24 - 16

    private const val BUNDLE = 1
    private const val FRAGMENT = 2
    private const val NEED_SESSION = 1
    private const val LAST = 1
    private const val FIRST = 2
    private const val HAS_ONE_TIME = 1
    private const val FRAGMENT_HEADER = 1 + 1 + 2

    /** Bytes of envelope one fragment carries at most. */
    const val MAX_FRAGMENT = MAX_PLAINTEXT - FRAGMENT_HEADER

    private const val BUNDLE_SIZE = 1 + 1 + 4 + RatchetBundle.EC_KEY_SIZE + 4 + RatchetBundle.EC_KEY_SIZE +
        RatchetBundle.SIGNATURE_SIZE + 4 + RatchetBundle.KYBER_KEY_SIZE + RatchetBundle.SIGNATURE_SIZE + 1 + 4 +
        RatchetBundle.EC_KEY_SIZE

    fun encode(frame: ChatFrame): ByteArray = when (frame) {
        is ChatFrame.Bundle -> encodeBundle(frame.bundle)
        is ChatFrame.Fragment -> {
            require(frame.data.size in 1..MAX_FRAGMENT) { "Invariant: fragment size" }
            WireWriter(FRAGMENT_HEADER + frame.data.size)
                .u8(FRAGMENT)
                .u8((if (frame.last) LAST else 0) or (if (frame.first) FIRST else 0))
                .u16(frame.data.size)
                .bytes(frame.data)
                .toByteArray()
        }
    }

    private fun encodeBundle(bundle: RatchetBundle): ByteArray {
        val oneTime = bundle.oneTimePreKey
        val size = if (oneTime == null) BUNDLE_SIZE - Int.SIZE_BYTES - RatchetBundle.EC_KEY_SIZE else BUNDLE_SIZE
        val writer = WireWriter(size)
            .u8(BUNDLE)
            .u8(if (bundle.needSession) NEED_SESSION else 0)
            .u32(bundle.registrationId.toLong())
            .bytes(bundle.identityKey.toByteArray())
            .u32(bundle.signedPreKeyId.toLong())
            .bytes(bundle.signedPreKey.toByteArray())
            .bytes(bundle.signedPreKeySignature.toByteArray())
            .u32(bundle.kyberPreKeyId.toLong())
            .bytes(bundle.kyberPreKey.toByteArray())
            .bytes(bundle.kyberPreKeySignature.toByteArray())
        return if (oneTime == null) {
            writer.u8(0).toByteArray()
        } else {
            writer.u8(HAS_ONE_TIME).u32(bundle.oneTimePreKeyId!!.toLong()).bytes(oneTime.toByteArray()).toByteArray()
        }
    }

    /**
     * Total. Sizes are fixed or checked against [MAX_FRAGMENT] before anything is allocated; flags must be exactly
     * the defined bits unless the sender is on a newer minor, whose unknown types are reported, not failed.
     */
    fun decode(bytes: ByteArray, senderMinor: Int): Outcome<DecodedChatFrame> {
        if (bytes.size > MAX_PLAINTEXT) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        val newer = senderMinor > ProtocolVersion.MINOR
        return parseWire(bytes) { reader ->
            val decoded = when (val type = reader.u8()) {
                BUNDLE -> DecodedChatFrame.Frame(ChatFrame.Bundle(readBundle(reader, newer)))
                FRAGMENT -> {
                    val flags = reader.u8()
                    if (!newer && flags and (LAST or FIRST).inv() != 0) {
                        throw WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
                    }
                    val data = reader.bytes(reader.u16(), 1, MAX_FRAGMENT)
                    DecodedChatFrame.Frame(ChatFrame.Fragment(flags and FIRST != 0, flags and LAST != 0, data))
                }
                else -> if (newer) DecodedChatFrame.IgnoredUnknown(type) else throw typeError()
            }
            if (newer) reader.skip(reader.remaining)
            decoded
        }
    }

    private fun readBundle(reader: WireReader, newer: Boolean): RatchetBundle {
        val flags = reader.u8()
        if (!newer && flags and NEED_SESSION.inv() != 0) throw fieldError()
        val registration = reader.u32()
        if (registration !in 1..RatchetBundle.MAX_REGISTRATION_ID.toLong()) throw fieldError()
        val identity = reader.fixed(RatchetBundle.EC_KEY_SIZE)
        val signedId = reader.preKeyId()
        val signed = reader.fixed(RatchetBundle.EC_KEY_SIZE)
        val signedSignature = reader.fixed(RatchetBundle.SIGNATURE_SIZE)
        val kyberId = reader.preKeyId()
        val kyber = reader.fixed(RatchetBundle.KYBER_KEY_SIZE)
        val kyberSignature = reader.fixed(RatchetBundle.SIGNATURE_SIZE)
        val oneTime = when (reader.u8()) {
            0 -> null
            HAS_ONE_TIME -> reader.preKeyId() to WireBytes.of(reader.fixed(RatchetBundle.EC_KEY_SIZE))
            else -> throw fieldError()
        }
        return RatchetBundle(
            needSession = flags and NEED_SESSION != 0,
            registrationId = registration.toInt(),
            identityKey = WireBytes.of(identity),
            signedPreKeyId = signedId,
            signedPreKey = WireBytes.of(signed),
            signedPreKeySignature = WireBytes.of(signedSignature),
            kyberPreKeyId = kyberId,
            kyberPreKey = WireBytes.of(kyber),
            kyberPreKeySignature = WireBytes.of(kyberSignature),
            oneTimePreKeyId = oneTime?.first,
            oneTimePreKey = oneTime?.second,
        )
    }

    private fun WireReader.preKeyId(): Int {
        val id = u32()
        if (id > RatchetBundle.MAX_PRE_KEY_ID) throw fieldError()
        return id.toInt()
    }

    /** Splits [envelope] into fragments of at most [MAX_FRAGMENT] bytes, in order. O(n). */
    fun fragments(envelope: ByteArray): List<ChatFrame.Fragment> {
        require(envelope.isNotEmpty() && envelope.size <= ChatEnvelope.MAX_SIZE) { "Invariant: envelope size" }
        val count = (envelope.size + MAX_FRAGMENT - 1) / MAX_FRAGMENT
        return List(count) { index ->
            val from = index * MAX_FRAGMENT
            val to = minOf(envelope.size, from + MAX_FRAGMENT)
            ChatFrame.Fragment(index == 0, index == count - 1, envelope.copyOfRange(from, to))
        }
    }
}

/**
 * Joins fragments back into one envelope. Bounded: an envelope over [ChatEnvelope.MAX_SIZE] is PROTOCOL_OVERSIZE
 * before its bytes are kept. Strict: a start while an envelope is open, or a continuation with none open, is
 * PROTOCOL_INVALID_FIELD (the channel is ordered and reliable, so either means a broken or hostile sender, and the
 * caller ends the session). The partial envelope is dropped on any failure. O(n) over the envelope; one instance per
 * session (state never crosses sessions).
 */
class ChatReassembler {
    private val parts = ArrayList<ByteArray>()
    private var size = 0

    /** The complete envelope when [fragment] is the last piece, null while more are expected. */
    fun accept(fragment: ChatFrame.Fragment): Outcome<ByteArray?> {
        val open = parts.isNotEmpty()
        if (fragment.first == open) {
            clear()
            return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        }
        if (size + fragment.data.size > ChatEnvelope.MAX_SIZE) {
            clear()
            return failure(ErrorCode.PROTOCOL_OVERSIZE)
        }
        parts += fragment.data
        size += fragment.data.size
        if (!fragment.last) return Outcome.Success(null)
        val out = ByteArray(size)
        var offset = 0
        parts.forEach { part ->
            part.copyInto(out, offset)
            offset += part.size
        }
        clear()
        return Outcome.Success(out)
    }

    fun clear() {
        parts.clear()
        size = 0
    }
}

/** Which libsignal message form an envelope holds. */
enum class EnvelopeKind(val id: Int) { PreKey(1), Signal(2) }

/** One ratchet ciphertext with its form (PROTOCOL.md section 6.1). */
class ChatEnvelope(val kind: EnvelopeKind, ciphertext: ByteArray) {
    val ciphertext: ByteArray = ciphertext.copyOf()

    fun encode(): ByteArray = ByteArray(1 + ciphertext.size).also {
        it[0] = kind.id.toByte()
        ciphertext.copyInto(it, 1)
    }

    override fun toString(): String = "ChatEnvelope($kind, size=${ciphertext.size})"

    companion object {
        /** The largest padded chat message plus the ratchet's overhead (a PQXDH first message is about 1.8 KB). */
        const val MAX_SIZE = 16 * 1024

        fun decode(bytes: ByteArray): Outcome<ChatEnvelope> {
            if (bytes.size < 2) return failure(ErrorCode.PROTOCOL_TRUNCATED)
            if (bytes.size > MAX_SIZE) return failure(ErrorCode.PROTOCOL_OVERSIZE)
            val kind = EnvelopeKind.entries.firstOrNull { it.id == bytes[0].toInt() }
                ?: return failure(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
            return Outcome.Success(ChatEnvelope(kind, bytes.copyOfRange(1, bytes.size)))
        }
    }
}

enum class ReceiptKind(val id: Int) { Delivered(1), Read(2) }

/**
 * Chat messages inside the ratchet (PROTOCOL.md section 6). Every item names itself with a [MessageId], so a
 * duplicate (a re-send after a lost receipt) is recognised and applied once. Bodies never appear in toString.
 */
sealed interface ChatMessage {
    /** A text message. [captureProtected]: the sender asked for the secure window while it is shown (ADR-059). */
    class Text(
        val id: MessageId,
        val sentAtMillis: Long,
        val captureProtected: Boolean,
        val replyTo: MessageId?,
        /** 0: kept; otherwise the message disappears this long after it is read (FR-CHAT-5). */
        val disappearAfterSeconds: Int,
        val body: String,
    ) : ChatMessage {
        override fun equals(other: Any?): Boolean = other is Text && other.id == id &&
            other.sentAtMillis == sentAtMillis && other.captureProtected == captureProtected &&
            other.replyTo == replyTo && other.disappearAfterSeconds == disappearAfterSeconds && other.body == body

        override fun hashCode(): Int = id.hashCode()

        override fun toString(): String = "Text(redacted)"
    }

    /** Replaces the body of the sender's own message [target] (FR-CHAT-2); the latest [editedAtMillis] wins. */
    class Edit(val target: MessageId, val editedAtMillis: Long, val body: String) : ChatMessage {
        override fun equals(other: Any?): Boolean =
            other is Edit && other.target == target && other.editedAtMillis == editedAtMillis && other.body == body

        override fun hashCode(): Int = target.hashCode()

        override fun toString(): String = "Edit(redacted)"
    }

    /** Asks the partner's app to delete the sender's own message [target] for both (best effort, FR-CHAT-2). */
    data class Delete(val target: MessageId, val atMillis: Long) : ChatMessage

    /** The sender's reaction to [target]; an empty [emoji] removes it. One reaction per person per message. */
    class Reaction(val target: MessageId, val atMillis: Long, val emoji: String) : ChatMessage {
        override fun equals(other: Any?): Boolean =
            other is Reaction && other.target == target && other.atMillis == atMillis && other.emoji == emoji

        override fun hashCode(): Int = target.hashCode()

        override fun toString(): String = "Reaction(redacted)"
    }

    /**
     * Delivered: these messages are stored on the sender of the receipt (1 to 64 identifiers). Read: cumulative, one
     * identifier, the newest of the recipient's messages the sender has seen; every older one is read too.
     */
    data class Receipt(val kind: ReceiptKind, val ids: List<MessageId>) : ChatMessage

    data class Typing(val active: Boolean) : ChatMessage

    /**
     * A shared collections sync message (PROTOCOL.md section 12.4, ADR-066), opaque here. Sent only to a partner whose
     * session capabilities include the shared sync feature: an older partner would refuse the type.
     */
    class Shared(payload: ByteArray) : ChatMessage {
        val payload: ByteArray = payload.copyOf()

        override fun equals(other: Any?): Boolean = other is Shared && other.payload.contentEquals(payload)

        override fun hashCode(): Int = payload.contentHashCode()

        override fun toString(): String = "Shared(size=${payload.size})"
    }

    /**
     * A history mirror check (PROTOCOL.md section 16, ADR-071), opaque here. Sent only to a partner whose session
     * capabilities include the history feature: an older partner would refuse the type.
     */
    class History(payload: ByteArray) : ChatMessage {
        val payload: ByteArray = payload.copyOf()

        override fun equals(other: Any?): Boolean = other is History && other.payload.contentEquals(payload)

        override fun hashCode(): Int = payload.contentHashCode()

        override fun toString(): String = "History(size=${payload.size})"
    }

    /**
     * Partner-assisted restore (PROTOCOL.md section 16.2, ADR-072), opaque here. Sent only to a partner whose session
     * capabilities include the restore feature: an older partner would refuse the type.
     */
    class Restore(payload: ByteArray) : ChatMessage {
        val payload: ByteArray = payload.copyOf()

        override fun equals(other: Any?): Boolean = other is Restore && other.payload.contentEquals(payload)

        override fun hashCode(): Int = payload.contentHashCode()

        override fun toString(): String = "Restore(size=${payload.size})"
    }

    /**
     * A Together signal (PROTOCOL.md section 14.1, ADR-087): a pulse, "Can you talk?", its answer or their
     * acknowledgment, opaque here. Sent only to a partner whose session capabilities include the together feature:
     * an older partner would refuse the type.
     */
    class Together(payload: ByteArray) : ChatMessage {
        val payload: ByteArray = payload.copyOf()

        override fun equals(other: Any?): Boolean = other is Together && other.payload.contentEquals(payload)

        override fun hashCode(): Int = payload.contentHashCode()

        override fun toString(): String = "Together(size=${payload.size})"
    }

    /**
     * A photo, video, voice note or file (PROTOCOL.md section 6.2, ADR-068). The file itself follows on the transfer
     * channel, sealed under [transferKey]; [contentHash] is checked before it enters the vault. Sent only to a partner
     * whose capabilities include attachments. Nothing about the content appears in toString.
     */
    @Suppress("LongParameterList") // One parameter per wire field (PROTOCOL.md section 6.2).
    class Attachment(
        val id: MessageId,
        val sentAtMillis: Long,
        val captureProtected: Boolean,
        val viewOnce: Boolean,
        val replyTo: MessageId?,
        val disappearAfterSeconds: Int,
        val kind: AttachmentKind,
        val size: Long,
        val mediaType: String,
        contentHash: ByteArray,
        transferKey: ByteArray,
        val width: Int,
        val height: Int,
        val durationMillis: Long,
        thumbnail: ByteArray,
        val caption: String,
        val name: String,
    ) : ChatMessage {
        val contentHash: ByteArray = contentHash.copyOf()
        val transferKey: ByteArray = transferKey.copyOf()
        val thumbnail: ByteArray = thumbnail.copyOf()

        @Suppress("CyclomaticComplexMethod", "ComplexCondition") // Field-by-field equality, nothing more.
        override fun equals(other: Any?): Boolean = other is Attachment && other.id == id &&
            other.sentAtMillis == sentAtMillis && other.captureProtected == captureProtected &&
            other.viewOnce == viewOnce && other.replyTo == replyTo &&
            other.disappearAfterSeconds == disappearAfterSeconds && other.kind == kind && other.size == size &&
            other.mediaType == mediaType && other.contentHash.contentEquals(contentHash) &&
            other.transferKey.contentEquals(transferKey) && other.width == width && other.height == height &&
            other.durationMillis == durationMillis && other.thumbnail.contentEquals(thumbnail) &&
            other.caption == caption && other.name == name

        override fun hashCode(): Int = id.hashCode()

        override fun toString(): String = "Attachment($kind, redacted)"
    }

    /** The recipient opened the sender's view-once item [target]; both phones shred it (FR-MEDIA-7). */
    data class ViewOnceOpened(val target: MessageId, val atMillis: Long) : ChatMessage

    /** The chat's default disappearing timer for new messages (0: off); the latest [atMillis] wins. */
    data class DisappearTimer(val seconds: Int, val atMillis: Long) : ChatMessage

    /**
     * A sticker (PROTOCOL.md sections 6.2 and 13, ADR-070). Hash first: a receiver that already holds [contentHash]
     * answers Done on the transfer channel and no byte moves; otherwise it pulls the file like an attachment, sealed
     * under [transferKey]. A [sensitive] sticker is always [captureProtected]. Sent only to a partner whose
     * capabilities include stickers. Nothing about the content appears in toString.
     */
    @Suppress("LongParameterList") // One parameter per wire field (PROTOCOL.md section 6.2).
    class Sticker(
        val id: MessageId,
        val sentAtMillis: Long,
        val captureProtected: Boolean,
        val sensitive: Boolean,
        val replyTo: MessageId?,
        val disappearAfterSeconds: Int,
        val animated: Boolean,
        val size: Int,
        contentHash: ByteArray,
        transferKey: ByteArray,
        val width: Int,
        val height: Int,
        val frames: Int,
        val durationMillis: Int,
        val tags: List<String>,
    ) : ChatMessage {
        val contentHash: ByteArray = contentHash.copyOf()
        val transferKey: ByteArray = transferKey.copyOf()

        @Suppress("CyclomaticComplexMethod", "ComplexCondition") // Field-by-field equality, nothing more.
        override fun equals(other: Any?): Boolean = other is Sticker && other.id == id &&
            other.sentAtMillis == sentAtMillis && other.captureProtected == captureProtected &&
            other.sensitive == sensitive && other.replyTo == replyTo &&
            other.disappearAfterSeconds == disappearAfterSeconds && other.animated == animated &&
            other.size == size && other.contentHash.contentEquals(contentHash) &&
            other.transferKey.contentEquals(transferKey) && other.width == width && other.height == height &&
            other.frames == frames && other.durationMillis == durationMillis && other.tags == tags

        override fun hashCode(): Int = id.hashCode()

        override fun toString(): String = "Sticker(animated=$animated, redacted)"
    }

    /**
     * The sender's phone noticed a screenshot or a screen recording of Nook while nothing on screen was protected
     * (PROTOCOL.md section 6.2, ADR-101, FR-MEDIA-11). A best-effort signal, stored by the partner as a chat line and
     * acknowledged like a message. Sent only to a partner whose session capabilities include the capture notice
     * feature: an older partner would refuse the type.
     */
    data class CaptureNotice(val id: MessageId, val sentAtMillis: Long, val kind: CaptureKind) : ChatMessage

    /**
     * Buddy backup (PROTOCOL.md section 16.5, ADR-104): an offer, what the partner keeps, a delete or a fetch, opaque
     * here. Sent and accepted only on a session where the partner announced the buddy feature: an older partner
     * would refuse the type.
     */
    class Buddy(payload: ByteArray) : ChatMessage {
        val payload: ByteArray = payload.copyOf()

        override fun equals(other: Any?): Boolean = other is Buddy && other.payload.contentEquals(payload)

        override fun hashCode(): Int = payload.contentHashCode()

        override fun toString(): String = "Buddy(size=${payload.size})"
    }
}

/** What the sender's phone noticed (PROTOCOL.md section 6.2, ADR-101). A closed set: a new kind needs a new bit. */
enum class CaptureKind(val id: Int) {
    Screenshot(1),
    Recording(2),
    ;

    companion object {
        fun fromId(id: Int): CaptureKind? = entries.firstOrNull { it.id == id }
    }
}

/** What an attachment holds (PROTOCOL.md section 6.2). */
enum class AttachmentKind(val id: Int) {
    Photo(1),
    Video(2),
    VoiceNote(3),
    File(4),
    ;

    companion object {
        fun fromId(id: Int): AttachmentKind? = entries.firstOrNull { it.id == id }
    }
}

sealed interface DecodedChat {
    data class Message(val message: ChatMessage) : DecodedChat

    data class IgnoredUnknown(val typeId: Int) : DecodedChat
}

/**
 * The chat message codec. Plaintexts are padded to [BUCKETS] before the ratchet encrypts them (SECURITY_AND_THREAT_
 * MODEL.md section 11 item 9), so ciphertext sizes reveal only a coarse length class.
 */
object ChatCodec {
    const val MAX_TEXT_BYTES = 8192
    const val MAX_EMOJI_BYTES = 32
    const val MAX_RECEIPT_IDS = 64

    /** The largest shared sync or history message (SharedCodec.MAX_MESSAGE, HistoryCodec.MAX_MESSAGE). */
    const val MAX_SHARED_BYTES = 8000

    /** The largest restore message (RestoreCodec.MAX_MESSAGE): one maximum text and its fields. */
    const val MAX_RESTORE_BYTES = RestoreCodec.MAX_MESSAGE

    /** The largest Together signal (TogetherCodec.MAX_MESSAGE, ADR-087). */
    const val MAX_TOGETHER_BYTES = TogetherCodec.MAX_MESSAGE

    /** The largest buddy backup message (BuddyCodec.MAX_MESSAGE, ADR-104). */
    const val MAX_BUDDY_BYTES = BuddyCodec.MAX_MESSAGE

    /** Four weeks: the longest disappearing timer. */
    const val MAX_DISAPPEAR_SECONDS = 28 * 24 * 3600

    /** The largest attachment: 2 GiB. */
    const val MAX_ATTACHMENT_BYTES = 1L shl 31
    const val MAX_MEDIA_TYPE_BYTES = 64
    const val MAX_THUMBNAIL_BYTES = 4096
    const val MAX_CAPTION_BYTES = 1024
    const val MAX_NAME_BYTES = 128

    /** Sticker bounds (STICKERS.md section 2): the canvas side, the hard caps, frames, length and tags. */
    const val MAX_STICKER_SIDE = 512
    const val MAX_STATIC_STICKER_BYTES = 300 * 1024
    const val MAX_STICKER_BYTES = 1536 * 1024
    const val MAX_STICKER_FRAMES = 120
    const val MAX_STICKER_MILLIS = 6_000
    const val MAX_STICKER_TAGS = 3
    const val MAX_STICKER_TAG_BYTES = 32

    /** A day: the longest voice note or video an attachment may describe. */
    const val MAX_DURATION_MILLIS = 24L * 3600 * 1000
    const val HASH_SIZE = 32
    const val TRANSFER_KEY_SIZE = 32
    private const val MIN_MEDIA_TYPE_BYTES = 3
    private const val U16_MAX = 0xFFFF

    val BUCKETS = PaddingBuckets(256, 1024, 4096, 10240)

    private const val TEXT = 1
    private const val EDIT = 2
    private const val DELETE = 3
    private const val REACTION = 4
    private const val RECEIPT = 5
    private const val TYPING = 6
    private const val SHARED = 7
    private const val ATTACHMENT = 8
    private const val VIEW_ONCE_OPENED = 9
    private const val DISAPPEAR_TIMER = 10
    private const val STICKER = 11
    private const val HISTORY = 12
    private const val RESTORE = 13
    private const val TOGETHER = 14
    private const val CAPTURE_NOTICE = 15
    private const val BUDDY = 16
    private const val CAPTURE_PROTECTED = 1
    private const val VIEW_ONCE = 2
    private const val SENSITIVE = 2
    private const val STATIC_FORMAT = 1
    private const val ANIMATED_FORMAT = 2
    private const val HAS_REPLY = 1

    /** Type, id, sent time, flags, reply flag, timer (u32) and body length (u16). */
    private const val TEXT_FIXED = 1 + MessageId.SIZE + Long.SIZE_BYTES + 1 + 1 + Int.SIZE_BYTES + Short.SIZE_BYTES

    /** Padded plaintext; PROTOCOL_INVALID_FIELD or PROTOCOL_OVERSIZE for a value outside its bounds. */
    fun encode(message: ChatMessage): Outcome<ByteArray> {
        val body = try {
            encodeBody(message)
        } catch (invalid: WireException) {
            return failure(invalid.code)
        }
        return BUCKETS.pad(body).also { if (message is ChatMessage.Buddy) body.fill(0) } // ADR-104 L6
    }

    @Suppress("CyclomaticComplexMethod") // One branch per message type, each with its own bounds.
    private fun encodeBody(message: ChatMessage): ByteArray = when (message) {
        is ChatMessage.Text -> {
            val text = utf8(message.body, 1, MAX_TEXT_BYTES)
            if (message.disappearAfterSeconds !in 0..MAX_DISAPPEAR_SECONDS) throw fieldError()
            val reply = message.replyTo
            val size = TEXT_FIXED + (if (reply != null) MessageId.SIZE else 0) + text.size
            WireWriter(size)
                .u8(TEXT)
                .bytes(message.id.bytes)
                .i64(message.sentAtMillis)
                .u8(if (message.captureProtected) CAPTURE_PROTECTED else 0)
                .u8(if (reply != null) HAS_REPLY else 0)
                .apply { reply?.let { bytes(it.bytes) } }
                .u32(message.disappearAfterSeconds.toLong())
                .u16(text.size)
                .bytes(text)
                .toByteArray()
        }
        is ChatMessage.Edit -> {
            val text = utf8(message.body, 1, MAX_TEXT_BYTES)
            WireWriter(1 + MessageId.SIZE + Long.SIZE_BYTES + 2 + text.size)
                .u8(EDIT).bytes(message.target.bytes).i64(message.editedAtMillis).u16(text.size).bytes(text)
                .toByteArray()
        }
        is ChatMessage.Delete -> WireWriter(1 + MessageId.SIZE + Long.SIZE_BYTES)
            .u8(DELETE).bytes(message.target.bytes).i64(message.atMillis).toByteArray()
        is ChatMessage.Reaction -> {
            val emoji = utf8(message.emoji, 0, MAX_EMOJI_BYTES)
            WireWriter(1 + MessageId.SIZE + Long.SIZE_BYTES + 1 + emoji.size)
                .u8(REACTION).bytes(message.target.bytes).i64(message.atMillis).u8(emoji.size).bytes(emoji)
                .toByteArray()
        }
        is ChatMessage.Receipt -> {
            val range = if (message.kind == ReceiptKind.Read) 1..1 else 1..MAX_RECEIPT_IDS
            if (message.ids.size !in range) throw fieldError()
            WireWriter(1 + 1 + 1 + message.ids.size * MessageId.SIZE)
                .u8(RECEIPT).u8(message.kind.id).u8(message.ids.size)
                .apply { message.ids.forEach { bytes(it.bytes) } }
                .toByteArray()
        }
        is ChatMessage.Typing -> byteArrayOf(TYPING.toByte(), if (message.active) 1 else 0)
        is ChatMessage.Shared -> {
            if (message.payload.isEmpty()) throw fieldError()
            if (message.payload.size > MAX_SHARED_BYTES) throw WireException(ErrorCode.PROTOCOL_OVERSIZE)
            WireWriter(1 + 2 + message.payload.size).u8(SHARED).u16(message.payload.size).bytes(message.payload)
                .toByteArray()
        }
        is ChatMessage.History -> {
            if (message.payload.isEmpty()) throw fieldError()
            if (message.payload.size > MAX_SHARED_BYTES) throw WireException(ErrorCode.PROTOCOL_OVERSIZE)
            WireWriter(1 + 2 + message.payload.size).u8(HISTORY).u16(message.payload.size).bytes(message.payload)
                .toByteArray()
        }
        is ChatMessage.Restore -> {
            if (message.payload.isEmpty()) throw fieldError()
            if (message.payload.size > MAX_RESTORE_BYTES) throw WireException(ErrorCode.PROTOCOL_OVERSIZE)
            WireWriter(1 + 2 + message.payload.size).u8(RESTORE).u16(message.payload.size).bytes(message.payload)
                .toByteArray()
        }
        is ChatMessage.Together -> {
            if (message.payload.isEmpty()) throw fieldError()
            if (message.payload.size > MAX_TOGETHER_BYTES) throw WireException(ErrorCode.PROTOCOL_OVERSIZE)
            WireWriter(1 + 2 + message.payload.size).u8(TOGETHER).u16(message.payload.size).bytes(message.payload)
                .toByteArray()
        }
        is ChatMessage.Attachment -> encodeAttachment(message)
        is ChatMessage.Sticker -> encodeSticker(message)
        is ChatMessage.ViewOnceOpened -> WireWriter(1 + MessageId.SIZE + Long.SIZE_BYTES)
            .u8(VIEW_ONCE_OPENED).bytes(message.target.bytes).i64(message.atMillis).toByteArray()
        is ChatMessage.DisappearTimer -> {
            if (message.seconds !in 0..MAX_DISAPPEAR_SECONDS) throw fieldError()
            WireWriter(1 + Int.SIZE_BYTES + Long.SIZE_BYTES)
                .u8(DISAPPEAR_TIMER).u32(message.seconds.toLong()).i64(message.atMillis).toByteArray()
        }
        is ChatMessage.CaptureNotice -> WireWriter(CAPTURE_NOTICE_SIZE)
            .u8(CAPTURE_NOTICE).bytes(message.id.bytes).i64(message.sentAtMillis).u8(message.kind.id).toByteArray()
        is ChatMessage.Buddy -> opaque(BUDDY, message.payload, MAX_BUDDY_BYTES)
    }

    /** An opaque payload of 1 to [max] bytes behind its type and a u16 length (chat type 16, ADR-104). */
    /** A buddy message over [raw], which is zeroed: it may hold a transfer key or a return token (ADR-104 L6). */
    private fun buddy(raw: ByteArray): ChatMessage.Buddy = try {
        ChatMessage.Buddy(raw)
    } finally {
        raw.fill(0)
    }

    private fun opaque(type: Int, payload: ByteArray, max: Int): ByteArray {
        if (payload.isEmpty()) throw fieldError()
        if (payload.size > max) throw WireException(ErrorCode.PROTOCOL_OVERSIZE)
        return WireWriter(1 + 2 + payload.size).u8(type).u16(payload.size).bytes(payload).toByteArray()
    }

    /** Type, id, sent time and kind (ADR-101): 26 bytes, always in the first bucket. */
    const val CAPTURE_NOTICE_SIZE = 1 + MessageId.SIZE + Long.SIZE_BYTES + 1

    @Suppress("CyclomaticComplexMethod") // One bound per field, checked before anything is written.
    private fun encodeAttachment(message: ChatMessage.Attachment): ByteArray {
        field(!message.viewOnce || message.captureProtected)
        field(message.disappearAfterSeconds in 0..MAX_DISAPPEAR_SECONDS)
        fits(message.size in 1..MAX_ATTACHMENT_BYTES)
        field(message.contentHash.size == HASH_SIZE && message.transferKey.size == TRANSFER_KEY_SIZE)
        field(message.width in 0..U16_MAX && message.height in 0..U16_MAX)
        field(message.durationMillis in 0..MAX_DURATION_MILLIS)
        fits(message.thumbnail.size <= MAX_THUMBNAIL_BYTES)
        val type = mediaType(message.mediaType)
        val caption = utf8(message.caption, 0, MAX_CAPTION_BYTES)
        val name = fileName(message.name, message.kind)
        val reply = message.replyTo
        val size = ATTACHMENT_FIXED + (if (reply != null) MessageId.SIZE else 0) + type.size +
            message.thumbnail.size + caption.size + name.size
        val flags = (if (message.captureProtected) CAPTURE_PROTECTED else 0) or (if (message.viewOnce) VIEW_ONCE else 0)
        return WireWriter(size)
            .u8(ATTACHMENT).bytes(message.id.bytes).i64(message.sentAtMillis).u8(flags)
            .u8(if (reply != null) HAS_REPLY else 0)
            .apply { reply?.let { bytes(it.bytes) } }
            .u32(message.disappearAfterSeconds.toLong())
            .u8(message.kind.id).i64(message.size)
            .u8(type.size).bytes(type)
            .bytes(message.contentHash).bytes(message.transferKey)
            .u16(message.width).u16(message.height).u32(message.durationMillis)
            .u16(message.thumbnail.size).bytes(message.thumbnail)
            .u16(caption.size).bytes(caption)
            .u8(name.size).bytes(name)
            .toByteArray()
    }

    private fun encodeSticker(message: ChatMessage.Sticker): ByteArray {
        field(!message.sensitive || message.captureProtected)
        field(message.disappearAfterSeconds in 0..MAX_DISAPPEAR_SECONDS)
        field(message.contentHash.size == HASH_SIZE && message.transferKey.size == TRANSFER_KEY_SIZE)
        with(message) { stickerShape(animated, size, width, height, frames, durationMillis) }
        field(message.tags.size <= MAX_STICKER_TAGS)
        val tags = message.tags.map { tag(it) }
        val reply = message.replyTo
        val size = STICKER_FIXED + (if (reply != null) MessageId.SIZE else 0) + tags.sumOf { 1 + it.size }
        val protection = if (message.captureProtected) CAPTURE_PROTECTED else 0
        val flags = protection or (if (message.sensitive) SENSITIVE else 0)
        return WireWriter(size)
            .u8(STICKER).bytes(message.id.bytes).i64(message.sentAtMillis).u8(flags)
            .u8(if (reply != null) HAS_REPLY else 0)
            .apply { reply?.let { bytes(it.bytes) } }
            .u32(message.disappearAfterSeconds.toLong())
            .u8(if (message.animated) ANIMATED_FORMAT else STATIC_FORMAT).u32(message.size.toLong())
            .bytes(message.contentHash).bytes(message.transferKey)
            .u16(message.width).u16(message.height).u16(message.frames).u32(message.durationMillis.toLong())
            .u8(tags.size)
            .apply { tags.forEach { u8(it.size).bytes(it) } }
            .toByteArray()
    }

    /**
     * The bounds every sticker meets on both ends: a canvas within 512 by 512; a static sticker is one frame, no
     * length, at most 300 KiB; an animated one 1 to 120 frames lasting 1 ms to 6 s, at most 1.5 MiB.
     */
    @Suppress("LongParameterList") // One parameter per wire field.
    /** Shared with restore items (ADR-073), so a restored sticker meets exactly the live rules. */
    internal fun stickerShape(animated: Boolean, size: Int, width: Int, height: Int, frames: Int, duration: Int) {
        field(width in 1..MAX_STICKER_SIDE && height in 1..MAX_STICKER_SIDE)
        if (animated) {
            field(frames in 1..MAX_STICKER_FRAMES && duration in 1..MAX_STICKER_MILLIS)
            fits(size in 1..MAX_STICKER_BYTES)
        } else {
            field(frames == 1 && duration == 0)
            fits(size in 1..MAX_STATIC_STICKER_BYTES)
        }
    }

    /** A search tag: 1 to 32 bytes of UTF-8 without control characters (receivers normalize it again). */
    private fun tag(text: String): ByteArray {
        field(text.none { it.isISOControl() })
        return utf8(text, 1, MAX_STICKER_TAG_BYTES)
    }

    /** Type, id, time, flags, reply, timer, format, size, hash, key, width, height, frames, duration, tag count. */
    private const val STICKER_FIXED = 1 + MessageId.SIZE + Long.SIZE_BYTES + 1 + 1 + Int.SIZE_BYTES + 1 +
        Int.SIZE_BYTES + HASH_SIZE + TRANSFER_KEY_SIZE + 2 + 2 + 2 + Int.SIZE_BYTES + 1

    /** Type, id, time, flags, reply flag, timer, kind, size, the four length fields, hash, key, sizes, duration. */
    private const val ATTACHMENT_FIXED = 1 + MessageId.SIZE + Long.SIZE_BYTES + 1 + 1 + Int.SIZE_BYTES + 1 +
        Long.SIZE_BYTES + 1 + HASH_SIZE + TRANSFER_KEY_SIZE + 2 + 2 + Int.SIZE_BYTES + 2 + 2 + 1

    private fun field(valid: Boolean) {
        if (!valid) throw fieldError()
    }

    private fun fits(valid: Boolean) {
        if (!valid) throw WireException(ErrorCode.PROTOCOL_OVERSIZE)
    }

    /** A lower-case media type with exactly one slash, from a closed alphabet (it is shown and used for playback). */
    internal fun mediaType(text: String): ByteArray {
        field(
            text.length in MIN_MEDIA_TYPE_BYTES..MAX_MEDIA_TYPE_BYTES && text.count { it == '/' } == 1 &&
                !text.startsWith('/') && !text.endsWith('/') && text.all { it in MEDIA_TYPE_ALPHABET },
        )
        return text.toByteArray(Charsets.US_ASCII)
    }

    /** Files carry a display name without path separators or control characters; other kinds carry none. */
    internal fun fileName(text: String, kind: AttachmentKind): ByteArray {
        field(kind == AttachmentKind.File || text.isEmpty())
        field(text.none { it == '/' || it == '\\' || it.isISOControl() })
        return utf8(text, 0, MAX_NAME_BYTES)
    }

    private const val MEDIA_TYPE_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789.+-/"

    private fun utf8(text: String, min: Int, max: Int): ByteArray {
        val bytes = StrictUtf8.encode(text) ?: throw fieldError()
        if (bytes.size < min) throw fieldError()
        if (bytes.size > max) throw WireException(ErrorCode.PROTOCOL_OVERSIZE)
        return bytes
    }

    /** Total: unpads strictly, then decodes. Unknown types and extra bits are accepted only from a newer minor. */
    fun decode(padded: ByteArray, senderMinor: Int): Outcome<DecodedChat> {
        val body = when (val unpadded = BUCKETS.unpad(padded)) {
            is Outcome.Failure -> return unpadded
            is Outcome.Success -> unpadded.value
        }
        val newer = senderMinor > ProtocolVersion.MINOR
        // A buddy body may hold a transfer key or a return token: zeroed once read, accepted or not (ADR-104 L6).
        return decodeBody(body, newer).also { if (body.firstOrNull()?.toInt() == BUDDY) body.fill(0) }
    }

    private fun decodeBody(body: ByteArray, newer: Boolean): Outcome<DecodedChat> =
        parseWire(body) { reader ->
            val decoded = when (val type = reader.u8()) {
                TEXT -> DecodedChat.Message(readText(reader, newer))
                EDIT -> DecodedChat.Message(
                    ChatMessage.Edit(reader.id(), reader.i64(), reader.utf8(reader.u16(), 1, MAX_TEXT_BYTES)),
                )
                DELETE -> DecodedChat.Message(ChatMessage.Delete(reader.id(), reader.i64()))
                REACTION -> DecodedChat.Message(
                    ChatMessage.Reaction(reader.id(), reader.i64(), reader.utf8(reader.u8(), 0, MAX_EMOJI_BYTES)),
                )
                RECEIPT -> DecodedChat.Message(readReceipt(reader))
                SHARED -> DecodedChat.Message(ChatMessage.Shared(reader.bytes(reader.u16(), 1, MAX_SHARED_BYTES)))
                ATTACHMENT -> DecodedChat.Message(readAttachment(reader, newer))
                VIEW_ONCE_OPENED -> DecodedChat.Message(ChatMessage.ViewOnceOpened(reader.id(), reader.i64()))
                DISAPPEAR_TIMER -> DecodedChat.Message(readTimer(reader))
                STICKER -> DecodedChat.Message(readSticker(reader, newer))
                HISTORY -> DecodedChat.Message(ChatMessage.History(reader.bytes(reader.u16(), 1, MAX_SHARED_BYTES)))
                RESTORE -> DecodedChat.Message(ChatMessage.Restore(reader.bytes(reader.u16(), 1, MAX_RESTORE_BYTES)))
                TOGETHER -> DecodedChat.Message(
                    ChatMessage.Together(reader.bytes(reader.u16(), 1, MAX_TOGETHER_BYTES)),
                )
                BUDDY -> DecodedChat.Message(buddy(reader.bytes(reader.u16(), 1, MAX_BUDDY_BYTES)))
                // ADR-101: the kind is a closed set, refused from any minor when unknown (a new kind needs a new bit).
                CAPTURE_NOTICE -> DecodedChat.Message(
                    ChatMessage.CaptureNotice(
                        reader.id(),
                        reader.i64(),
                        CaptureKind.fromId(reader.u8()) ?: throw fieldError(),
                    ),
                )
                TYPING -> DecodedChat.Message(
                    ChatMessage.Typing(
                        when (reader.u8()) {
                            0 -> false
                            1 -> true
                            else -> throw fieldError()
                        },
                    ),
                )
                else -> if (newer) DecodedChat.IgnoredUnknown(type) else throw typeError()
            }
            if (newer) reader.skip(reader.remaining)
            decoded
        }

    private fun readText(reader: WireReader, newer: Boolean): ChatMessage.Text {
        val id = reader.id()
        val sentAt = reader.i64()
        val flags = reader.u8()
        if (!newer && flags and CAPTURE_PROTECTED.inv() != 0) throw fieldError()
        val reply = when (reader.u8()) {
            0 -> null
            HAS_REPLY -> reader.id()
            else -> throw fieldError()
        }
        val disappear = reader.u32()
        if (disappear > MAX_DISAPPEAR_SECONDS) throw fieldError()
        val body = reader.utf8(reader.u16(), 1, MAX_TEXT_BYTES)
        return ChatMessage.Text(id, sentAt, flags and CAPTURE_PROTECTED != 0, reply, disappear.toInt(), body)
    }

    private fun readAttachment(reader: WireReader, newer: Boolean): ChatMessage.Attachment {
        val id = reader.id()
        val sentAt = reader.i64()
        val flags = reader.u8()
        field(newer || flags and (CAPTURE_PROTECTED or VIEW_ONCE).inv() == 0)
        val replyFlag = reader.u8()
        field(replyFlag == 0 || replyFlag == HAS_REPLY)
        val reply = if (replyFlag == HAS_REPLY) reader.id() else null
        val disappear = reader.u32()
        field(disappear <= MAX_DISAPPEAR_SECONDS)
        val kind = AttachmentKind.fromId(reader.u8())
        field(kind != null)
        val size = reader.i64()
        field(size in 1..MAX_ATTACHMENT_BYTES)
        val type = String(reader.bytes(reader.u8(), MIN_MEDIA_TYPE_BYTES, MAX_MEDIA_TYPE_BYTES), Charsets.US_ASCII)
        mediaType(type)
        val hash = reader.fixed(HASH_SIZE)
        val key = reader.fixed(TRANSFER_KEY_SIZE)
        val width = reader.u16()
        val height = reader.u16()
        val duration = reader.u32()
        field(duration <= MAX_DURATION_MILLIS)
        val thumbnail = reader.bytes(reader.u16(), 0, MAX_THUMBNAIL_BYTES)
        val caption = reader.utf8(reader.u16(), 0, MAX_CAPTION_BYTES)
        val name = reader.utf8(reader.u8(), 0, MAX_NAME_BYTES)
        fileName(name, kind!!)
        val protected = flags and CAPTURE_PROTECTED != 0
        val viewOnce = flags and VIEW_ONCE != 0
        field(!viewOnce || protected)
        return ChatMessage.Attachment(
            id, sentAt, protected, viewOnce, reply, disappear.toInt(), kind, size, type, hash, key, width, height,
            duration, thumbnail, caption, name,
        )
    }

    private fun readSticker(reader: WireReader, newer: Boolean): ChatMessage.Sticker {
        val id = reader.id()
        val sentAt = reader.i64()
        val flags = reader.u8()
        field(newer || flags and (CAPTURE_PROTECTED or SENSITIVE).inv() == 0)
        val replyFlag = reader.u8()
        field(replyFlag == 0 || replyFlag == HAS_REPLY)
        val reply = if (replyFlag == HAS_REPLY) reader.id() else null
        val disappear = reader.u32()
        field(disappear <= MAX_DISAPPEAR_SECONDS)
        val format = reader.u8()
        field(format == STATIC_FORMAT || format == ANIMATED_FORMAT)
        val size = reader.u32()
        fits(size <= MAX_STICKER_BYTES)
        val hash = reader.fixed(HASH_SIZE)
        val key = reader.fixed(TRANSFER_KEY_SIZE)
        val width = reader.u16()
        val height = reader.u16()
        val frames = reader.u16()
        val duration = reader.u32()
        field(duration <= MAX_STICKER_MILLIS)
        val animated = format == ANIMATED_FORMAT
        stickerShape(animated, size.toInt(), width, height, frames, duration.toInt())
        val count = reader.u8()
        field(count <= MAX_STICKER_TAGS)
        val tags = List(count) { reader.utf8(reader.u8(), 1, MAX_STICKER_TAG_BYTES).also { tag(it) } }
        val protected = flags and CAPTURE_PROTECTED != 0
        val sensitive = flags and SENSITIVE != 0
        field(!sensitive || protected)
        return ChatMessage.Sticker(
            id, sentAt, protected, sensitive, reply, disappear.toInt(), animated, size.toInt(), hash, key, width,
            height, frames, duration.toInt(), tags,
        )
    }

    private fun readTimer(reader: WireReader): ChatMessage.DisappearTimer {
        val seconds = reader.u32()
        if (seconds > MAX_DISAPPEAR_SECONDS) throw fieldError()
        return ChatMessage.DisappearTimer(seconds.toInt(), reader.i64())
    }

    private fun readReceipt(reader: WireReader): ChatMessage.Receipt {
        val kindId = reader.u8()
        val kind = ReceiptKind.entries.firstOrNull { it.id == kindId } ?: throw fieldError()
        val count = reader.u8()
        val range = if (kind == ReceiptKind.Read) 1..1 else 1..MAX_RECEIPT_IDS
        if (count !in range) throw fieldError()
        return ChatMessage.Receipt(kind, List(count) { reader.id() })
    }

    private fun WireReader.id(): MessageId = MessageId.fromBytes(fixed(MessageId.SIZE))!!
}

private fun typeError() = WireException(ErrorCode.PROTOCOL_UNKNOWN_TYPE)

private fun fieldError() = WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
