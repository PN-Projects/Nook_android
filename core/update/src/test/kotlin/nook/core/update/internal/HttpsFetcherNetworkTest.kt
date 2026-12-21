package nook.core.update.internal

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import nook.core.common.egress.EgressPolicy
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.update.ReleaseHosts
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection

/**
 * The fetcher's network path against scripted connections (no sockets): redirects, the host and egress rules on
 * every hop, statuses, bounds, resume and deadlines (ADR-057).
 */
class HttpsFetcherNetworkTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class Response(
        val code: Int,
        val headers: Map<String, String> = emptyMap(),
        val body: () -> InputStream = { ByteArrayInputStream(ByteArray(0)) },
    )

    /** One scripted HTTPS connection; the response is chosen when the code is first read, after the headers. */
    private class FakeConnection(url: URL, private val server: Server) : HttpsURLConnection(url) {
        private val response by lazy { server.respond(url.toString(), getRequestProperty("Range")) }

        override fun getResponseCode(): Int = response.code

        override fun getHeaderField(name: String?): String? = response.headers[name]

        override fun getInputStream(): InputStream = response.body()

        override fun connect() = Unit

        override fun disconnect() {
            server.disconnects++
        }

        override fun usingProxy() = false

        override fun getCipherSuite() = "TLS_AES_128_GCM_SHA256"

        override fun getLocalCertificates(): Array<Certificate>? = null

        override fun getServerCertificates(): Array<Certificate> = emptyArray()
    }

    private class Server(val route: (url: String, range: String?) -> Response) {
        val requested = mutableListOf<String>()
        val ranges = mutableListOf<String?>()
        var disconnects = 0

        fun respond(url: String, range: String?): Response {
            requested += url
            ranges += range
            return route(url, range)
        }
    }

    private val policy = EgressPolicy(ReleaseHosts.egressEndpoints)

    private fun fetcher(
        server: Server,
        egress: EgressPolicy = policy,
        limits: HttpsFetcher.Limits = HttpsFetcher.Limits(),
    ) = HttpsFetcher("Nook-Android/0.1.0", Dispatchers.IO, egress, limits) { url -> FakeConnection(url, server) }

    private fun redirect(to: String) = Response(302, mapOf("Location" to to))

    private fun ok(bytes: ByteArray) = Response(200, body = { ByteArrayInputStream(bytes) })

    private fun code(outcome: Outcome<*>) = (outcome as Outcome.Failure).error.code

    private val manifestUrl = ReleaseHosts.manifestUrl("PN-Projects/Nook_android")
    private val cdn = "https://release-assets.githubusercontent.com/github-production-release-asset/1?sig=x"

    // ------------------------------------------------------------------------------------------------------ text

    @Test
    fun `redirects to the release CDN are followed and every hop is authorised`() = runBlocking {
        val body = "format=nook-update/1".toByteArray()
        val server = Server { url, _ -> if (url == manifestUrl) redirect(cdn) else ok(body) }
        val result = fetcher(server).text(manifestUrl, 1024)
        assertEquals("format=nook-update/1", (result as Outcome.Success).value)
        assertEquals(listOf(manifestUrl, cdn), server.requested)
        assertEquals(0, policy.denied)
    }

    @Test
    fun `a redirect to a user-content host is refused before it is requested`() = runBlocking {
        val server = Server { _, _ -> redirect("https://raw.githubusercontent.com/attacker/x/main/nook-update.txt") }
        assertEquals(ErrorCode.NETWORK_EGRESS_DENIED, code(fetcher(server).text(manifestUrl, 1024)))
        assertEquals(listOf(manifestUrl), server.requested)
    }

    @Test
    fun `without the runtime egress entries nothing is requested`() = runBlocking {
        val server = Server { _, _ -> ok(ByteArray(0)) }
        val empty = EgressPolicy()
        assertEquals(ErrorCode.NETWORK_EGRESS_DENIED, code(fetcher(server, empty).text(manifestUrl, 1024)))
        assertTrue(server.requested.isEmpty())
        assertEquals(1, empty.denied)
    }

    @Test
    fun `a redirect loop stops after five hops`() = runBlocking {
        val server = Server { _, _ -> redirect(manifestUrl) }
        assertEquals(ErrorCode.NETWORK_EGRESS_DENIED, code(fetcher(server).text(manifestUrl, 1024)))
        assertEquals(6, server.requested.size)
    }

    @Test
    fun `statuses and oversized bodies are typed`() = runBlocking {
        assertEquals(null, (fetcher(Server { _, _ -> Response(404) }).text(manifestUrl, 16) as Outcome.Success).value)
        assertEquals(
            ErrorCode.PLATFORM_UPDATE_CHECK_FAILED,
            code(fetcher(Server { _, _ -> Response(500) }).text(manifestUrl, 16)),
        )
        assertEquals(
            ErrorCode.NETWORK_RATE_LIMITED,
            code(fetcher(Server { _, _ -> Response(429) }).text(manifestUrl, 16)),
        )
        assertEquals(
            ErrorCode.PLATFORM_UPDATE_CHECK_FAILED,
            code(fetcher(Server { _, _ -> ok(ByteArray(17)) }).text(manifestUrl, 16)),
        )
    }

    @Test
    fun `a peer that never finishes the body hits the overall deadline`() = runBlocking {
        val stall = object : InputStream() {
            override fun read(): Int {
                Thread.sleep(STALL_MS)
                return -1
            }
        }
        val server = Server { _, _ -> Response(200, body = { stall }) }
        val started = System.nanoTime()
        val result = fetcher(server, limits = HttpsFetcher.Limits(textDeadlineMs = 200)).text(manifestUrl, 1024)
        assertEquals(ErrorCode.NETWORK_TIMEOUT, code(result))
        assertTrue((System.nanoTime() - started) / 1_000_000 < STALL_MS)
        assertTrue(server.disconnects > 0)
    }

    // -------------------------------------------------------------------------------------------------- download

    private val apk = ByteArray(10) { it.toByte() }
    private val apkUrl = "https://github.com/PN-Projects/Nook_android/releases/download/v0.1.3/Nook-0.1.3-universal.apk"

    private fun target(existing: Int = 0): File =
        File(tmp.root, "Nook-0.1.3-universal.apk.part").also { it.writeBytes(apk.copyOf(existing)) }

    @Test
    fun `a fresh download writes exactly the published bytes`() = runBlocking {
        val file = target()
        val server = Server { _, _ -> ok(apk) }
        assertTrue(fetcher(server).download(apkUrl, file, apk.size.toLong()) {} is Outcome.Success)
        assertArrayEquals(apk, file.readBytes())
        assertEquals(listOf<String?>(null), server.ranges)
    }

    @Test
    fun `a partial file resumes with a range request`() = runBlocking {
        val file = target(existing = 4)
        val server = Server { _, range ->
            assertEquals("bytes=4-", range)
            Response(206, mapOf("Content-Range" to "bytes 4-9/10")) { ByteArrayInputStream(apk.copyOfRange(4, 10)) }
        }
        assertTrue(fetcher(server).download(apkUrl, file, apk.size.toLong()) {} is Outcome.Success)
        assertArrayEquals(apk, file.readBytes())
    }

    @Test
    fun `a server that ignores the range restarts the file`() = runBlocking {
        val file = target(existing = 4)
        assertTrue(fetcher(Server { _, _ -> ok(apk) }).download(apkUrl, file, apk.size.toLong()) {} is Outcome.Success)
        assertArrayEquals(apk, file.readBytes())
    }

    @Test
    fun `a stale partial (416) restarts once`() = runBlocking {
        val file = target(existing = 4)
        val server = Server { _, range -> if (range != null) Response(416) else ok(apk) }
        assertTrue(fetcher(server).download(apkUrl, file, apk.size.toLong()) {} is Outcome.Success)
        assertArrayEquals(apk, file.readBytes())
        assertEquals(listOf("bytes=4-", null), server.ranges)
    }

    @Test
    fun `wrong ranges, extra bytes and short bodies fail verification`() = runBlocking {
        val wrongStart = Server { _, _ ->
            Response(206, mapOf("Content-Range" to "bytes 0-9/10")) { ByteArrayInputStream(apk) }
        }
        val size = apk.size.toLong()
        val verify = ErrorCode.PLATFORM_UPDATE_VERIFICATION_FAILED
        assertEquals(verify, code(fetcher(wrongStart).download(apkUrl, target(existing = 4), size) {}))
        assertEquals(verify, code(fetcher(Server { _, _ -> ok(apk + 0.toByte()) }).download(apkUrl, target(), size) {}))
        assertEquals(verify, code(fetcher(Server { _, _ -> ok(apk.copyOf(9)) }).download(apkUrl, target(), size) {}))
    }

    @Test
    fun `a download that would not fit in the free space is refused before any request`() = runBlocking {
        val server = Server { _, _ -> ok(apk) }
        val huge = 1L shl 60
        assertEquals(ErrorCode.STORAGE_FULL, code(fetcher(server).download(apkUrl, target(), huge) {}))
        assertTrue(server.requested.isEmpty())
    }

    private companion object {
        const val STALL_MS = 10_000L
    }
}
