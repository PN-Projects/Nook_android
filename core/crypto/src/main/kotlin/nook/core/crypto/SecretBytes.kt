package nook.core.crypto

import nook.core.common.platform.SecureRandomSource
import java.io.Closeable
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Owner of secret key material (secure-crypto-storage skill, "Rules").
 *
 * - The bytes are reachable only inside [read] or [readIfOpen]; they never appear in [toString] and the class is not
 *   serializable.
 * - Thread-safe: [read] holds a shared lock for the duration of its block and [close] takes the exclusive lock, marks
 *   the secret closed and only then zeroes it. A reader therefore sees either the real key or a refusal, never a
 *   partially or fully zeroed key (closing a key during auto-lock cannot make another thread encrypt under zeros).
 * - Equality is identity; compare contents with [contentEquals], which runs in constant time for equal lengths.
 *
 * Zeroing is best effort on the JVM: copies made by libraries (for example a cipher's key schedule) are outside our
 * control, which is why keys are also kept short-lived and dropped on lock. Blocks passed to [read] must be short:
 * [close] waits for them.
 */
class SecretBytes private constructor(private val bytes: ByteArray) : Closeable {
    private val lock = ReentrantReadWriteLock()

    @Volatile
    private var closed = false

    val size: Int get() = bytes.size

    val isClosed: Boolean get() = closed

    /** Gives [block] the live array. Using a closed secret is a programming error ([IllegalStateException]). */
    fun <T> read(block: (ByteArray) -> T): T = lock.read {
        check(!closed) { "Invariant: secret used after close" }
        block(bytes)
    }

    /** Like [read], but returns null when the secret was closed (for example by app lock) instead of throwing. */
    fun <T : Any> readIfOpen(block: (ByteArray) -> T?): T? = lock.read { if (closed) null else block(bytes) }

    /** Independent copy with its own lifetime. */
    fun copy(): SecretBytes = read { copyOf(it) }

    /**
     * Constant-time comparison. Never holds both locks at once (two readers nesting locks in opposite order can
     * deadlock once writers queue), so one side is compared through a copy that is zeroed straight after.
     */
    fun contentEquals(other: SecretBytes): Boolean {
        if (other === this) return !closed
        val mine = read { it.copyOf() }
        return try {
            other.read { theirs -> ConstantTime.equals(mine, theirs) }
        } finally {
            mine.fill(0)
        }
    }

    override fun close() = lock.write {
        closed = true
        bytes.fill(0)
    }

    override fun toString(): String = "SecretBytes(size=$size, redacted)"

    companion object {
        /** Takes ownership of [bytes] without copying; the caller must not use the array afterwards. */
        fun adopt(bytes: ByteArray): SecretBytes = SecretBytes(bytes)

        /** Copies [bytes]; the caller remains responsible for zeroing its own array. */
        fun copyOf(bytes: ByteArray): SecretBytes = SecretBytes(bytes.copyOf())

        fun random(size: Int, random: SecureRandomSource): SecretBytes {
            require(size > 0) { "Invariant: secret size must be positive" }
            return SecretBytes(random.nextBytes(size))
        }
    }
}

/** Comparisons whose running time does not depend on where the inputs differ. */
object ConstantTime {
    /** Constant time in the content for equal lengths; length itself is not secret in any Nook use. */
    fun equals(a: ByteArray, b: ByteArray): Boolean {
        if (a.size != b.size) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].toInt() xor b[i].toInt())
        return diff == 0
    }

    /** True when every byte is zero, without an early exit. */
    fun isAllZero(a: ByteArray): Boolean {
        var acc = 0
        for (byte in a) acc = acc or byte.toInt()
        return acc == 0
    }
}
