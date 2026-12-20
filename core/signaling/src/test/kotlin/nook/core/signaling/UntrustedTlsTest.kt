package nook.core.signaling

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import nook.core.common.egress.EgressEndpoint
import nook.core.common.egress.EgressPolicy
import nook.core.common.egress.EgressPurpose
import nook.core.common.error.ErrorCode
import nook.core.common.platform.JvmSecureRandomSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.security.KeyStore
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlin.concurrent.thread

/**
 * Offline checks that the MQTT transport fails closed on certificates it must not accept, with the production TLS
 * configuration (no custom verifier or trust manager anywhere in the transport):
 * - a self-signed certificate that does not chain to a trusted root;
 * - a trusted certificate for another host name, with a positive control proving the same setup passes TLS when the
 *   name matches (so the refusal is the hostname check, not something else).
 *
 * Certificates are made by keytool for this run only; the throwaway keys and test-only passwords never leave the
 * temporary folder. Trust is added through the standard `javax.net.ssl.trustStore` property for one test at a time
 * and restored afterwards. A public private-CA broker was tried first and dropped: it accepted TCP but never
 * completed the handshake, which gave a timeout instead of a verdict.
 */
class UntrustedTlsTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `a broker whose certificate does not chain to a trusted root is refused`() {
        val keys = keyStore("untrusted", san = "dns:localhost")
        val (code, connected) = connectTo(keys)
        assertFalse(connected)
        assertEquals(ErrorCode.NETWORK_TLS_FAILURE, code)
    }

    @Test
    fun `a trusted certificate for another host name is refused`() {
        val keys = keyStore("wrong-name", san = "dns:wrong.example")
        val (code, connected) = withTrusted(keys) { connectTo(keys) }
        assertFalse(connected)
        assertEquals(ErrorCode.NETWORK_TLS_FAILURE, code)
    }

    @Test
    fun `control - a trusted certificate for the right host name passes TLS`() {
        val keys = keyStore("right-name", san = "dns:localhost")
        val (code, _) = withTrusted(keys) { connectTo(keys) }
        // The server is not an MQTT broker: TLS succeeds, then it hangs up before CONNACK.
        assertEquals(ErrorCode.SIGNALING_BROKER_UNREACHABLE, code)
    }

    private fun connectTo(keys: File): Pair<ErrorCode?, Boolean> = runBlocking {
        val server = server(keys)
        val acceptor = thread(isDaemon = true, name = "tls-test-server") {
            runCatching {
                (server.accept() as SSLSocket).use { socket ->
                    socket.soTimeout = SOCKET_TIMEOUT_MS
                    runCatching { socket.startHandshake() }
                }
            }
        }
        try {
            val endpoint = EgressEndpoint("localhost", server.localPort, EgressPurpose.Broker)
            val broker = Brokers.mqttBrokers(listOf(endpoint), EgressPolicy(setOf(endpoint)), JvmSecureRandomSource())
                .value().single()
            val transport = broker.newTransport()
            val result = withTimeout(TEST_TIMEOUT_MS) { transport.connect() }
            val connected = transport.connected.value
            transport.disconnect()
            result.code() to connected
        } finally {
            server.close()
            acceptor.join(TimeUnit.SECONDS.toMillis(2))
        }
    }

    private fun keyStore(name: String, san: String): File {
        val store = File(folder.root, "$name.p12")
        keytool(
            "-genkeypair", "-alias", "broker", "-keyalg", "EC", "-groupname", "secp256r1",
            "-dname", "CN=$name", "-ext", "SAN=$san", "-validity", "1",
            "-storetype", "PKCS12", "-keystore", store.path, "-storepass", PASSWORD, "-keypass", PASSWORD,
        )
        return store
    }

    /** Runs [block] with the JVM default trust store replaced by one holding only [keys]' certificate. */
    private fun <T> withTrusted(keys: File, block: () -> T): T {
        val certificate = File(folder.root, "${keys.nameWithoutExtension}.cer")
        val trust = File(folder.root, "${keys.nameWithoutExtension}-trust.p12")
        keytool(
            "-exportcert", "-alias", "broker", "-keystore", keys.path, "-storepass", PASSWORD,
            "-file", certificate.path,
        )
        keytool(
            "-importcert", "-noprompt", "-alias", "broker", "-file", certificate.path,
            "-storetype", "PKCS12", "-keystore", trust.path, "-storepass", PASSWORD,
        )
        val saved = TRUST_PROPERTIES.associateWith { System.getProperty(it) }
        System.setProperty("javax.net.ssl.trustStore", trust.path)
        System.setProperty("javax.net.ssl.trustStoreType", "PKCS12")
        System.setProperty("javax.net.ssl.trustStorePassword", PASSWORD)
        try {
            return block()
        } finally {
            saved.forEach { (key, value) ->
                if (value == null) System.clearProperty(key) else System.setProperty(key, value)
            }
        }
    }

    private fun server(keys: File): SSLServerSocket {
        val keyStore = KeyStore.getInstance("PKCS12")
        keys.inputStream().use { keyStore.load(it, PASSWORD.toCharArray()) }
        val managers = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
            .apply { init(keyStore, PASSWORD.toCharArray()) }
        val context = SSLContext.getInstance("TLS").apply { init(managers.keyManagers, null, null) }
        return context.serverSocketFactory.createServerSocket(0, 1, InetAddress.getLoopbackAddress()) as SSLServerSocket
    }

    private fun keytool(vararg args: String) {
        val keytool = File(System.getProperty("java.home"), "bin/keytool").path
        val process = ProcessBuilder(keytool, *args).redirectErrorStream(true).start()
        process.inputStream.readBytes()
        check(process.waitFor(KEYTOOL_TIMEOUT_S, TimeUnit.SECONDS) && process.exitValue() == 0) { "keytool failed" }
    }

    private companion object {
        // Throwaway test-only password for keys generated and discarded within one test run.
        const val PASSWORD = "nook-test-only"
        const val TEST_TIMEOUT_MS = 30_000L
        const val SOCKET_TIMEOUT_MS = 15_000
        const val KEYTOOL_TIMEOUT_S = 60L
        val TRUST_PROPERTIES = listOf(
            "javax.net.ssl.trustStore",
            "javax.net.ssl.trustStoreType",
            "javax.net.ssl.trustStorePassword",
        )
    }
}
