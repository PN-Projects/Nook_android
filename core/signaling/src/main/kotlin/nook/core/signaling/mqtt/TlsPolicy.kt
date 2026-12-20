package nook.core.signaling.mqtt

import java.security.GeneralSecurityException
import javax.net.ssl.SSLContext

/**
 * TLS versions and cipher suites for broker connections (ADR-041), intersected with what the platform's default
 * TLS provider supports, because passing an unsupported entry to the engine fails the handshake (Android 8 and 9
 * have no TLS 1.3).
 *
 * Only forward-secret AEAD suites: the TLS 1.3 suites, and ECDHE with AES-GCM or ChaCha20-Poly1305 for TLS 1.2, as
 * recommended by NIST SP 800-52 Rev. 2 and the Mozilla "intermediate" server-side TLS profile. RSA key exchange and
 * CBC suites are never offered. If nothing acceptable is supported, [current] is null and connecting fails closed.
 */
internal object TlsPolicy {
    class Selection(val protocols: List<String>, val cipherSuites: List<String>)

    private val PROTOCOLS = listOf("TLSv1.3", "TLSv1.2")
    private val CIPHER_SUITES = listOf(
        "TLS_AES_128_GCM_SHA256",
        "TLS_AES_256_GCM_SHA384",
        "TLS_CHACHA20_POLY1305_SHA256",
        "TLS_ECDHE_ECDSA_WITH_AES_128_GCM_SHA256",
        "TLS_ECDHE_RSA_WITH_AES_128_GCM_SHA256",
        "TLS_ECDHE_ECDSA_WITH_AES_256_GCM_SHA384",
        "TLS_ECDHE_RSA_WITH_AES_256_GCM_SHA384",
        "TLS_ECDHE_ECDSA_WITH_CHACHA20_POLY1305_SHA256",
        "TLS_ECDHE_RSA_WITH_CHACHA20_POLY1305_SHA256",
    )

    private val selection: Selection? by lazy {
        try {
            val supported = SSLContext.getDefault().supportedSSLParameters
            select(supported.protocols.toSet(), supported.cipherSuites.toSet())
        } catch (_: GeneralSecurityException) {
            null
        }
    }

    fun current(): Selection? = selection

    /** Our preference order, restricted to [supportedProtocols] and [supportedSuites]; null when either is empty. */
    fun select(supportedProtocols: Set<String>, supportedSuites: Set<String>): Selection? {
        val protocols = PROTOCOLS.filter { it in supportedProtocols }
        val suites = CIPHER_SUITES.filter { it in supportedSuites }
        return if (protocols.isEmpty() || suites.isEmpty()) null else Selection(protocols, suites)
    }
}
