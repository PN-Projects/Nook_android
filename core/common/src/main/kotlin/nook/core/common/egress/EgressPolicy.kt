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
 * wake-up relay, the user-started map region download) must call [authorize] first and must not connect when it
 * fails. The allowed set is exactly the endpoints currently configured in Settings; peer-to-peer addresses learned
 * through ICE are not host names and are governed by the verified session instead.
 *
 * Thread-safe: the allowed set is replaced atomically.
 */
class EgressPolicy(initialAllowed: Set<EgressEndpoint> = emptySet()) {
    private val allowed = AtomicReference(initialAllowed.normalized())
    private val deniedCount = AtomicLong(0)

    /** Number of denied attempts since start; exposed for tests and the diagnostics screen. */
    val denied: Long get() = deniedCount.get()

    /** Replaces the allowed set, for example after the user edits brokers or TURN in Settings. */
    fun update(endpoints: Set<EgressEndpoint>) = allowed.set(endpoints.normalized())

    fun allowedEndpoints(): Set<EgressEndpoint> = allowed.get()

    /** Succeeds only for a configured host and port with the configured purpose. O(1) expected. */
    fun authorize(host: String, port: Int, purpose: EgressPurpose): Outcome<Unit> {
        val candidate = EgressEndpoint(host, port, purpose).normalized()
        if (candidate in allowed.get()) return Outcome.Unit
        deniedCount.incrementAndGet()
        return failure(ErrorCode.NETWORK_EGRESS_DENIED, safeContext { enum("purpose", purpose) })
    }

    private fun Set<EgressEndpoint>.normalized(): Set<EgressEndpoint> = mapTo(HashSet()) { it.normalized() }
}

/** Why a connection is made; an endpoint allowed for one purpose is not allowed for another. */
enum class EgressPurpose { Stun, Turn, Broker, WakeRelay, MapDownload }

data class EgressEndpoint(val host: String, val port: Int, val purpose: EgressPurpose) {
    init {
        require(port in 1..MAX_PORT) { "Invariant: port out of range" }
    }

    fun normalized(): EgressEndpoint = copy(host = host.trim().trimEnd('.').lowercase(Locale.ROOT))

    private companion object {
        const val MAX_PORT = 65_535
    }
}
