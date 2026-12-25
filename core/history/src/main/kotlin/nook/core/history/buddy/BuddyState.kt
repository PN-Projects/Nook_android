// Field indices and counts below are those of each value's fixed `|`-separated layout, documented per class.
@file:Suppress("MagicNumber")

package nook.core.history.buddy

import nook.core.protocol.chat.MessageId
import java.util.Base64

/**
 * Persisted buddy backup values (ADR-104), one setting row each, as `|`-separated fields. Every parser is total: a
 * value it cannot read is treated as absent (the engine then starts that part over), never a crash. Keys, transfer
 * keys and wrapped file keys appear here only sealed under the vault key.
 */
internal object BuddyFields {
    private const val SEPARATOR = '|'
    private const val NONE = "-"
    private val b64 = Base64.getEncoder().withoutPadding()
    private val unb64 = Base64.getDecoder()

    fun join(vararg fields: String): String = fields.joinToString(SEPARATOR.toString())

    fun split(value: String?, count: Int): List<String>? =
        value?.split(SEPARATOR)?.takeIf { it.size == count && it.none(String::isEmpty) }

    fun b64(bytes: ByteArray?): String = bytes?.let { b64.encodeToString(it) } ?: NONE

    fun bytes(text: String): ByteArray? = if (text == NONE) {
        null
    } else {
        try {
            unb64.decode(text)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    fun long(text: String): Long? = text.toLongOrNull()

    fun id(text: String): MessageId? = if (text == NONE) null else MessageId.parse(text)

    fun idText(id: MessageId?): String = id?.text ?: NONE

    fun flag(value: Boolean) = if (value) "1" else "0"

    /** A SHA-256 as hex, or [NONE]. */
    fun hashText(hash: String?): String = hash ?: NONE

    /** A field [hashText] wrote: a 32-byte hex hash, or null for [NONE]; [INVALID] for anything else. */
    fun hashOrNone(text: String): String? = when {
        text == NONE -> null
        Hex.parse(text)?.size == StoredBlob.HASH_SIZE -> text
        else -> INVALID
    }

    const val INVALID = "!"
}

/**
 * The owner's choice: [On] with what it carries, the header, the sealed key and the return [check] (SHA-256 of the
 * return token, hex) every Keep offer carries; or off with a Delete still owed.
 */
internal sealed interface OwnState {
    data class On(
        val parts: Int,
        val header: ByteArray,
        val sealedKey: ByteArray,
        val check: String,
    ) : OwnState {
        override fun equals(other: Any?): Boolean = other is On && other.parts == parts && other.check == check &&
            other.header.contentEquals(header) && other.sealedKey.contentEquals(sealedKey)

        override fun hashCode(): Int = header.contentHashCode()
        override fun toString(): String = "On(parts=$parts)"
    }

    /** Turned off while apart: the partner's phone is told to delete at the next session. */
    data object OffOwed : OwnState

    fun encode(): String = when (this) {
        is On -> BuddyFields.join(
            ON,
            parts.toString(),
            BuddyFields.b64(header),
            BuddyFields.b64(sealedKey),
            check,
        )
        OffOwed -> OFF_OWED
    }

    companion object {
        private const val ON = "on"
        private const val OFF_OWED = "off"

        fun parse(value: String?): OwnState? {
            if (value == OFF_OWED) return OffOwed
            val f = BuddyFields.split(value, 5) ?: return null
            if (f[0] != ON) return null
            val parts = f[1].toIntOrNull()?.takeIf { it in 1..BuddyLimits.ALL_PARTS } ?: return null
            if (Hex.parse(f[4])?.size != StoredBlob.HASH_SIZE) return null
            return On(parts, BuddyFields.bytes(f[2]) ?: return null, BuddyFields.bytes(f[3]) ?: return null, f[4])
        }
    }
}

/** A blob in the vault with what is known about it. [offer]: the live offer's id and sealed transfer key, if any. */
internal data class StoredBlob(
    val size: Long,
    val hash: String,
    val wrappedKey: ByteArray,
    val at: Long,
    /** Owner: the content fingerprint it was built from. Keeper: the pairing it belongs to. Fetch: unused. */
    val tag: String,
    /** Keeper: when it was found orphaned (its pairing ended by a replacement), else 0. */
    val orphanedAt: Long = 0,
    /**
     * Keeper: the last session with the partner this blob is bound to (wall clock). A blob whose owner has not
     * connected for [BuddyEngine.KEEPER_SILENCE_MILLIS] is shredded (ADR-104 item 9). Owner and fetch: [at].
     */
    val seenAt: Long = at,
    /**
     * Keeper: the return check the Keep offer carried (SHA-256 of the return token, hex); a Fetch whose token hashes
     * to it is the only way the blob goes back (security re-review M5). Null for the owner's and the fetched blob.
     */
    val check: String? = null,
    /** Keeper: the blob's first [nook.core.protocol.buddy.BuddyCodec.HEADER_SIZE] bytes, verbatim, for Have. */
    val header: ByteArray? = null,
) {
    fun file(name: String): BuddyFile = BuddyFile(name, size, Hex.parse(hash) ?: ByteArray(0), wrappedKey)

    fun encode(): String = BuddyFields.join(
        size.toString(),
        hash,
        BuddyFields.b64(wrappedKey),
        at.toString(),
        tag,
        orphanedAt.toString(),
        seenAt.toString(),
        BuddyFields.hashText(check),
        BuddyFields.b64(header),
    )

    override fun equals(other: Any?): Boolean = other is StoredBlob && other.encode() == encode()
    override fun hashCode(): Int = hash.hashCode()
    override fun toString(): String = "StoredBlob(size=$size)"

    companion object {
        fun of(file: BuddyFile, at: Long, tag: String) =
            StoredBlob(file.size, Hex.of(file.hash), file.wrappedKey, at, tag)

        fun parse(value: String?): StoredBlob? {
            val f = BuddyFields.split(value, 9) ?: return null
            val size = BuddyFields.long(f[0])?.takeIf { it in 1..BuddyLimits.MAX_BLOB_BYTES } ?: return null
            if (Hex.parse(f[1])?.size != HASH_SIZE) return null
            val key = BuddyFields.bytes(f[2]) ?: return null
            val at = BuddyFields.long(f[3]) ?: return null
            val orphaned = BuddyFields.long(f[5]) ?: return null
            val seen = BuddyFields.long(f[6]) ?: return null
            val check = BuddyFields.hashOrNone(f[7])
            if (check == BuddyFields.INVALID) return null
            return StoredBlob(size, f[1], key, at, f[4], orphaned, seen, check, BuddyFields.bytes(f[8]))
        }

        const val HASH_SIZE = 32
    }
}

/** A live offer this phone serves: its id and its transfer key sealed under the vault key. */
internal data class LiveOffer(val id: MessageId, val sealedKey: ByteArray, val hash: String) {
    fun encode(): String = BuddyFields.join(id.text, BuddyFields.b64(sealedKey), hash)

    override fun equals(other: Any?): Boolean = other is LiveOffer && other.id == id
    override fun hashCode(): Int = id.hashCode()
    override fun toString(): String = "LiveOffer"

    companion object {
        fun parse(value: String?): LiveOffer? {
            val f = BuddyFields.split(value, 3) ?: return null
            val id = BuddyFields.id(f[0]) ?: return null
            return LiveOffer(id, BuddyFields.bytes(f[1]) ?: return null, f[2])
        }
    }
}

/**
 * A blob on its way to this phone: the offer, the sealed transfer key and the partial file of sealed chunks; the
 * Keep offer's return [check] (null for a fetch), and [seenAt], the last session with the partner that sent it (wall
 * clock): a half-received blob whose sender stays silent for [BuddyEngine.KEEPER_SILENCE_MILLIS] is shredded like a
 * whole one (security re-review M2).
 */
internal data class Pending(
    val id: MessageId,
    val size: Long,
    val hash: String,
    val sealedKey: ByteArray,
    val partial: String,
    val check: String?,
    val seenAt: Long,
) {
    fun encode(): String = BuddyFields.join(
        id.text,
        size.toString(),
        hash,
        BuddyFields.b64(sealedKey),
        partial,
        BuddyFields.hashText(check),
        seenAt.toString(),
    )

    override fun equals(other: Any?): Boolean = other is Pending && other.id == id
    override fun hashCode(): Int = id.hashCode()
    override fun toString(): String = "Pending(size=$size)"

    companion object {
        fun parse(value: String?): Pending? {
            val f = BuddyFields.split(value, 7) ?: return null
            val id = BuddyFields.id(f[0]) ?: return null
            val size = BuddyFields.long(f[1])?.takeIf { it in 1..BuddyLimits.MAX_BLOB_BYTES } ?: return null
            if (Hex.parse(f[2])?.size != StoredBlob.HASH_SIZE) return null
            val check = BuddyFields.hashOrNone(f[5])
            if (check == BuddyFields.INVALID) return null
            val seen = BuddyFields.long(f[6]) ?: return null
            return Pending(id, size, f[2], BuddyFields.bytes(f[3]) ?: return null, f[4], check, seen)
        }
    }
}

/**
 * What the partner's phone last said it keeps for this phone ([heldHash] and size, or none, with the blob's [header]
 * the new phone derives the return token with), whether it refused the blob with [refusedHash], whether its person
 * deleted it ([deleted]: no more offers until this person asks), and whether it [denied] the latest Fetch (the typed
 * code did not match).
 */
internal data class PartnerView(
    val heldHash: String?,
    val heldSize: Long,
    val storedAt: Long,
    val refusedHash: String?,
    val deleted: Boolean,
    val header: ByteArray? = null,
    val denied: Boolean = false,
) {
    fun encode(): String = BuddyFields.join(
        heldHash ?: "-",
        heldSize.toString(),
        storedAt.toString(),
        refusedHash ?: "-",
        BuddyFields.flag(deleted),
        BuddyFields.b64(header),
        BuddyFields.flag(denied),
    )

    override fun equals(other: Any?): Boolean = other is PartnerView && other.encode() == encode()
    override fun hashCode(): Int = heldHash.hashCode()

    companion object {
        val NONE = PartnerView(null, 0, 0, null, false)

        fun parse(value: String?): PartnerView {
            val f = BuddyFields.split(value, 7) ?: return NONE
            return PartnerView(
                heldHash = f[0].takeIf { it != "-" },
                heldSize = BuddyFields.long(f[1]) ?: 0,
                storedAt = BuddyFields.long(f[2]) ?: 0,
                refusedHash = f[3].takeIf { it != "-" },
                deleted = f[4] == "1",
                header = BuddyFields.bytes(f[5]),
                denied = f[6] == "1",
            )
        }
    }
}

/**
 * The owner's new phone asked for its backup back: the [header] the keeper described and the key derived from the
 * typed recovery code, sealed under the vault key bound to that header (BuddyStore.sealBuddyKey). Each Fetch carries
 * the return token derived from it; the fetched blob opens with it.
 */
internal class FetchKey(val header: ByteArray, val sealedKey: ByteArray) {
    fun encode(): String = BuddyFields.join(BuddyFields.b64(header), BuddyFields.b64(sealedKey))

    override fun toString(): String = "FetchKey"

    companion object {
        fun parse(value: String?): FetchKey? {
            val f = BuddyFields.split(value, 2) ?: return null
            return FetchKey(BuddyFields.bytes(f[0]) ?: return null, BuddyFields.bytes(f[1]) ?: return null)
        }
    }
}
