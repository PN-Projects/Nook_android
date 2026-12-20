package nook.core.storage.keys

import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.keystore.KeyWrapper
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * A Keystore-wrapped key blob on disk (in the app's no-backup directory). Writes are atomic (temporary file, fsync,
 * atomic rename), so a crash never leaves a half-written key; reads are bounded by [MAX_BLOB_SIZE].
 */
class WrappedKeyFile(private val file: File) {

    /** Identity for in-process locking: two instances naming the same file share one lock. */
    internal val lockKey: String get() = file.absoluteFile.normalize().path

    val exists: Boolean get() = file.isFile

    /** The blob, or null when no key has been created yet. */
    fun read(): Outcome<ByteArray?> {
        if (!file.exists()) return Outcome.Success(null)
        return try {
            if (file.length() !in 1..MAX_BLOB_SIZE) return failure(ErrorCode.STORAGE_CORRUPT)
            Outcome.Success(file.readBytes())
        } catch (io: IOException) {
            failure(ErrorCode.STORAGE_IO, cause = io)
        }
    }

    fun write(blob: ByteArray): Outcome<Unit> {
        require(blob.size in 1..MAX_BLOB_SIZE) { "Invariant: wrapped key blob size" }
        val temp = File(file.parentFile, file.name + TEMP_SUFFIX)
        return try {
            file.parentFile?.mkdirs()
            FileOutputStream(temp).use { out ->
                out.write(blob)
                out.fd.sync()
            }
            moveAtomically(temp, file)
            Outcome.Unit
        } catch (io: IOException) {
            temp.delete()
            failure(ErrorCode.STORAGE_IO, cause = io)
        }
    }

    fun delete(): Boolean = !file.exists() || file.delete()

    companion object {
        const val MAX_BLOB_SIZE = 4096L
        private const val TEMP_SUFFIX = ".tmp"

        internal fun moveAtomically(from: File, to: File) {
            try {
                Files.move(
                    from.toPath(),
                    to.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING
                )
            } catch (_: AtomicMoveNotSupportedException) {
                // Same directory on app-private storage always supports atomic rename; this is a defensive fallback.
                Files.move(from.toPath(), to.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        }
    }
}

/**
 * Creates or opens a random 256-bit key protected by [wrapper] (database key, vault key). Fails closed and never
 * silently regenerates, because a new key would orphan every byte encrypted under the old one:
 * - a blob that exists but cannot be unwrapped returns its error;
 * - a missing blob is created only when the caller says nothing can have been encrypted under it yet
 *   (`allowCreate`); otherwise it is STORAGE_CORRUPT (someone deleted it, or storage is damaged).
 */
class StorageKey(
    private val file: WrappedKeyFile,
    private val wrapper: KeyWrapper,
    private val label: DomainLabel,
    private val random: SecureRandomSource,
) {
    /**
     * Serialized per key file across all instances in the process, so two first-time callers can never each create
     * a key and have the second overwrite the first (which would orphan everything encrypted under it).
     */
    fun getOrCreate(allowCreate: Boolean = true): Outcome<SecretBytes> =
        synchronized(lockFor(file.lockKey)) { getOrCreateLocked(allowCreate) }

    private fun getOrCreateLocked(allowCreate: Boolean): Outcome<SecretBytes> {
        val blob = when (val read = file.read()) {
            is Outcome.Failure -> return read
            is Outcome.Success -> read.value
        }
        if (blob != null) return wrapper.unwrap(blob, label.associatedData())
        if (!allowCreate) return failure(ErrorCode.STORAGE_CORRUPT)
        val key = SecretBytes.random(KEY_SIZE, random)
        val wrapped = when (val result = wrapper.wrap(key, label.associatedData())) {
            is Outcome.Failure -> {
                key.close()
                return result
            }
            is Outcome.Success -> result.value
        }
        return when (val written = file.write(wrapped)) {
            is Outcome.Failure -> {
                key.close()
                written
            }
            is Outcome.Success -> Outcome.Success(key)
        }
    }

    /** Destroys the wrapping key first, then the blob (crypto-shredding order). */
    fun destroy(): Outcome<Unit> = synchronized(lockFor(file.lockKey)) {
        val destroyed = wrapper.destroy()
        val deleted = file.delete()
        when {
            destroyed is Outcome.Failure -> destroyed
            !deleted -> failure(ErrorCode.STORAGE_IO)
            else -> Outcome.Unit
        }
    }

    companion object {
        const val KEY_SIZE = 32
        private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()

        private fun lockFor(key: String): Any = locks.computeIfAbsent(key) { Any() }
    }
}
