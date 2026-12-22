package nook.core.common.egress

import nook.core.common.error.ErrorCode
import nook.core.common.error.safeContext
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Runtime half of the network egress allowlist (SECURITY_AND_THREAT_MODEL.md section 7, FR-SEC-8).
 *
 * Every component that opens a connection by host name (MQTT brokers, STUN and TURN configuration, the optional
 * wake-up relay, the user-started map region download, the updater of official builds (ADR-057)) must call
 * [authorize] and connect using the returned [AuthorizedEndpoint] only, so the endpoint that was checked is the
 * endpoint that is contacted. The updater, whose platform client takes a URL, authorises each hop's host and port
 * immediately before opening it. Peer-to-peer
 * addresses learned through ICE are not host names and are governed by the verified session instead.
 *
 * [authorize] is total: any input yields a value or a typed error. Hosts must be ASCII (IDN names are expected in
 * their punycode form); anything else is denied, as are ports outside 1..65535.
 *
 * Thread-safe: the allowed set is an immutable snapshot replaced atomically.
 */
class EgressPolicy(initialAllowed: Set<EgressEndpoint> = emptySet()) {
    private val allowed = AtomicReference(initialAllowed.normalized())
    private val deniedCount = AtomicLong(0)

    /** Number of denied attempts since start; exposed for tests and the diagnostics screen. */
    val denied: Long get() = deniedCount.get()

    /** Replaces the allowed set, for example after the user edits brokers or TURN in Settings. */
    fun update(endpoints: Set<EgressEndpoint>) = allowed.set(endpoints.normalized())

    /** Atomic read-modify-write: two writers can never bring back an endpoint the other removed. */
    fun update(transform: (Set<EgressEndpoint>) -> Set<EgressEndpoint>) {
        allowed.updateAndGet { transform(it).normalized() }
    }

    /** Immutable snapshot. */
    fun allowedEndpoints(): Set<EgressEndpoint> = allowed.get()

    /** Succeeds only for a configured host and port with the configured purpose. O(host length) expected. */
    fun authorize(host: String, port: Int, purpose: EgressPurpose): Outcome<AuthorizedEndpoint> {
        val normalized = EgressEndpoint.normalizeHost(host)
        if (normalized == null || port !in EgressEndpoint.PORT_RANGE) return deny(purpose)
        val candidate = EgressEndpoint(normalized, port, purpose)
        return if (candidate in allowed.get()) Outcome.Success(AuthorizedEndpoint(candidate)) else deny(purpose)
    }

    private fun deny(purpose: EgressPurpose): Outcome<Nothing> {
        deniedCount.incrementAndGet()
        return failure(ErrorCode.NETWORK_EGRESS_DENIED, safeContext { enum("purpose", purpose) })
    }

    /** Entries whose host cannot be normalized are dropped: they could never be authorized anyway. */
    private fun Set<EgressEndpoint>.normalized(): Set<EgressEndpoint> = mapNotNullTo(HashSet()) { endpoint ->
        EgressEndpoint.normalizeHost(endpoint.host)?.let { endpoint.copy(host = it) }
    }.let { java.util.Collections.unmodifiableSet(it) }
}

/** Why a connection is made; an endpoint allowed for one purpose is not allowed for another. */
enum class EgressPurpose { Stun, Turn, Broker, WakeRelay, MapDownload, Update }

/** Configuration entry. Construction validates the port; use [EgressPolicy.authorize] for untrusted input. */
data class EgressEndpoint(val host: String, val port: Int, val purpose: EgressPurpose) {
    init {
        require(port in PORT_RANGE) { "Invariant: port out of range" }
    }

    companion object {
        val PORT_RANGE = 1..65_535
        private const val MAX_HOST_LENGTH = 253
        private val ASCII_HOST = Regex("[a-z0-9.:\\[\\]-]+")

        /** Lowercase, trimmed, without a trailing dot; null for empty, over-long or non-ASCII hosts. */
        fun normalizeHost(raw: String): String? {
            val host = raw.trim().trimEnd('.').lowercase(Locale.ROOT)
            return host.takeIf { it.isNotEmpty() && it.length <= MAX_HOST_LENGTH && ASCII_HOST.matches(it) }
        }
    }
}

/** Proof that [endpoint] passed the policy. Only [EgressPolicy] can create one. */
class AuthorizedEndpoint internal constructor(val endpoint: EgressEndpoint) {
    val host: String get() = endpoint.host
    val port: Int get() = endpoint.port
    val purpose: EgressPurpose get() = endpoint.purpose

    override fun toString(): String = "AuthorizedEndpoint(${endpoint.purpose})"
}
