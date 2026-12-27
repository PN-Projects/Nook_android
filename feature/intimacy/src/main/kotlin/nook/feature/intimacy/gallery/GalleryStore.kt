package nook.feature.intimacy.gallery

import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.catching
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.XChaCha20Poly1305
import nook.feature.intimacy.store.IntimacyVault
import nook.feature.intimacy.wire.GalleryWire
import java.io.File
import java.io.IOException

/**
 * The Just us gallery on this phone (INTIMACY_MODE.md section 3.7, ADR-121 item 2): a separate attachment area under
 * the Intimacy key tier, never the vault's index, the chat, a cache or shared storage.
 *
 * - Each photo is one file `gallery/<id>.bin`, sealed with XChaCha20-Poly1305 under its own random key, with
 *   associated data `L("nook/v1/intimacy/store") || "gallery-item" || id`.
 * - The keys live only in [GalleryIndex], sealed under the Intimacy key in `gallery/index.bin` (associated data
 *   `L("nook/v1/intimacy/store") || "gallery-index"`). Locked, neither opens: the Intimacy key is not in memory.
 * - [delete] crypto-shreds: the photo's key leaves the sealed index (written whole and atomically), the key bytes are
 *   zeroed, then the file is overwritten and removed. Turning the mode off destroys the Keystore key that wraps the
 *   Intimacy key, which makes every index and photo unreadable at once, and [IntimacyVault.shred] scrubs the area.
 * - [load] sweeps files the index does not name (an interrupted write), FR-MEDIA-18 style.
 *
 * Every call runs under [IntimacyVault.whileEnabled], so nothing is written after the tier was shredded. Blocking I/O:
 * call on an I/O dispatcher. Costs: [put] and [read] are O(photo size), at most [GalleryWire.MAX_PHOTO_BYTES]; index
 * writes O([GalleryIndex.MAX_ITEMS]).
 */
internal class GalleryStore(
    private val directory: File,
    private val vault: IntimacyVault,
    private val random: SecureRandomSource,
) {
    private val indexFile get() = File(directory, INDEX_FILE)

    /** Reads the index (empty when there is none yet) and removes any file it does not name. */
    fun load(key: SecretBytes): Outcome<GalleryIndex> = vault.whileEnabled {
        val index = if (indexFile.isFile) readIndex(key) else Outcome.Success(GalleryIndex.EMPTY)
        if (index is Outcome.Success) sweep(index.value)
        index
    }

    /**
     * Seals [plain] as a new photo [id] in [state] and returns the new index. PLATFORM_RESOURCE_EXHAUSTED when the
     * gallery is full or the photo too large; STORAGE_CONSTRAINT_VIOLATION when [id] is already there.
     */
    fun put(
        key: SecretBytes,
        index: GalleryIndex,
        id: ByteArray,
        plain: ByteArray,
        state: GalleryState,
    ): Outcome<GalleryIndex> = vault.whileEnabled {
        when {
            index.full || plain.isEmpty() || plain.size > GalleryWire.MAX_PHOTO_BYTES ->
                failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
            index.find(id) != null -> failure(ErrorCode.STORAGE_CONSTRAINT_VIOLATION)
            else -> putLocked(key, index, id, plain, state)
        }
    }

    private fun putLocked(
        key: SecretBytes,
        index: GalleryIndex,
        id: ByteArray,
        plain: ByteArray,
        state: GalleryState,
    ): Outcome<GalleryIndex> {
        val itemKey = SecretBytes.random(GalleryIndex.KEY_SIZE, random)
        val sealed = XChaCha20Poly1305.seal(itemKey, plain, itemData(id), random)
        if (sealed is Outcome.Failure) {
            itemKey.close()
            return sealed
        }
        val ensured = if (directory.isDirectory || directory.mkdirs()) Outcome.Unit else failure(ErrorCode.STORAGE_IO)
        val file = fileOf(id)
        val written = if (ensured is Outcome.Failure) {
            ensured
        } else {
            write(file, byteArrayOf(FORMAT) + (sealed as Outcome.Success).value)
        }
        if (written is Outcome.Failure) {
            itemKey.close()
            return written
        }
        val entry = GalleryEntry(id, itemKey.read { it.copyOf() }, plain.size, state)
        itemKey.close()
        val next = GalleryIndex(index.entries + entry)
        val saved = saveIndex(key, next)
        if (saved is Outcome.Failure) {
            entry.wipe()
            scrub(file)
            return saved
        }
        return Outcome.Success(next)
    }

    /** Opens photo [id] into memory; the caller zeroes the bytes once drawn. STORAGE_NOT_FOUND when it is gone. */
    fun read(index: GalleryIndex, id: ByteArray): Outcome<ByteArray> = vault.whileEnabled {
        val entry = index.find(id) ?: return@whileEnabled failure(ErrorCode.STORAGE_NOT_FOUND)
        val file = fileOf(id)
        if (!file.isFile) return@whileEnabled failure(ErrorCode.STORAGE_NOT_FOUND)
        if (file.length() > MAX_ITEM_FILE) return@whileEnabled failure(ErrorCode.STORAGE_CORRUPT)
        val bytes = when (val read = catching<IOException, ByteArray>(ErrorCode.STORAGE_IO) { file.readBytes() }) {
            is Outcome.Failure -> return@whileEnabled read
            is Outcome.Success -> read.value
        }
        if (bytes.isEmpty() || bytes[0] != FORMAT) return@whileEnabled failure(ErrorCode.STORAGE_CORRUPT)
        SecretBytes.copyOf(entry.key).use { itemKey ->
            XChaCha20Poly1305.open(itemKey, bytes.copyOfRange(1, bytes.size), itemData(id))
        }
    }

    /** Crypto-shreds photo [id] (its key leaves the sealed index first) and returns the new index. */
    fun delete(key: SecretBytes, index: GalleryIndex, id: ByteArray): Outcome<GalleryIndex> = vault.whileEnabled {
        val entry = index.find(id) ?: return@whileEnabled Outcome.Success(index)
        val next = GalleryIndex(index.entries.filterNot { it === entry })
        val saved = saveIndex(key, next)
        if (saved is Outcome.Failure) return@whileEnabled saved
        entry.wipe()
        if (scrub(fileOf(id))) Outcome.Success(next) else failure(ErrorCode.STORAGE_IO)
    }

    /** Changes photo [id]'s state; the index is rewritten whole. */
    fun setState(key: SecretBytes, index: GalleryIndex, id: ByteArray, state: GalleryState): Outcome<GalleryIndex> =
        vault.whileEnabled {
            val entry = index.find(id) ?: return@whileEnabled failure(ErrorCode.STORAGE_NOT_FOUND)
            val next = GalleryIndex(index.entries.map { if (it === entry) it.with(state) else it })
            when (val saved = saveIndex(key, next)) {
                is Outcome.Failure -> saved
                is Outcome.Success -> Outcome.Success(next)
            }
        }

    private fun readIndex(key: SecretBytes): Outcome<GalleryIndex> {
        if (indexFile.length() > MAX_INDEX_FILE) return failure(ErrorCode.STORAGE_CORRUPT)
        val bytes = when (val read = catching<IOException, ByteArray>(ErrorCode.STORAGE_IO) { indexFile.readBytes() }) {
            is Outcome.Failure -> return read
            is Outcome.Success -> read.value
        }
        if (bytes.isEmpty() || bytes[0] != FORMAT) return failure(ErrorCode.STORAGE_CORRUPT)
        return when (val opened = XChaCha20Poly1305.open(key, bytes.copyOfRange(1, bytes.size), INDEX_DATA)) {
            is Outcome.Failure -> opened
            is Outcome.Success -> {
                val index = GalleryIndexCodec.decode(opened.value)
                opened.value.fill(0)
                index?.let { Outcome.Success(it) } ?: failure(ErrorCode.STORAGE_CORRUPT)
            }
        }
    }

    private fun saveIndex(key: SecretBytes, index: GalleryIndex): Outcome<Unit> {
        val plain = GalleryIndexCodec.encode(index)
        val sealed = try {
            XChaCha20Poly1305.seal(key, plain, INDEX_DATA, random)
        } finally {
            plain.fill(0)
        }
        return when (sealed) {
            is Outcome.Failure -> sealed
            is Outcome.Success -> write(indexFile, byteArrayOf(FORMAT) + sealed.value)
        }
    }

    /** Removes every file of the area that is not the index or a photo the index names. O(files + n). */
    private fun sweep(index: GalleryIndex) {
        val named = index.entries.map { fileName(it.id) }.toSet() + INDEX_FILE
        directory.listFiles()?.filter { it.name !in named }?.forEach(::scrub)
    }

    /** A sealed temporary file renamed over [target]: a reader sees the old or the new bytes, never half. */
    private fun write(target: File, bytes: ByteArray): Outcome<Unit> {
        val temp = File(directory, TEMP_FILE)
        val written = catching<IOException, Unit>(ErrorCode.STORAGE_IO) {
            temp.outputStream().use { out ->
                out.write(bytes)
                out.fd.sync()
            }
        }
        if (written is Outcome.Failure) {
            temp.delete()
            return written
        }
        return if (temp.renameTo(target)) Outcome.Unit else failure(ErrorCode.STORAGE_IO).also { temp.delete() }
    }

    private fun fileOf(id: ByteArray): File = File(directory, fileName(id))

    private fun fileName(id: ByteArray): String = id.joinToString("", postfix = ITEM_SUFFIX) { HEX.format(it) }

    private fun itemData(id: ByteArray): ByteArray = DomainLabel.IntimacyStore.associatedData(ITEM_CONTEXT + id)

    companion object {
        /** The area's directory under the tier's own (files/intimacy/gallery: never shared storage or a cache). */
        const val DIRECTORY = "gallery"
        private const val INDEX_FILE = "index.bin"
        private const val TEMP_FILE = "gallery.tmp"
        private const val ITEM_SUFFIX = ".bin"
        private const val HEX = "%02x"
        private const val FORMAT: Byte = 1
        private const val MAX_INDEX_FILE = GalleryIndexCodec.MAX_SIZE + 64L
        private const val MAX_ITEM_FILE = GalleryWire.MAX_PHOTO_BYTES + 64L
        private val ITEM_CONTEXT = "gallery-item".toByteArray(Charsets.US_ASCII)
        private val INDEX_DATA = DomainLabel.IntimacyStore.associatedData(
            "gallery-index".toByteArray(Charsets.US_ASCII)
        )

        /** Overwrites [file] with zeros (best effort on flash; its key is gone already) and deletes it. */
        fun scrub(file: File): Boolean {
            if (!file.exists()) return true
            try {
                val length = file.length().coerceAtMost(MAX_ITEM_FILE).toInt()
                file.outputStream().use { it.write(ByteArray(length)) }
            } catch (_: IOException) {
                // The delete below still runs; without its key the bytes are unreadable either way.
            }
            return file.delete() || !file.exists()
        }
    }
}
