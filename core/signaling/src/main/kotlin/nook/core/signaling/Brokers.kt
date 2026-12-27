package nook.core.signaling

import nook.core.common.egress.EgressEndpoint
import nook.core.common.egress.EgressPolicy
import nook.core.common.egress.EgressPurpose
import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.signaling.mqtt.HiveMqTransport

/**
 * Rendezvous broker configuration (ADR-012, ADR-041). The defaults are public test brokers with no availability
 * promise; every frame is signed, sealed, replay-protected and published to all of them. The owner can replace the
 * list in Settings (the settings screen arrives with the settings milestone; [validate] is its rule).
 */
object Brokers {
    /** TLS ports with publicly trusted certificates, verified on 2026-12-20 (ADR-012). */
    val defaults: List<EgressEndpoint> = listOf(
        EgressEndpoint("broker.hivemq.com", 8883, EgressPurpose.Broker),
        EgressEndpoint("broker.emqx.io", 8883, EgressPurpose.Broker),
        EgressEndpoint("test.mosquitto.org", 8886, EgressPurpose.Broker),
    )

    const val MAX_BROKERS = 5

    /** A user-edited broker list: 1 to [MAX_BROKERS] distinct, normalizable hosts with valid ports. */
    fun validate(endpoints: List<EgressEndpoint>): Outcome<List<EgressEndpoint>> {
        if (endpoints.size !in 1..MAX_BROKERS) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val normalized = endpoints.map { endpoint ->
            val host = EgressEndpoint.normalizeHost(endpoint.host) ?: return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
            if (endpoint.purpose != EgressPurpose.Broker) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
            endpoint.copy(host = host)
        }
        return if (normalized.toSet().size == normalized.size) {
            Outcome.Success(
                normalized
            )
        } else {
            failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        }
    }

    /**
     * One MQTT broker per configured endpoint, each checked against [policy] now (so a misconfiguration fails
     * closed at once) and again by every connection. Ids are positional ("broker-1"...), never host names; each
     * broker's endpoint goes only into [BrokerFanout.brokerSet], so an id kept across an edit of the list is never
     * taken to mean the same host (security re-review N3).
     */
    fun mqttBrokers(
        endpoints: List<EgressEndpoint>,
        policy: EgressPolicy,
        random: SecureRandomSource,
    ): Outcome<List<Broker>> {
        val valid = when (val checked = validate(endpoints)) {
            is Outcome.Failure -> return checked
            is Outcome.Success -> checked.value
        }
        return Outcome.Success(
            valid.mapIndexed { index, endpoint ->
                policy.authorize(endpoint.host, endpoint.port, EgressPurpose.Broker).orReturn { return it }
                val id = "broker-${index + 1}"
                Broker(id, "${endpoint.host}:${endpoint.port}") { HiveMqTransport(id, policy, endpoint, random) }
            },
        )
    }
}
