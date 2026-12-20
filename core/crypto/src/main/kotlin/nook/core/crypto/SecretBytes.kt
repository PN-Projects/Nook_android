package nook.core.crypto

import nook.core.common.platform.SecureRandomSource
import java.io.Closeable

/**
 * Owner of secret key material (secure-crypto-storage skill, "Rules").
 *
 * - The bytes are reachable only inside [read]; they never appear in [toString] and the class is not serializable.
 * - [close] zeroes the array. Using a closed instance is a programming error and throws [IllegalStateException].
 * - Equality is identity; compare contents with [contentEquals], which runs in constant time for equal lengths.
 *
 * Zeroing is best effort on the JVM: copies made by libraries (for example a cipher's key schedule) are outside our
 * control, which is why keys are also kept short-lived and dropped on lock.
 *
 * Not thread-safe with respect to [close]; an owner closes it once it is no longer shared.
 */
class SecretBytes private constructor(private val bytes: ByteArray) : Closeable {
    @Volatile
    private var closed = false

    val size: Int get() = bytes.size

    val isClosed: Boolean get() = closed

    /** Gives [block] the live array. [block] must not retain or leak it. */
    fun <T> read(block: (ByteArray) -> T): T {
        check(!closed) { "Invariant: secret used after close" }
        return block(bytes)
    }

    /** Independent copy with its own lifetime. */
    fun copy(): SecretBytes = read { copyOf(it) }

    fun contentEquals(other: SecretBytes): Boolean = read { mine ->
        other.read { theirs -> ConstantTime.equals(mine, theirs) }
    }

    override fun close() {
        bytes.fill(0)
        closed = true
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
