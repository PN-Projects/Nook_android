package nook.core.protocol.buddy

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.chat.MessageId
import nook.core.protocol.wire.WireException
import nook.core.protocol.wire.WireReader
import nook.core.protocol.wire.WireWriter
import nook.core.protocol.wire.parseWire

/** Which way an offered blob goes (ADR-104): to the partner for keeping, or back to its owner's new phone. */
enum class BuddyPurpose(val wire: Int) {
    /** The owner's phone offers its newest backup; the partner's phone keeps it as opaque bytes. */
    Keep(1),

    /** The partner's phone returns the backup it keeps, after the owner's new phone asked with [BuddyMessage.Fetch]. */
    Return(2),
    ;

    companion object {
        fun of(wire: Int): BuddyPurpose? = entries.firstOrNull { it.wire == wire }
    }
}

/** Why a kept backup goes (ADR-104). A closed set: a new reason needs a new Caps bit. */
enum class BuddyDeleteReason(val wire: Int) {
    /** The owner turned buddy backup off: the partner's phone shreds the copy it keeps. */
    OwnerTurnedOff(1),

    /** The partner deleted the copy on their phone: the owner's phone stops offering until the owner asks again. */
    KeeperDeleted(2),
    ;

    companion object {
        fun of(wire: Int): BuddyDeleteReason? = entries.firstOrNull { it.wire == wire }
    }
}

/**
 * Buddy backup messages (ADR-104, PROTOCOL.md section 16.5), the payload of chat type 16 inside the chat ratchet,
 * never under a static key (CLAUDE.md rule 19). They only announce and steer: the blob itself moves on the transfer
 * channel (PROTOCOL.md section 7) under the offer's [Offer.id] and [Offer.transferKey], hash-verified and resumable.
 * The blob is opaque to everyone but its owner: these messages carry its size and hash, never anything inside it.
 */
sealed interface BuddyMessage {
    /**
     * A blob of [size] bytes whose SHA-256 is [hash] waits to be fetched under [id] (the transfer channel's item id)
     * and [transferKey] (the chunk key, PROTOCOL.md section 7). [purpose] says which slot it fills. A Keep offer also
     * carries [returnCheck], SHA-256 of the return token derived from the recovery code: the keeper stores it and
     * returns the blob only to a [Fetch] whose token hashes to it (security re-review M5). A Return offer has none.
     * Holds a transfer key: [close] zeroes it once the offer is handled (security re-review L6).
     */
    class Offer(
        val id: MessageId,
        val purpose: BuddyPurpose,
        val size: Long,
        hash: ByteArray,
        transferKey: ByteArray,
        returnCheck: ByteArray? = null,
    ) : BuddyMessage, AutoCloseable {
        private val hashBytes = hash.copyOf()
        private val keyBytes = transferKey.copyOf()
        private val checkBytes = returnCheck?.copyOf()

        val hash: ByteArray get() = hashBytes.copyOf()

        /** A copy the caller zeroes after use. */
        val transferKey: ByteArray get() = keyBytes.copyOf()

        /** The transfer key's length, read without copying the key (security re-review L6). */
        internal val transferKeySize: Int get() = keyBytes.size

        /** Keep offers only: SHA-256 of the return token (not secret: guessing against it costs Argon2id). */
        val returnCheck: ByteArray? get() = checkBytes?.copyOf()

        /** Zeroes the transfer key this offer holds. Idempotent. */
        override fun close() = keyBytes.fill(0)

        override fun equals(other: Any?): Boolean = other is Offer && other.id == id && other.purpose == purpose &&
            other.size == size && other.hashBytes.contentEquals(hashBytes) &&
            other.keyBytes.contentEquals(keyBytes) && other.checkBytes.contentEquals(checkBytes)

        override fun hashCode(): Int = id.hashCode()

        override fun toString(): String = "Offer($purpose, size=$size)"
    }

    /**
     * What the keeping phone holds for its partner now: nothing ([held] null), or one blob. [refused]: the latest
     * offer was not taken (over the cap or no room), and the blob described, if any, is the previous one, still kept.
     * [denied]: the latest [Fetch] carried a token that does not match the kept blob (the wrong recovery code).
     */
    class Have(val held: Held?, val refused: Boolean, val denied: Boolean = false) : BuddyMessage {
        override fun equals(other: Any?): Boolean =
            other is Have && other.held == held && other.refused == refused && other.denied == denied

        override fun hashCode(): Int =
            ((held?.hashCode() ?: 0) * HASH_PRIME + refused.hashCode()) * HASH_PRIME + denied.hashCode()

        override fun toString(): String = "Have(held=${held != null}, refused=$refused, denied=$denied)"

        private companion object {
            const val HASH_PRIME = 31
        }
    }

    /**
     * One kept blob as [Have] describes it: [storedAtMillis] is the keeping phone's clock, a hint for display only.
     * [header] is the blob's first [BuddyCodec.HEADER_SIZE] bytes, copied verbatim and never interpreted by the
     * keeper: the owner's new phone needs its salt and parameters to derive the return token from the typed code.
     */
    class Held(val size: Long, hash: ByteArray, val storedAtMillis: Long, header: ByteArray) {
        private val hashBytes = hash.copyOf()
        private val headerBytes = header.copyOf()

        val hash: ByteArray get() = hashBytes.copyOf()
        val header: ByteArray get() = headerBytes.copyOf()

        override fun equals(other: Any?): Boolean = other is Held && other.size == size &&
            other.hashBytes.contentEquals(hashBytes) && other.storedAtMillis == storedAtMillis &&
            other.headerBytes.contentEquals(headerBytes)

        override fun hashCode(): Int = hashBytes.contentHashCode()

        override fun toString(): String = "Held(size=$size)"
    }

    /** A kept blob goes, for [reason]. */
    data class Delete(val reason: BuddyDeleteReason) : BuddyMessage

    /**
     * The owner's new phone asks for its backup back (after re-pairing) with the return token derived from the typed
     * recovery code; answered with a Return [Offer] only when SHA-256([token]) matches the kept blob's check, else with
     * [Have] denied. [close] zeroes the token.
     */
    class Fetch(token: ByteArray) : BuddyMessage, AutoCloseable {
        private val tokenBytes = token.copyOf()

        /** A copy the caller zeroes after use. */
        val token: ByteArray get() = tokenBytes.copyOf()

        override fun close() = tokenBytes.fill(0)

        override fun equals(other: Any?): Boolean = other is Fetch && other.tokenBytes.contentEquals(tokenBytes)

        override fun hashCode(): Int = 0

        override fun toString(): String = "Fetch"
    }
}

/**
 * The buddy backup codec (ADR-104). Big-endian, every field bounded, total: any input yields a message or a
 * Protocol-family error, and the encoder refuses exactly what the decoder would. Layouts after the type byte:
 *
 * - 1 Offer: id (16) | purpose (u8: 1 keep, 2 return) | size (i64, [MIN_BLOB_BYTES] to [MAX_BLOB_BYTES]) |
 *   hash (32) | key (32) | keep only: return check (32)
 * - 2 Have: flags (u8: bit 0 held, bit 1 refused, bit 2 denied) | when held: size (i64, [MIN_BLOB_BYTES] to
 *   [MAX_BLOB_BYTES]) | hash (32) | stored time (i64, 0 to 2^48 - 1) | header ([HEADER_SIZE])
 * - 3 Delete: reason (u8: 1 owner turned off, 2 keeper deleted)
 * - 4 Fetch: return token (32)
 *
 * Every message is at most [MAX_MESSAGE] bytes. O(1) time and memory per message.
 */
object BuddyCodec {
    /**
     * The one size cap of a buddy backup blob (ADR-104): the owner never builds a larger one, the keeper never takes
     * one, and the wire refuses to describe one. Header, records and the streaming tags included.
     */
    const val MAX_BLOB_BYTES = 64L * 1024 * 1024

    const val HASH_SIZE = 32
    const val KEY_SIZE = 32
    const val TOKEN_SIZE = 32

    /** A blob's plaintext header (core:crypto BuddyHeader.SIZE), which [BuddyMessage.Held] carries verbatim. */
    const val HEADER_SIZE = 50

    /** The smallest blob the wire describes: its header and at least one byte more. */
    const val MIN_BLOB_BYTES = HEADER_SIZE + 1L

    /** The largest time a [BuddyMessage.Held] may carry: the 48 bits a message identifier's clock has. */
    const val MAX_TIME = (1L shl 48) - 1

    /** The Offer's type byte (PROTOCOL.md section 16.5). */
    const val OFFER_TYPE = 1
    private const val OFFER = OFFER_TYPE
    private const val HAVE = 2
    private const val DELETE = 3
    private const val FETCH = 4
    private const val HELD = 1
    private const val REFUSED = 2
    private const val DENIED = 4
    private const val OFFER_SIZE = 1 + MessageId.SIZE + 1 + Long.SIZE_BYTES + HASH_SIZE + KEY_SIZE
    private const val KEEP_OFFER_SIZE = OFFER_SIZE + HASH_SIZE
    private const val HELD_FIELDS = Long.SIZE_BYTES + HASH_SIZE + Long.SIZE_BYTES + HEADER_SIZE
    private val SIZES = MIN_BLOB_BYTES..MAX_BLOB_BYTES

    /** The largest encoded message (a Keep offer). */
    const val MAX_MESSAGE = KEEP_OFFER_SIZE

    fun encode(message: BuddyMessage): Outcome<ByteArray> = try {
        Outcome.Success(encodeBody(message))
    } catch (invalid: WireException) {
        failure(invalid.code)
    }

    private fun encodeBody(message: BuddyMessage): ByteArray = when (message) {
        is BuddyMessage.Offer -> encodeOffer(message)
        is BuddyMessage.Have -> {
            val held = message.held
            val flags = (if (held != null) HELD else 0) or (if (message.refused) REFUSED else 0) or
                (if (message.denied) DENIED else 0)
            if (held == null) {
                WireWriter(2).u8(HAVE).u8(flags).toByteArray()
            } else {
                if (held.size !in SIZES || held.storedAtMillis !in 0..MAX_TIME) throw field()
                val hash = held.hash
                val header = held.header
                if (hash.size != HASH_SIZE || header.size != HEADER_SIZE) throw field()
                WireWriter(2 + HELD_FIELDS).u8(HAVE).u8(flags).i64(held.size).bytes(hash).i64(held.storedAtMillis)
                    .bytes(header).toByteArray()
            }
        }
        is BuddyMessage.Delete -> WireWriter(2).u8(DELETE).u8(message.reason.wire).toByteArray()
        is BuddyMessage.Fetch -> {
            val token = message.token
            try {
                if (token.size != TOKEN_SIZE) throw field()
                WireWriter(1 + TOKEN_SIZE).u8(FETCH).bytes(token).toByteArray()
            } finally {
                token.fill(0)
            }
        }
    }

    private fun encodeOffer(message: BuddyMessage.Offer): ByteArray {
        val hash = message.hash
        val check = message.returnCheck
        val key = message.transferKey
        return try {
            if (!offerFields(message)) throw field()
            val writer = WireWriter(if (check != null) KEEP_OFFER_SIZE else OFFER_SIZE).u8(OFFER)
                .bytes(message.id.bytes).u8(message.purpose.wire).i64(message.size).bytes(hash).bytes(key)
            if (check != null) writer.bytes(check)
            writer.toByteArray()
        } finally {
            key.fill(0)
        }
    }

    /**
     * A size in range, a 32-byte hash and key, and a 32-byte return check exactly when the purpose is Keep: a Keep
     * offer carries the check, a Return offer never does. O(1).
     */
    private fun offerFields(message: BuddyMessage.Offer): Boolean {
        val check = message.returnCheck
        val keep = message.purpose == BuddyPurpose.Keep
        val checked = (check != null) == keep && (check?.size ?: HASH_SIZE) == HASH_SIZE
        val sized = message.hash.size == HASH_SIZE && message.transferKeySize == KEY_SIZE
        return message.size in SIZES && sized && checked
    }

    /** Total: a message or PROTOCOL_*; nothing may follow a message. */
    fun decode(bytes: ByteArray): Outcome<BuddyMessage> {
        if (bytes.size > MAX_MESSAGE) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        return parseWire(bytes) { reader ->
            when (reader.u8()) {
                OFFER -> readOffer(reader)
                HAVE -> readHave(reader)
                DELETE -> BuddyMessage.Delete(BuddyDeleteReason.of(reader.u8()) ?: throw field())
                FETCH -> readFetch(reader)
                else -> throw WireException(ErrorCode.PROTOCOL_UNKNOWN_TYPE)
            }
        }
    }

    private fun readOffer(reader: WireReader): BuddyMessage.Offer {
        val id = MessageId.fromBytes(reader.fixed(MessageId.SIZE)) ?: throw field()
        val purpose = BuddyPurpose.of(reader.u8()) ?: throw field()
        val size = reader.i64()
        if (size !in SIZES) throw field()
        val hash = reader.fixed(HASH_SIZE)
        val key = reader.fixed(KEY_SIZE)
        return try {
            val check = if (purpose == BuddyPurpose.Keep) reader.fixed(HASH_SIZE) else null
            // Nothing may follow: checked before the offer copies the key, so a refused one leaves no copy behind.
            reader.expectEnd()
            BuddyMessage.Offer(id, purpose, size, hash, key, check)
        } finally {
            key.fill(0)
        }
    }

    private fun readFetch(reader: WireReader): BuddyMessage.Fetch {
        val token = reader.fixed(TOKEN_SIZE)
        return try {
            reader.expectEnd() // before the token is copied into a message (security re-review L6)
            BuddyMessage.Fetch(token)
        } finally {
            token.fill(0)
        }
    }

    private fun readHave(reader: WireReader): BuddyMessage.Have {
        val flags = reader.u8()
        if (flags and (HELD or REFUSED or DENIED).inv() != 0) throw field()
        val held = if (flags and HELD == 0) {
            null
        } else {
            val size = reader.i64()
            if (size !in SIZES) throw field()
            val hash = reader.fixed(HASH_SIZE)
            val at = reader.i64()
            if (at !in 0..MAX_TIME) throw field()
            BuddyMessage.Held(size, hash, at, reader.fixed(HEADER_SIZE))
        }
        return BuddyMessage.Have(held, flags and REFUSED != 0, flags and DENIED != 0)
    }

    private fun field() = WireException(ErrorCode.PROTOCOL_INVALID_FIELD)
}
