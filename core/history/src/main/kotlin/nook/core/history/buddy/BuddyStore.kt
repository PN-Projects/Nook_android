package nook.core.history.buddy

import nook.core.common.result.Outcome
import nook.core.crypto.SecretBytes
import nook.core.storage.db.ChatSettingKeys
import java.io.InputStream
import java.io.OutputStream

/**
 * The settings a buddy backup may carry (ADR-104 item 5): preferences that are not secrets, by allow-list, never keys,
 * ratchet, pairing, lock or sharing state. Values are what the app writes ("0" or "1"); anything else is skipped.
 */
object BuddySettings {
    val ALLOWED: List<String> = listOf(
        ChatSettingKeys.AUTO_ACCEPT_MEDIA,
        ChatSettingKeys.MEDIA_PAUSED,
        ChatSettingKeys.MEDIA_INTRO_SEEN,
        ChatSettingKeys.GALLERY_NOTICE_SEEN,
    ).sorted()

    fun allowed(key: String, value: String): Boolean = key in ALLOWED && (value == "0" || value == "1")
}

/** The Verified partner as buddy backup binds to it: its identity hash and when this pairing began. */
data class BuddyPairing(val partner: String, val pairedAtMillis: Long) {
    override fun toString(): String = "BuddyPairing(redacted)"
}

/** A blob in the vault: its random name, plaintext size, SHA-256 and per-file key sealed under the vault key. */
class BuddyFile(val name: String, val size: Long, hash: ByteArray, wrappedKey: ByteArray) {
    private val hashBytes = hash.copyOf()
    private val keyBytes = wrappedKey.copyOf()
    val hash: ByteArray get() = hashBytes.copyOf()
    val wrappedKey: ByteArray get() = keyBytes.copyOf()

    override fun toString(): String = "BuddyFile(size=$size)"
}

/** Settings as one transaction sees them. Keys are BuddyKeys and BuddySettings constants. */
interface BuddyTx {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(keys: List<String>)

    /** The Verified partner, or null. */
    fun pairing(): BuddyPairing?
}

/** A library sticker as the owner's phone holds it: what the blob records, and where its file is (never recorded). */
class BuddyStickerRow(
    val record: BuddyRecord.Sticker,
    val fileId: String,
    val fileName: String,
    wrappedKey: ByteArray,
) {
    private val keyBytes = wrappedKey.copyOf()
    val wrappedKey: ByteArray get() = keyBytes.copyOf()

    override fun toString(): String = "BuddyStickerRow"
}

/**
 * What one backup carries, read in one transaction (metadata only; sticker bytes stream from the vault while the blob
 * is written). Every list is bounded by [BuddyLimits] and sorted the way the blob orders them.
 */
class BuddySnapshot(
    val settings: List<BuddyRecord.Setting>,
    val stickers: List<BuddyStickerRow>,
    val packs: List<BuddyRecord.Pack>,
    val memberships: List<BuddyRecord.Membership>,
) {
    override fun toString(): String = "BuddySnapshot(stickers=${stickers.size}, packs=${packs.size})"
}

/** Reads sticker files while a blob is written; null when the vault no longer holds one. */
fun interface BuddyStickerFiles {
    fun open(row: BuddyStickerRow): InputStream?
}

/** What a restore merged. */
data class BuddyMerged(val settings: Int, val stickers: Int, val packs: Int, val skipped: Int)

/**
 * Where buddy backup keeps its state and its blobs (ADR-104). Implemented over the encrypted database and the vault by
 * [RoomBuddyStore]; in memory for tests. Every call fails with STORAGE_LOCKED while storage is locked, never throws.
 */
@Suppress("TooManyFunctions") // One method per storage step; the engine composes them.
interface BuddyStore {
    suspend fun <T> transaction(block: (BuddyTx) -> T): Outcome<T>

    /** Streams what [producer] writes into a new vault file bound to [id], at most [maxBytes]; hashes it. */
    suspend fun writeFile(
        id: String,
        maxBytes: Long,
        producer: (OutputStream, BuddyStickerFiles) -> Outcome<Unit>,
    ): Outcome<BuddyFile>

    suspend fun openFile(id: String, file: BuddyFile): Outcome<InputStream>
    suspend fun shredFile(name: String)

    /** Partial transfer files: sealed chunks appended in order, opened as plaintext only once whole. */
    suspend fun newPartial(): Outcome<String>
    suspend fun partialHeld(name: String, size: Long): Outcome<Long>
    suspend fun appendPartial(name: String, size: Long, index: Long, sealed: ByteArray): Outcome<Unit>
    suspend fun openPartial(name: String, size: Long, id: ByteArray, key: SecretBytes): Outcome<InputStream>
    suspend fun shredPartial(name: String)

    /** Bytes free where blobs live; 0 when unknown (fails closed). */
    suspend fun freeBytes(): Long

    /** A transfer key sealed under the vault key, bound to [label]. */
    suspend fun sealTransferKey(label: String, key: ByteArray): Outcome<ByteArray>
    suspend fun openTransferKey(label: String, sealed: ByteArray): Outcome<SecretBytes>

    /** The owner's buddy key sealed under the vault key, bound to its blob [header]. */
    suspend fun sealBuddyKey(header: ByteArray, key: ByteArray): Outcome<ByteArray>
    suspend fun openBuddyKey(header: ByteArray, sealed: ByteArray): Outcome<SecretBytes>

    /** The content of a backup carrying [parts], read in one transaction. */
    suspend fun snapshot(parts: Int): Outcome<BuddySnapshot>

    /** Restore merge: settings this phone has never set, in one transaction. */
    suspend fun mergeSettings(settings: List<BuddyRecord.Setting>): Outcome<Int>

    /**
     * Restore merge: one sticker and its checked bytes. A sticker already in the library keeps its row (it only becomes
     * sensitive if this one is, never less). The file is written to the vault before its row and shredded if the row
     * exists by then. True when it was added.
     */
    suspend fun mergeSticker(sticker: BuddyRecord.Sticker, bytes: ByteArray): Outcome<Boolean>

    /** Restore merge: packs this phone does not have, with their memberships; existing packs stay as they are. */
    suspend fun mergePacks(packs: List<BuddyRecord.Pack>, memberships: List<BuddyRecord.Membership>): Outcome<Int>
}
