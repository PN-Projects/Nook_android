package nook.core.signaling.mqtt

import com.hivemq.client.mqtt.MqttClient
import com.hivemq.client.mqtt.MqttGlobalPublishFilter
import com.hivemq.client.mqtt.datatypes.MqttQos
import com.hivemq.client.mqtt.mqtt5.Mqtt5AsyncClient
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5Publish
import com.hivemq.client.mqtt.mqtt5.message.publish.Mqtt5PublishResult
import com.hivemq.client.mqtt.mqtt5.message.subscribe.Mqtt5Subscribe
import com.hivemq.client.mqtt.mqtt5.message.subscribe.Mqtt5Subscription
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.egress.AuthorizedEndpoint
import nook.core.common.egress.EgressEndpoint
import nook.core.common.egress.EgressPolicy
import nook.core.common.egress.EgressPurpose
import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.signaling.SignalingEnvelope
import nook.core.protocol.text.Base32
import nook.core.signaling.InboundFrame
import nook.core.signaling.SignalingTransport
import nook.core.signaling.Topic
import java.io.IOException
import java.util.concurrent.CompletableFuture
import javax.net.ssl.SSLException

/**
 * MQTT 5 over TLS to one public broker with the HiveMQ client (ADR-041). Every setting below is a security or
 * privacy decision:
 * - TLS 1.3 or 1.2 and forward-secret AEAD cipher suites only, each filtered to what the platform supports
 *   ([TlsPolicy]); the platform trust store; and HiveMQ's own hostname verification. No verifier is ever passed in:
 *   with none, HiveMQ enables HTTPS endpoint identification on the TLS engine and falls back to the platform's
 *   default verifier where the engine ignores it (checked in the HiveMQ 1.4.2 sources), on every API level.
 * - [EgressPolicy] authorizes the endpoint again on every connect, so removing a broker from the policy stops
 *   reconnects to it.
 * - A random client identifier for every connection, clean start, no session, no credentials, no will: a broker
 *   cannot link connections or keep state for us.
 * - QoS 1 without retain, a 120-second message expiry, and no-local subscriptions.
 * - Inbound packets are capped at 16 KiB by the connect restrictions, and checked again here before any copy.
 * - One Netty thread. No automatic reconnect: the fan-out reconnects by policy.
 *
 * Not production-ready without human review of the TLS behaviour on every supported API level (ADR-041).
 */
class HiveMqTransport(
    override val id: String,
    private val policy: EgressPolicy,
    private val endpoint: EgressEndpoint,
    private val random: SecureRandomSource,
) : SignalingTransport {
    init {
        require(endpoint.purpose == EgressPurpose.Broker) { "Invariant: broker endpoint" }
        HiveMqRuntime.install()
    }

    /** Increments with every client, so a late callback from an old client cannot touch the current state. */
    @Volatile
    private var generation = 0L

    private val lifecycle = Mutex()
    private val connectedState = MutableStateFlow(false)
    private val frames = Channel<InboundFrame>(INBOUND_CAPACITY, BufferOverflow.DROP_OLDEST)

    @Volatile
    private var client: Mqtt5AsyncClient? = null

    override val connected: StateFlow<Boolean> = connectedState.asStateFlow()
    override val inbound: Flow<InboundFrame> = frames.receiveAsFlow()

    override suspend fun connect(): Outcome<Unit> = lifecycle.withLock {
        if (connectedState.value) return@withLock Outcome.Unit
        closeClient()
        val authorized = when (val checked = policy.authorize(endpoint.host, endpoint.port, EgressPurpose.Broker)) {
            is Outcome.Failure -> return@withLock checked
            is Outcome.Success -> checked.value
        }
        val tls = TlsPolicy.current() ?: return@withLock failure(ErrorCode.NETWORK_TLS_FAILURE)
        val fresh = newClient(authorized, tls)
        client = fresh
        fresh.publishes(MqttGlobalPublishFilter.SUBSCRIBED, ::deliver)
        val connAck = call(CONNECT_TIMEOUT_MS) {
            fresh.connectWith()
                .cleanStart(true)
                .sessionExpiryInterval(0)
                .keepAlive(KEEP_ALIVE_SECONDS)
                .restrictions()
                .maximumPacketSize(MAX_PACKET_SIZE)
                .receiveMaximum(RECEIVE_MAXIMUM)
                .applyRestrictions()
                .send()
        }
        when (connAck) {
            is Outcome.Failure -> {
                closeClient()
                connAck
            }
            is Outcome.Success -> {
                connectedState.value = true
                Outcome.Unit
            }
        }
    }

    override suspend fun subscribe(topics: Set<Topic>): Outcome<Unit> {
        val current = client ?: return failure(ErrorCode.SIGNALING_BROKER_UNREACHABLE)
        if (topics.isEmpty()) return Outcome.Unit
        val subscribe = Mqtt5Subscribe.builder().addSubscriptions(
            topics.map {
                Mqtt5Subscription.builder().topicFilter(it.value).qos(MqttQos.AT_LEAST_ONCE).noLocal(true).build()
            },
        ).build()
        return when (val ack = call(OPERATION_TIMEOUT_MS) { current.subscribe(subscribe) }) {
            is Outcome.Failure -> ack
            is Outcome.Success ->
                if (ack.value.reasonCodes.any { it.isError }) {
                    failure(
                        ErrorCode.SIGNALING_BROKER_UNREACHABLE
                    )
                } else {
                    Outcome.Unit
                }
        }
    }

    override suspend fun unsubscribe(topics: Set<Topic>): Outcome<Unit> {
        val current = client ?: return failure(ErrorCode.SIGNALING_BROKER_UNREACHABLE)
        topics.forEach { topic ->
            val result = call(OPERATION_TIMEOUT_MS) { current.unsubscribeWith().topicFilter(topic.value).send() }
            if (result is Outcome.Failure) return result
        }
        return Outcome.Unit
    }

    override suspend fun publish(topic: Topic, payload: ByteArray): Outcome<Unit> {
        val current = client ?: return failure(ErrorCode.SIGNALING_BROKER_UNREACHABLE)
        if (payload.size > MAX_PACKET_PAYLOAD) return failure(ErrorCode.PROTOCOL_OVERSIZE)
        val result = call(OPERATION_TIMEOUT_MS) {
            current.publishWith()
                .topic(topic.value)
                .qos(MqttQos.AT_LEAST_ONCE)
                .retain(false)
                .messageExpiryInterval(MESSAGE_EXPIRY_SECONDS)
                .payload(payload)
                .send()
        }
        return when (result) {
            is Outcome.Failure -> result
            is Outcome.Success -> if (result.value.isRejected()) {
                failure(
                    ErrorCode.SIGNALING_BROKER_UNREACHABLE
                )
            } else {
                Outcome.Unit
            }
        }
    }

    override suspend fun disconnect() = lifecycle.withLock { closeClient() }

    override fun toString(): String = "HiveMqTransport($id)"

    private suspend fun closeClient() {
        val current = client ?: return
        client = null
        connectedState.value = false
        call(DISCONNECT_TIMEOUT_MS) { current.disconnect() }
    }

    private fun newClient(target: AuthorizedEndpoint, tls: TlsPolicy.Selection): Mqtt5AsyncClient {
        val current = ++generation
        return MqttClient.builder()
            .useMqttVersion5()
            .identifier(clientIdentifier())
            .serverHost(target.host)
            .serverPort(target.port)
            .sslConfig()
            .protocols(tls.protocols)
            .cipherSuites(tls.cipherSuites)
            .applySslConfig()
            .executorConfig()
            .nettyThreads(1)
            .applyExecutorConfig()
            .addDisconnectedListener { if (generation == current) connectedState.value = false }
            .buildAsync()
    }

    /** 100 random bits, base32: unique per connection and unlinkable across connections. */
    private fun clientIdentifier(): String = Base32.encode(random.nextBytes(CLIENT_ID_BYTES)).take(CLIENT_ID_LENGTH)

    /** Runs on a HiveMQ thread: bounded, non-blocking, and never trusts the broker's sizes. */
    private fun deliver(publish: Mqtt5Publish) {
        val size = publish.payload.map { it.remaining() }.orElse(0)
        if (size == 0 || size > MAX_PACKET_PAYLOAD) return
        val topic = Topic.parse(publish.topic.toString()) ?: return
        frames.trySend(InboundFrame(topic, publish.payloadAsBytes))
    }

    private fun Mqtt5PublishResult.isRejected(): Boolean =
        error.isPresent || (this as? Mqtt5PublishResult.Mqtt5Qos1Result)?.pubAck?.reasonCode?.isError == true

    /**
     * Awaits a HiveMQ future within [timeoutMs], mapping the library's exceptions to the taxonomy. This is the
     * library boundary, so the catch is broad by design; cancellation is always rethrown.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> call(timeoutMs: Long, start: () -> CompletableFuture<T>): Outcome<T> = try {
        val value = withTimeoutOrNull(timeoutMs) { start().await() }
        if (value == null) failure(ErrorCode.NETWORK_TIMEOUT) else Outcome.Success(value)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (thrown: RuntimeException) {
        failure(classify(thrown))
    } catch (thrown: IOException) {
        failure(classify(thrown))
    }

    private fun classify(thrown: Throwable): ErrorCode =
        if (generateSequence(thrown) { it.cause }.take(MAX_CAUSE_DEPTH).any { it is SSLException }) {
            ErrorCode.NETWORK_TLS_FAILURE
        } else {
            ErrorCode.SIGNALING_BROKER_UNREACHABLE
        }

    private companion object {
        const val INBOUND_CAPACITY = 64
        const val CONNECT_TIMEOUT_MS = 10_000L
        const val OPERATION_TIMEOUT_MS = 5_000L
        const val DISCONNECT_TIMEOUT_MS = 2_000L
        const val KEEP_ALIVE_SECONDS = 60
        const val MESSAGE_EXPIRY_SECONDS = 120L
        const val MAX_PACKET_SIZE = 16 * 1024
        val MAX_PACKET_PAYLOAD = SignalingEnvelope.MAX_FRAME_SIZE
        const val RECEIVE_MAXIMUM = 32
        const val CLIENT_ID_BYTES = 13
        const val CLIENT_ID_LENGTH = 20
        const val MAX_CAUSE_DEPTH = 8
    }
}
