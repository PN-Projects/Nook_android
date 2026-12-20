package nook.core.storage.vault

import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.ClosedChannelException
import java.nio.channels.SeekableByteChannel

/** A vault stream or channel used after the app locked; [AttachmentVault.readError] maps it to STORAGE_LOCKED. */
class VaultLockedException : IOException("storage locked")

/**
 * Open decrypting handles of one unlocked session (SECURITY_AND_THREAT_MODEL.md section 4.5: a locked app has no
 * usable keys in memory). Lock revokes every handle: the underlying Tink stream, which holds its own copy of the
 * per-file key, is closed and dropped so it becomes unreachable. Tink's internal key copy cannot be zeroed from
 * outside; it is released to the garbage collector (residual risk, ADR-036).
 *
 * Bounded at [capacity] simultaneous handles (a player and a few viewers need far fewer). Thread-safe.
 */
internal class HandleRegistry(private val capacity: Int) {
    private val open = LinkedHashSet<Revocable>()
    private var revoked = false

    enum class Registration { Registered, Revoked, Full }

    /** Anything but [Registration.Registered] means the caller must close what it opened. */
    @Synchronized
    fun register(handle: Revocable): Registration = when {
        revoked -> Registration.Revoked
        open.size >= capacity -> Registration.Full
        else -> {
            open += handle
            Registration.Registered
        }
    }

    @Synchronized
    fun unregister(handle: Revocable) {
        open -= handle
    }

    /** Revokes every handle and refuses new ones. O(open handles). */
    fun revokeAll() {
        val handles = synchronized(this) {
            revoked = true
            open.toList().also { open.clear() }
        }
        handles.forEach(Revocable::revoke)
    }

    @get:Synchronized
    val size: Int get() = open.size
}

internal interface Revocable {
    fun revoke()
}

internal class RevocableInputStream(
    private var inner: InputStream?,
    private val registry: HandleRegistry,
) : InputStream(), Revocable {

    private fun current(): InputStream = synchronized(this) { inner } ?: throw VaultLockedException()

    override fun read(): Int = current().read()

    override fun read(b: ByteArray, off: Int, len: Int): Int = current().read(b, off, len)

    override fun skip(n: Long): Long = current().skip(n)

    override fun available(): Int = current().available()

    override fun close() {
        registry.unregister(this)
        detach()?.close()
    }

    override fun revoke() {
        try {
            detach()?.close()
        } catch (_: IOException) {
            // Revocation must complete; the reference is already dropped.
        }
    }

    private fun detach(): InputStream? = synchronized(this) { inner.also { inner = null } }
}

internal class RevocableChannel(
    private var inner: SeekableByteChannel?,
    private val registry: HandleRegistry,
) : SeekableByteChannel, Revocable {

    private fun current(): SeekableByteChannel = synchronized(this) { inner } ?: throw VaultLockedException()

    override fun read(dst: ByteBuffer): Int = current().read(dst)

    override fun write(src: ByteBuffer): Int = throw ClosedChannelException()

    override fun position(): Long = current().position()

    override fun position(newPosition: Long): SeekableByteChannel = apply { current().position(newPosition) }

    override fun size(): Long = current().size()

    override fun truncate(size: Long): SeekableByteChannel = throw ClosedChannelException()

    override fun isOpen(): Boolean = synchronized(this) { inner?.isOpen == true }

    override fun close() {
        registry.unregister(this)
        detach()?.close()
    }

    override fun revoke() {
        try {
            detach()?.close()
        } catch (_: IOException) {
            // Revocation must complete; the reference is already dropped.
        }
    }

    private fun detach(): SeekableByteChannel? = synchronized(this) { inner.also { inner = null } }
}
