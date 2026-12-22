package nook.core.rtc

import nook.core.common.egress.EgressEndpoint
import nook.core.common.egress.EgressPolicy
import nook.core.common.egress.EgressPurpose
import nook.core.common.result.Outcome
import java.util.Locale

/** The default public STUN servers (ADR-012). The same hosts are listed in config/egress/allowlist.txt. */
object IceDefaults {
    val stun: List<EgressEndpoint> = listOf(
        EgressEndpoint("stun.cloudflare.com", 3478, EgressPurpose.Stun),
        EgressEndpoint("stun.l.google.com", 19_302, EgressPurpose.Stun),
        EgressEndpoint("stun.nextcloud.com", 443, EgressPurpose.Stun),
    )
}

/**
 * A TURN server address (RFC 7065 URI subset): `turn:` or `turns:` (TLS), a host name or IP literal, an optional
 * port and an optional `?transport=udp|tcp`. Anything else is refused. Media is end-to-end encrypted (DTLS-SRTP and
 * the sealed data channels) whichever form is used; `turns:` also hides the TURN credentials exchange from the
 * local network.
 */
data class TurnUri(val secure: Boolean, val host: String, val port: Int, val transport: Transport?) {
    enum class Transport { Udp, Tcp }

    fun toUrl(): String = buildString {
        append(if (secure) "turns:" else "turn:")
        append(if (':' in host) "[$host]" else host)
        append(':').append(port)
        transport?.let { append("?transport=").append(it.name.lowercase(Locale.ROOT)) }
    }

    /** Host and port are configuration a person typed, not secrets, but they are still kept out of logs. */
    override fun toString(): String = "TurnUri(secure=$secure, $transport)"

    companion object {
        const val MAX_LENGTH = 300
        private const val DEFAULT_PORT = 3478
        private const val DEFAULT_TLS_PORT = 5349
        private val HOST_PORT = Regex("""^(\[[0-9a-fA-F:.]+]|[A-Za-z0-9.-]+)(?::(\d{1,5}))?$""")

        /** Total: any input yields a URI or null. O(n) in the input, which is bounded first. */
        fun parse(raw: String): TurnUri? {
            val text = raw.trim()
            if (text.isEmpty() || text.length > MAX_LENGTH) return null
            val secure = schemeOf(text) ?: return null
            val rest = text.substring(if (secure) "turns:".length else "turn:".length)
            val query = rest.substringAfter('?', "")
            val transport = parseTransport(query) ?: return null
            val (host, port) = hostAndPort(rest.substringBefore('?'), secure) ?: return null
            return TurnUri(secure, host, port, transport.getOrNull())
        }

        /** The normalised host and a port in range (the scheme's default when absent), or null. */
        private fun hostAndPort(authority: String, secure: Boolean): Pair<String, Int>? {
            val match = HOST_PORT.matchEntire(authority) ?: return null
            val host = EgressEndpoint.normalizeHost(match.groupValues[1].removePrefix("[").removeSuffix("]"))
            val port = match.groupValues[2].takeIf { it.isNotEmpty() }?.toIntOrNull()
                ?: if (secure) DEFAULT_TLS_PORT else DEFAULT_PORT
            return if (host != null && port in EgressEndpoint.PORT_RANGE) host to port else null
        }

        /** True for `turns:`, false for `turn:`, null for anything else. */
        private fun schemeOf(text: String): Boolean? {
            val lower = text.lowercase(Locale.ROOT)
            return when {
                lower.startsWith("turns:") -> true
                lower.startsWith("turn:") -> false
                else -> null
            }
        }

        /** Empty query: no transport. Otherwise exactly `transport=udp` or `transport=tcp`. */
        private fun parseTransport(query: String): Result<Transport?>? = when (query.lowercase(Locale.ROOT)) {
            "" -> Result.success(null)
            "transport=udp" -> Result.success(Transport.Udp)
            "transport=tcp" -> Result.success(Transport.Tcp)
            else -> null
        }
    }
}

/** A configured TURN server. The credentials never appear in logs, errors or diagnostics. */
class TurnServer(val uri: TurnUri, val username: String, val credential: String) {
    override fun toString(): String = "TurnServer($uri, credentials redacted)"

    override fun equals(other: Any?): Boolean =
        other is TurnServer && other.uri == uri && other.username == username && other.credential == credential

    override fun hashCode(): Int = uri.hashCode()

    companion object {
        const val MAX_FIELD_LENGTH = 256
    }
}

/** Builds the ICE configuration from the egress policy (FR-SEC-8): only authorised servers ever reach WebRTC. */
object IceConfigs {
    /**
     * The default STUN servers the policy allows, plus [turn] if the policy allows it. With [relayOnly], STUN is
     * left out (it would reveal this phone's public address to the STUN operator for nothing) and only TURN is used.
     * O(number of servers).
     */
    fun build(policy: EgressPolicy, turn: TurnServer?, relayOnly: Boolean): IceConfig {
        val stun = if (relayOnly) {
            emptyList()
        } else {
            IceDefaults.stun.mapNotNull { endpoint ->
                val authorized = policy.authorize(endpoint.host, endpoint.port, EgressPurpose.Stun)
                (authorized as? Outcome.Success)?.value?.let { IceServer(listOf(stunUrl(it.host, it.port))) }
            }
        }
        // Defence in depth: only TLS TURN (turns:) ever reaches WebRTC, whatever was stored (ADR-061).
        val relay = turn?.takeIf { it.uri.secure }?.let { server ->
            val authorized = policy.authorize(server.uri.host, server.uri.port, EgressPurpose.Turn)
            if (authorized is Outcome.Success) {
                IceServer(listOf(server.uri.toUrl()), server.username, server.credential)
            } else {
                null
            }
        }
        return IceConfig(stun + listOfNotNull(relay), relayOnly)
    }

    /** The policy's set with every TURN entry replaced by [turn]'s (or removed); other purposes are kept. */
    fun withTurn(current: Set<EgressEndpoint>, turn: TurnUri?): Set<EgressEndpoint> =
        current.filterTo(HashSet()) { it.purpose != EgressPurpose.Turn }.apply {
            turn?.let { add(EgressEndpoint(it.host, it.port, EgressPurpose.Turn)) }
        }

    private fun stunUrl(host: String, port: Int): String = "stun:" + (if (':' in host) "[$host]" else host) + ":$port"
}
