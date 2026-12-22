package nook.core.rtc.webrtc

/**
 * Turns the native frame cryptors' state callbacks into the two facts the session acts on (ADR-062): this phone's
 * frames could not be encrypted ([onFailure], once), and whether the partner's frames are currently passing
 * authenticated decryption ([onPartnerFrames], on every change). Pure Kotlin so it is tested on the JVM.
 *
 * The library calls an observer when a cryptor's state *changes*, not once per frame (security and protocol review
 * of M4Q), so nothing here counts frames: the session puts a deadline on "not authentic" instead.
 *
 * - Each cryptor reports into its own slot. The partner's frames count as authentic only when at least one receiving
 *   stream decrypts and none is failing, so a good audio stream can never mask a tampered video stream.
 * - Nothing is reported before [keyed]: until the session's keys are installed, the partner's frames are expected
 *   to fail (each phone starts under a random placeholder key).
 * - "Internal error" states are not treated as authentication results: the library also uses them for benign
 *   pipeline events. A stream that stops decrypting for any reason is caught by the session's deadline.
 *
 * Thread-safe: callbacks arrive on WebRTC threads. The lock guards O(1) state only; callbacks run outside it, so no
 * native call ever waits on it. O([MAX_STREAMS]) per callback.
 */
internal class FrameProtectionMonitor(
    private val onFailure: () -> Unit,
    private val onPartnerFrames: (authentic: Boolean) -> Unit,
) {
    enum class Direction { Sending, Receiving }

    enum class Signal { Ok, AuthenticationFailed, MissingKey, EncryptionFailed, Other }

    private val lock = Any()
    private val receiving = arrayOfNulls<Boolean>(MAX_STREAMS)
    private var keyed = false
    private var closed = false
    private var failed = false
    private var reported: Boolean? = null

    /** The session's frame keys are installed: from now on every state counts. */
    fun keyed() = synchronized(lock) {
        keyed = true
        receiving.fill(null) // Placeholder-key failures from before do not count.
    }

    /** No callback is delivered after this returns. Idempotent. */
    fun close() = synchronized(lock) { closed = true }

    /** [stream] is the cryptor's slot, 0 until [MAX_STREAMS]; anything else is ignored. */
    fun observe(stream: Int, direction: Direction, signal: Signal) {
        if (stream !in 0 until MAX_STREAMS) return
        val failure: Boolean
        val partner: Boolean?
        synchronized(lock) {
            if (closed || !keyed) return
            failure = direction == Direction.Sending && signal == Signal.EncryptionFailed && !failed
            if (failure) failed = true
            partner = if (direction == Direction.Receiving) receivingChange(stream, signal) else null
        }
        if (failure) onFailure()
        partner?.let(onPartnerFrames)
    }

    /** The new aggregate, or null when it did not change. Called under [lock]. */
    private fun receivingChange(stream: Int, signal: Signal): Boolean? {
        receiving[stream] = when (signal) {
            Signal.Ok -> true
            Signal.AuthenticationFailed, Signal.MissingKey -> false
            Signal.EncryptionFailed, Signal.Other -> return null
        }
        val authentic = receiving.any { it == true } && receiving.none { it == false }
        if (authentic == reported) return null
        reported = authentic
        return authentic
    }

    companion object {
        /** At most this many cryptors per call; the same bound as [MediaFrameProtection]. */
        const val MAX_STREAMS = 8
    }
}
