package nook.core.update.internal

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

/** The fetcher's pure parts; the network path is in HttpsFetcherNetworkTest. */
class HttpsFetcherTest {
    @Test
    fun `bodies are read up to the limit and refused beyond it`() {
        assertEquals("abc", HttpsFetcher.readBounded(ByteArrayInputStream("abc".toByteArray()), 3))
        assertEquals("", HttpsFetcher.readBounded(ByteArrayInputStream(ByteArray(0)), 3))
        assertThrows(HttpsFetcher.ResponseTooLarge::class.java) {
            HttpsFetcher.readBounded(ByteArrayInputStream("abcd".toByteArray()), 3)
        }
    }

    @Test
    fun `short reads are joined`() {
        val trickle = object : InputStream() {
            private val data = "hello".toByteArray()
            private var i = 0

            override fun read(): Int = if (i < data.size) data[i++].toInt() else -1

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (i >= data.size) return -1
                b[off] = data[i++]
                return 1
            }
        }
        assertEquals("hello", HttpsFetcher.readBounded(trickle, 16))
    }

    @Test
    fun `network exceptions map to typed codes`() {
        assertEquals(ErrorCode.NETWORK_UNAVAILABLE, HttpsFetcher.networkCode(UnknownHostException()))
        assertEquals(ErrorCode.NETWORK_UNAVAILABLE, HttpsFetcher.networkCode(ConnectException()))
        assertEquals(ErrorCode.NETWORK_TIMEOUT, HttpsFetcher.networkCode(SocketTimeoutException()))
        assertEquals(ErrorCode.NETWORK_TLS_FAILURE, HttpsFetcher.networkCode(SSLHandshakeException("x")))
        assertEquals(ErrorCode.NETWORK_UNAVAILABLE, HttpsFetcher.networkCode(IOException()))
        assertEquals(ErrorCode.PLATFORM_UPDATE_CHECK_FAILED, HttpsFetcher.networkCode(HttpsFetcher.ResponseTooLarge()))
    }

    @Test
    fun `http statuses map to typed codes`() {
        assertEquals(ErrorCode.NETWORK_RATE_LIMITED, (HttpsFetcher.httpFailure(403) as Outcome.Failure).error.code)
        assertEquals(ErrorCode.NETWORK_RATE_LIMITED, (HttpsFetcher.httpFailure(429) as Outcome.Failure).error.code)
        assertEquals(
            ErrorCode.PLATFORM_UPDATE_CHECK_FAILED,
            (HttpsFetcher.httpFailure(500) as Outcome.Failure).error.code
        )
    }
}
