package nook.core.rtc.webrtc

import nook.core.common.platform.JvmSecureRandomSource
import nook.core.rtc.session.MediaKeys
import org.webrtc.FrameCryptor
import org.webrtc.FrameCryptorAlgorithm
import org.webrtc.FrameCryptorFactory
import org.webrtc.FrameCryptorKeyProvider
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender

/**
 * End-to-end encryption of every audio and video frame (ADR-062), on top of WebRTC's own DTLS-SRTP. The frame keys
 * come from Nook's hybrid post-quantum session handshake, one per direction and fresh for every call, so recording
 * a call and later breaking DTLS's classical key exchange still yields no audio or video.
 *
 * It uses libwebrtc's FrameCryptor (AES-GCM, per-frame IV and tag) as shipped in stream-webrtc-android 1.3.10. That
 * build has known weaknesses, each handled here (ADR-062 lists them with their sources):
 * - A disabled cryptor passes frames through in the clear. Every cryptor is enabled the moment it is created and is
 *   never disabled again: on hang-up the peer connection is disposed first, while every cryptor is still enabled.
 * - Whether an enabled cryptor without a key drops frames is not relied on: the key provider starts with random
 *   placeholder keys that exist only on this phone, so a frame sent before the session's keys are installed is
 *   encrypted under a key nobody has, and the partner's frames fail until then.
 * - Frames ending in "magic bytes" skip decryption; the magic bytes are empty, which turns that path off.
 * - Key ratcheting on failure is off (window 0), so a peer cannot make the receiver run key derivations.
 * - The library logs keys at INFO level; Nook keeps native logging off (ADR-061 item 5, enforced by a forbidden-API
 *   rule).
 * - State callbacks fire on changes, not per frame: [FrameProtectionMonitor] reports changes and the session puts a
 *   deadline on unauthenticated partner media.
 * - The library turns each 32-byte key into an AES-128 key with PBKDF2-SHA256; AES-128 is a NIST post-quantum
 *   security category 1 cipher (Grover's algorithm does not make it practical to break).
 *
 * Bounded: at most [FrameProtectionMonitor.MAX_STREAMS] cryptors per call (an audio and a video transceiver, each
 * with a sender and a receiver, plus headroom). Thread-safe: receivers are protected from WebRTC's signaling thread,
 * everything else from the session's serial dispatcher. The lock guards only Kotlin state; no native call is made
 * while holding it, so it can never deadlock against a WebRTC thread.
 */
internal class MediaFrameProtection private constructor(
    private val factory: PeerConnectionFactory,
    private val keyProvider: FrameCryptorKeyProvider,
    private val monitor: FrameProtectionMonitor,
) {
    private val lock = Any()
    private val cryptors = ArrayList<FrameCryptor>(FrameProtectionMonitor.MAX_STREAMS)
    private val claimed = HashSet<String>()
    private var slots = 0
    private var keyed = false
    private var closed = false

    /** Encrypts everything [sender] sends from now on; false (the call fails) if the cryptor cannot be made. */
    fun protect(sender: RtpSender): Boolean = attach("s:" + sender.id(), FrameProtectionMonitor.Direction.Sending) {
        FrameCryptorFactory.createFrameCryptorForRtpSender(factory, sender, LOCAL, ALGORITHM, keyProvider)
    }

    /** Decrypts everything [receiver] receives; frames that fail authentication are dropped, never played. */
    fun protect(receiver: RtpReceiver): Boolean =
        attach("r:" + receiver.id(), FrameProtectionMonitor.Direction.Receiving) {
            FrameCryptorFactory.createFrameCryptorForRtpReceiver(factory, receiver, REMOTE, ALGORITHM, keyProvider)
        }

    /** Claims a slot under the lock, creates the native cryptor outside it, then commits or releases the slot. */
    private fun attach(id: String, direction: FrameProtectionMonitor.Direction, create: () -> FrameCryptor?): Boolean {
        val slot = synchronized(lock) {
            when {
                closed -> return false
                id in claimed -> return true
                slots >= FrameProtectionMonitor.MAX_STREAMS -> return false
                else -> slots++.also { claimed += id }
            }
        }
        val cryptor = runCatching {
            create()?.also { cryptor ->
                // Enabled before any frame can pass: a disabled cryptor would forward frames in the clear.
                cryptor.setEnabled(true)
                cryptor.setObserver { _, state -> monitor.observe(slot, direction, signalOf(state)) }
            }
        }.getOrNull()
        val enabled = cryptor != null && runCatching { cryptor.isEnabled }.getOrDefault(false)
        val kept = synchronized(lock) {
            (enabled && !closed).also { ok -> if (ok) cryptors += cryptor!! else claimed -= id }
        }
        // A cryptor that could not be enabled (or arrived after close) is released; it stays attached and enabled,
        // so it never passes clear frames, and the call fails on this false.
        if (!kept) cryptor?.let { runCatching { it.dispose() } }
        return kept
    }

    /**
     * Installs this session's frame keys over the placeholders: [MediaKeys.sending] for this phone's frames,
     * [MediaKeys.receiving] for the partner's. The bytes are copied for the native call and the copies zeroed; the
     * caller closes [keys]. Called once, from the session's dispatcher. O(1) plus the library's PBKDF2, twice (on
     * the order of tens of milliseconds, once per call).
     */
    fun install(keys: MediaKeys): Boolean {
        synchronized(lock) {
            if (closed || keyed) return false
            keyed = true // Claimed: a second install is refused even if this one fails.
        }
        val sent = keys.sending.readIfOpen { key -> setKey(keyProvider, LOCAL, key) } ?: false
        if (!sent) return false
        // Keyed before the receive key goes in (protocol re-review): the partner's first authentic frame flips the
        // receiver to OK exactly once, and that callback must not arrive at a monitor that still ignores it.
        monitor.keyed()
        return keys.receiving.readIfOpen { key -> setKey(keyProvider, REMOTE, key) } ?: false
    }

    /**
     * Disposes every cryptor, then the key provider (which holds the keys). Call only after the peer connection is
     * disposed, so no frame passes in between: cryptors are never disabled. Idempotent.
     */
    fun close() {
        val toDispose = synchronized(lock) {
            if (closed) return
            closed = true
            ArrayList(cryptors).also { cryptors.clear() }
        }
        monitor.close()
        toDispose.forEach { cryptor -> runCatching { cryptor.dispose() } }
        runCatching { keyProvider.dispose() }
    }

    companion object {
        private const val LOCAL = "local"
        private const val REMOTE = "remote"
        private const val KEY_INDEX = 0
        private const val KEY_SIZE = 32
        private val ALGORITHM = FrameCryptorAlgorithm.AES_GCM

        /** A fixed, public PBKDF2 salt for the library's key derivation; the keys themselves are random per call. */
        private val SALT = "nook/v2/media-frame".toByteArray(Charsets.UTF_8)

        /**
         * Null if the native key provider cannot be created or seeded: the call then fails rather than run
         * unprotected. [onFailure] fires once if this phone's frames cannot be encrypted; [onPartnerFrames] on every
         * change in whether the partner's frames pass authenticated decryption.
         */
        fun create(
            factory: PeerConnectionFactory,
            onFailure: () -> Unit,
            onPartnerFrames: (authentic: Boolean) -> Unit,
        ): MediaFrameProtection? {
            val provider = runCatching {
                FrameCryptorFactory.createFrameCryptorKeyProvider(
                    false, // Per-direction keys, never one key shared by both phones (unique IVs per key).
                    SALT,
                    0, // No key ratchet: a failing frame is dropped, not retried under derived keys.
                    ByteArray(0), // No unencrypted "magic bytes" frames: that pass-through is off.
                    -1, // Failures never invalidate the key; the session's deadline handles failing media.
                    1, // One key per participant.
                    true, // Discard before a key is set (unreliable in 1.3.10; the placeholder keys are the guard).
                )
            }.getOrNull() ?: return null
            val random = JvmSecureRandomSource()
            // Placeholders: random keys only this phone ever holds, replaced by the session's keys in install().
            val seeded = listOf(LOCAL, REMOTE).all { participant ->
                val placeholder = random.nextBytes(KEY_SIZE)
                try {
                    setKey(provider, participant, placeholder)
                } finally {
                    placeholder.fill(0)
                }
            }
            if (!seeded) {
                runCatching { provider.dispose() }
                return null
            }
            return MediaFrameProtection(factory, provider, FrameProtectionMonitor(onFailure, onPartnerFrames))
        }

        private fun setKey(provider: FrameCryptorKeyProvider, participant: String, key: ByteArray): Boolean {
            val copy = key.copyOf()
            return try {
                runCatching { provider.setKey(participant, KEY_INDEX, copy) }.getOrDefault(false)
            } finally {
                copy.fill(0)
            }
        }

        private fun signalOf(state: FrameCryptor.FrameCryptionState?): FrameProtectionMonitor.Signal = when (state) {
            FrameCryptor.FrameCryptionState.OK -> FrameProtectionMonitor.Signal.Ok
            FrameCryptor.FrameCryptionState.DECRYPTIONFAILED -> FrameProtectionMonitor.Signal.AuthenticationFailed
            FrameCryptor.FrameCryptionState.MISSINGKEY -> FrameProtectionMonitor.Signal.MissingKey
            FrameCryptor.FrameCryptionState.ENCRYPTIONFAILED -> FrameProtectionMonitor.Signal.EncryptionFailed
            else -> FrameProtectionMonitor.Signal.Other
        }
    }
}
