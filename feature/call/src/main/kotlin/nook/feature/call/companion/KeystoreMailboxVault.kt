package nook.feature.call.companion

import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.keystore.KeyWrapper
import nook.core.ratchet.MailboxStateCodec
import nook.core.signaling.mailbox.MailboxVault
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * One mailbox key tier (ADR-067): a mailbox record, wrapped by its own Android Keystore key, in one file in the
 * no-backup directory. Two instances exist:
 *
 * - **Sending** (`WrappingPolicy(unlockedDeviceRequired = true)`): the sending direction, usable only while the phone
 *   is unlocked, which is when calls are placed. A thief of a locked phone cannot forge invitations with it.
 * - **Receiving** (no user authentication, no unlocked device): the receiving direction, kept only while "Ring when
 *   Nook is closed" is on, because the Companion Link opens invitations while the phone is locked. Someone who can use
 *   this key on an unlocked-at-least-once phone can read mailbox messages addressed to it until the next session; they
 *   still cannot send any, nor place or join a call, which needs the identity keys and the signed handshake.
 *
 * Neither holds an identity key, relationship secret, chat, history or vault key. Writes are atomic (temporary file,
 * fsync, atomic rename, else the write fails); reads are bounded. A record that can never open again (its key
 * destroyed, a file of an impossible size or that fails authentication) is deleted and reads as none. [wipe] deletes
 * the Keystore key first (crypto-shredding), then the file. The full phone wipe removes both with every other key.
 */
class KeystoreMailboxVault(
    private val file: File,
    private val wrapper: KeyWrapper,
    private val dispatchers: DispatcherProvider,
    /** What the wrapping binds the record to: a record of one kind never opens as another's. */
    private val associatedData: ByteArray = AD,
    /** The largest blob accepted, read or written. */
    private val maxBlob: Long = MAX_BLOB,
) : MailboxVault {
    override suspend fun load(): Outcome<SecretBytes?> = withContext(dispatchers.io) {
        if (!file.exists()) return@withContext Outcome.Success(null)
        val blob = try {
            if (file.length() !in 1..maxBlob) return@withContext none()
            file.readBytes()
        } catch (io: IOException) {
            return@withContext failure(ErrorCode.STORAGE_IO, cause = io)
        }
        when (val unwrapped = wrapper.unwrap(blob, associatedData)) {
            is Outcome.Success -> unwrapped
            // A record that can never open again (key destroyed, file damaged) is as good as none: the next session
            // reseeds. Anything else (the device is locked, the Keystore is busy) is temporary.
            is Outcome.Failure -> if (unwrapped.error.code in PERMANENT) none() else unwrapped
        }
    }

    override suspend fun save(record: SecretBytes): Outcome<Unit> = withContext(dispatchers.io) {
        val blob = when (val wrapped = wrapper.wrap(record, associatedData)) {
            is Outcome.Failure -> return@withContext wrapped
            is Outcome.Success -> wrapped.value
        }
        if (blob.size > maxBlob) return@withContext failure(ErrorCode.STORAGE_CORRUPT)
        val temp = File(file.parentFile, file.name + TEMP_SUFFIX)
        try {
            file.parentFile?.mkdirs()
            FileOutputStream(temp).use { out ->
                out.write(blob)
                out.fd.sync()
            }
            move(temp, file)
            Outcome.Unit
        } catch (io: IOException) {
            temp.delete()
            failure(ErrorCode.STORAGE_IO, cause = io)
        }
    }

    override suspend fun wipe(): Outcome<Unit> = withContext(dispatchers.io) {
        val destroyed = wrapper.destroy()
        val deleted = (!file.exists() || file.delete()) && File(file.parentFile, file.name + TEMP_SUFFIX).let {
            !it.exists() || it.delete()
        }
        when {
            destroyed is Outcome.Failure -> destroyed
            !deleted -> failure(ErrorCode.STORAGE_IO)
            else -> Outcome.Unit
        }
    }

    private fun none(): Outcome<SecretBytes?> {
        file.delete()
        return Outcome.Success(null)
    }

    /** Atomic or not at all: a torn record could reuse a one-time key after a crash (security review L3). */
    private fun move(from: File, to: File) {
        try {
            Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (unsupported: AtomicMoveNotSupportedException) {
            throw IOException("Atomic rename unsupported", unsupported)
        }
    }

    companion object {
        /** Room for the Keystore wrapping around a record. */
        const val WRAP_OVERHEAD = 64

        private val AD = DomainLabel.WrapMailbox.associatedData()
        private const val TEMP_SUFFIX = ".tmp"
        private val PERMANENT = setOf(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, ErrorCode.CRYPTO_KEY_UNAVAILABLE)

        /** The largest record (version and the largest state) plus the wrapping. */
        private const val MAX_BLOB = 1L + MailboxStateCodec.MAX_SIZE + WRAP_OVERHEAD
    }
}
