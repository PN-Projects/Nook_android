package nook.feature.intimacy.store

import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.catching
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.keystore.KeyWrapper
import nook.core.crypto.primitive.X25519
import nook.core.crypto.primitive.XChaCha20Poly1305
import nook.feature.intimacy.gallery.GalleryStore
import java.io.Closeable
import java.io.File
import java.io.IOException

/**
 * The Intimacy key tier and store (INTIMACY_MODE.md section 4, ADR-109 items 1 and 2).
 *
 * - The Intimacy key is 32 random bytes made only when the mode is turned on. Its only copy at rest is [KEY_FILE],
 *   wrapped by core:crypto's [KeyWrapper] under its own Keystore key, which needs a fresh device credential or strong
 *   biometric before every use (a short validity window, ADR-036 policy). It is separate from the database and vault
 *   keys: neither can open it, and it opens neither.
 * - Everything the mode keeps on this phone is one [LocalRecord], sealed under the Intimacy key with
 *   XChaCha20-Poly1305 in [STORE_FILE] (associated data `L("nook/v1/intimacy/store")`). It is written whole and
 *   atomically (a sealed temporary file renamed over the old one); no plaintext ever reaches the disk.
 * - [shred] destroys the wrapping Keystore key first (crypto-shredding: every blob it made is unreadable from that
 *   moment), then overwrites and deletes both files.
 *
 * Locked means unreadable: while no [OpenVault] exists the process holds no Intimacy key and the store is ciphertext.
 * [create], [open], [save] and [shred] hold one lock, so a shred never interleaves with a write: turning off shreds
 * without waiting for the space's other actions, and a save that comes after a shred is refused instead of writing a
 * new store. Blocking file I/O: call on an I/O dispatcher. Each call is O(record size), at most
 * [LocalRecordCodec.MAX_SIZE] bytes.
 */
internal class IntimacyVault(
    private val directory: File,
    private val wrapper: KeyWrapper,
    private val random: SecureRandomSource,
) {
    private val keyFile get() = File(directory, KEY_FILE)
    private val storeFile get() = File(directory, STORE_FILE)
    private val tempFile get() = File(directory, TEMP_FILE)
    private val lock = Any()

    /** Whether the mode is on on this phone (the wrapped key exists). One stat call. */
    fun isEnabled(): Boolean = keyFile.isFile

    /**
     * Turns the tier on: a new Intimacy key and a fresh record with a new X25519 private half. The caller must have
     * just passed a fresh credential prompt, or the wrap fails with CRYPTO_USER_AUTHENTICATION_REQUIRED and nothing is
     * written. STORAGE_CONSTRAINT_VIOLATION when it is on already.
     */
    fun create(): Outcome<OpenVault> = synchronized(lock) { createLocked() }

    private fun createLocked(): Outcome<OpenVault> {
        if (isEnabled()) return failure(ErrorCode.STORAGE_CONSTRAINT_VIOLATION)
        val key = SecretBytes.random(XChaCha20Poly1305.KEY_SIZE, random)
        val wrapped = wrapper.wrap(key, DomainLabel.WrapIntimacyKey.associatedData())
        if (wrapped is Outcome.Failure) {
            key.close()
            return wrapped
        }
        val agreement = when (val pair = X25519.generate(random)) {
            is Outcome.Failure -> {
                key.close()
                return pair
            }
            is Outcome.Success -> pair.value
        }
        val privateCopy = agreement.privateKey.read { it.copyOf() }
        agreement.close()
        val vault = OpenVault(key, LocalRecord.fresh(privateCopy))
        val written = ensureDirectory()
            .let { if (it is Outcome.Failure) it else saveLocked(vault, vault.record) }
            .let { if (it is Outcome.Failure) it else writeAtomically(keyFile, (wrapped as Outcome.Success).value) }
        if (written is Outcome.Failure) {
            vault.close()
            shredLocked()
            return written
        }
        return Outcome.Success(vault)
    }

    /**
     * Unwraps the key (needs a fresh credential) and opens the record. CRYPTO_AUTHENTICATION_FAILED or STORAGE_CORRUPT
     * when the store was tampered with; STORAGE_NOT_FOUND when the mode is off.
     */
    fun open(): Outcome<OpenVault> = synchronized(lock) { openLocked() }

    private fun openLocked(): Outcome<OpenVault> {
        if (!isEnabled()) return failure(ErrorCode.STORAGE_NOT_FOUND)
        val blob = when (val read = read(keyFile)) {
            is Outcome.Failure -> return read
            is Outcome.Success -> read.value
        }
        val key = when (val unwrapped = wrapper.unwrap(blob, DomainLabel.WrapIntimacyKey.associatedData())) {
            is Outcome.Failure -> return unwrapped
            is Outcome.Success -> unwrapped.value
        }
        val record = readRecord(key)
        return when (record) {
            is Outcome.Failure -> {
                key.close()
                record
            }
            is Outcome.Success -> Outcome.Success(OpenVault(key, record.value))
        }
    }

    /**
     * Runs [block] under the tier's lock while the tier exists (STORAGE_NOT_FOUND once shredded), so a gallery write
     * (ADR-121 item 2) never interleaves with a shred and none lands after it.
     */
    fun <T> whileEnabled(block: () -> Outcome<T>): Outcome<T> = synchronized(lock) {
        if (!isEnabled()) failure(ErrorCode.STORAGE_NOT_FOUND) else block()
    }

    /** Seals [record] under the open key and replaces the store atomically. STORAGE_NOT_FOUND once shredded. */
    fun save(vault: OpenVault, record: LocalRecord): Outcome<Unit> = synchronized(lock) {
        if (!isEnabled()) failure(ErrorCode.STORAGE_NOT_FOUND) else saveLocked(vault, record)
    }

    private fun saveLocked(vault: OpenVault, record: LocalRecord): Outcome<Unit> {
        val plain = LocalRecordCodec.encode(record)
        val sealed = try {
            XChaCha20Poly1305.seal(vault.key, plain, DomainLabel.IntimacyStore.associatedData(), random)
        } finally {
            plain.fill(0)
        }
        return when (sealed) {
            is Outcome.Failure -> sealed
            is Outcome.Success -> writeAtomically(storeFile, byteArrayOf(FORMAT) + sealed.value).also {
                if (it is Outcome.Success) vault.record = record
            }
        }
    }

    /**
     * Crypto-shreds the tier: the Keystore wrapping key is destroyed first, then both files are overwritten and
     * deleted. Every step runs even if one fails; the first failure's code is returned (STORAGE_IO or a Keystore code).
     */
    fun shred(): Outcome<Unit> = synchronized(lock) { shredLocked() }

    private fun shredLocked(): Outcome<Unit> {
        val destroyed = wrapper.destroy()
        var failed = (destroyed as? Outcome.Failure)?.error?.code
        for (file in listOf(keyFile, storeFile, tempFile)) {
            if (!scrub(file)) failed = failed ?: ErrorCode.STORAGE_IO
        }
        // The gallery's photos and index (ADR-121 item 2): unreadable already, now scrubbed and removed too.
        val gallery = galleryDirectory
        gallery.listFiles()?.forEach { if (!GalleryStore.scrub(it)) failed = failed ?: ErrorCode.STORAGE_IO }
        if (gallery.exists() && !gallery.delete()) failed = failed ?: ErrorCode.STORAGE_IO
        return if (failed == null) Outcome.Unit else failure(failed)
    }

    /** Files of the tier left on disk, the gallery's included (residue check after a shred). */
    fun residue(): Int =
        listOf(keyFile, storeFile, tempFile).count { it.exists() } + (galleryDirectory.listFiles()?.size ?: 0)

    /** The gallery's own area inside the tier's directory (ADR-121 item 2). */
    val galleryDirectory: File get() = File(directory, GalleryStore.DIRECTORY)

    private fun readRecord(key: SecretBytes): Outcome<LocalRecord> {
        val bytes = when (val read = read(storeFile)) {
            is Outcome.Failure -> return read
            is Outcome.Success -> read.value
        }
        if (bytes.isEmpty() || bytes[0] != FORMAT) return failure(ErrorCode.STORAGE_CORRUPT)
        val body = bytes.copyOfRange(1, bytes.size)
        return when (val opened = XChaCha20Poly1305.open(key, body, DomainLabel.IntimacyStore.associatedData())) {
            is Outcome.Failure -> opened
            is Outcome.Success -> {
                val record = LocalRecordCodec.decode(opened.value)
                opened.value.fill(0)
                record?.let { Outcome.Success(it) } ?: failure(ErrorCode.STORAGE_CORRUPT)
            }
        }
    }

    private fun read(file: File): Outcome<ByteArray> {
        if (!file.isFile) return failure(ErrorCode.STORAGE_NOT_FOUND)
        if (file.length() > MAX_FILE) return failure(ErrorCode.STORAGE_CORRUPT)
        return catching<IOException, ByteArray>(ErrorCode.STORAGE_IO) { file.readBytes() }
    }

    private fun ensureDirectory(): Outcome<Unit> =
        if (directory.isDirectory || directory.mkdirs()) Outcome.Unit else failure(ErrorCode.STORAGE_IO)

    private fun writeAtomically(target: File, bytes: ByteArray): Outcome<Unit> {
        if (bytes.size > MAX_FILE) return failure(ErrorCode.PLATFORM_RESOURCE_EXHAUSTED)
        val temp = tempFile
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
        return if (temp.renameTo(target)) {
            Outcome.Unit
        } else {
            temp.delete()
            failure(ErrorCode.STORAGE_IO)
        }
    }

    /** Overwrites [file] with zeros (best effort on flash) and deletes it. True when it is gone. */
    private fun scrub(file: File): Boolean {
        if (!file.exists()) return true
        try {
            val length = file.length().coerceAtMost(MAX_FILE.toLong()).toInt()
            file.outputStream().use { it.write(ByteArray(length)) }
        } catch (_: IOException) {
            // The delete below still runs; the key is already destroyed, so the bytes are unreadable either way.
        }
        return file.delete() || !file.exists()
    }

    companion object {
        /** The tier's directory under the app's private files (never shared storage, never backed up). */
        const val DIRECTORY = "intimacy"
        const val KEY_FILE = "key.bin"
        const val STORE_FILE = "store.bin"
        private const val TEMP_FILE = "store.tmp"
        private const val FORMAT: Byte = 1
        private const val MAX_FILE = LocalRecordCodec.MAX_SIZE + 256
    }
}

/** The tier while it is unlocked: the Intimacy key and the record it opened. [close] zeroes both. */
internal class OpenVault(val key: SecretBytes, record: LocalRecord) : Closeable {
    @Volatile
    var record: LocalRecord = record
        internal set

    override fun close() {
        key.close()
        record.wipe()
    }

    override fun toString(): String = "OpenVault(redacted)"
}
