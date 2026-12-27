package nook.core.signaling

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import nook.core.common.result.Outcome
import nook.core.common.result.map

/** What a broker did with a retained publish (ADR-117). */
enum class Retention {
    /** The broker keeps it as the topic's retained message (or, for an empty payload, cleared the one it kept). */
    Kept,

    /** The broker keeps no retained messages: a payload was published like any other, an empty one did nothing. */
    NotRetained,
}

/** One frame as delivered by a transport. The payload is untrusted until the opener verifies it. */
class InboundFrame(val topic: Topic, val payload: ByteArray) {
    override fun toString(): String = "InboundFrame(size=${payload.size})"
}

/**
 * One rendezvous path (PROTOCOL.md section 2.2): today an MQTT broker over TLS, later the manual two-code exchange.
 * Implementations live in this module (MQTT) and in core:testing (the in-memory hub).
 *
 * Contract:
 * - [connect] returns once connected or failed, within its own timeout. Calling it while connected is a no-op.
 * - [inbound] is hot, has a single collector (the fan-out) and survives reconnects. The implementation buffers a
 *   bounded number of frames, drops the oldest when full, and drops any payload above its maximum size.
 * - [subscribe], [unsubscribe] and [publish] fail fast with a typed error when not connected.
 * - [connected] turns false when the connection is lost; the fan-out then reconnects by policy.
 * - [id] is a stable, non-identifying label such as "broker-1": never a host name (CLAUDE.md rule 2).
 */
interface SignalingTransport {
    val id: String
    val connected: StateFlow<Boolean>
    val inbound: Flow<InboundFrame>

    suspend fun connect(): Outcome<Unit>

    suspend fun subscribe(topics: Set<Topic>): Outcome<Unit>

    suspend fun unsubscribe(topics: Set<Topic>): Outcome<Unit>

    suspend fun publish(topic: Topic, payload: ByteArray): Outcome<Unit>

    /**
     * Publishes [payload] as [topic]'s retained message where the broker supports retained messages (ADR-117): the
     * broker keeps only the latest one per topic, for at most [expirySeconds], and hands it to a later subscriber. An
     * empty [payload] clears it. Where the broker does not retain, a non-empty payload is published like [publish] and
     * an empty one does nothing. The result says which of the two happened ([Retention]), so a clear is never counted
     * as done by a broker that keeps nothing (security review: per-broker clearing). The default retains nothing.
     */
    suspend fun publishRetained(topic: Topic, payload: ByteArray, expirySeconds: Long): Outcome<Retention> =
        if (payload.isEmpty()) {
            Outcome.Success(Retention.NotRetained)
        } else {
            publish(topic, payload).map { Retention.NotRetained }
        }

    /** Idempotent; never throws. */
    suspend fun disconnect()
}
