package nook.core.signaling

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import nook.core.common.result.Outcome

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

    /** Idempotent; never throws. */
    suspend fun disconnect()
}
