// ADR-057: the one reviewed exemption from Detekt's HTTP-client import ban, mirroring config/forbidden-apis.txt, which
// exempts this file alone. Every other file in Nook remains under both bans.
@file:Suppress("ForbiddenImport")

package nook.core.update.internal

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.egress.EgressPolicy
import nook.core.common.egress.EgressPurpose
import nook.core.common.error.ErrorCode
import nook.core.common.error.SafeContext
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.common.result.success
import nook.core.update.RedirectPolicy
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

/** What the update state machine needs from the network; faked in tests. */
internal interface ReleaseTransport {
    /** UTF-8 body of a small file, at most [maxBytes]; Success(null) when the server says 404 (no release yet). */
    suspend fun text(url: String, maxBytes: Int): Outcome<String?>

    /** Downloads exactly [expectedSize] bytes into [target], resuming from the bytes already there. */
    suspend fun download(url: String, target: File, expectedSize: Long, onProgress: (Long) -> Unit): Outcome<Unit>
}

/**
 * The updater's only network code and the only HTTP client in Nook (ADR-057; config/forbidden-apis.txt exempts
 * this file alone).
 *
 * SECURITY:
 * - HTTPS only, default port, hosts from ReleaseHosts only. Automatic redirects are off; every hop is checked by
 *   [RedirectPolicy] and authorised by the runtime [EgressPolicy] (purpose Update) before it is requested, at most
 *   five hops.
 * - Certificates and host names are checked by the platform with the system trust store only (the app's
 *   network_security_config refuses user-installed CAs and cleartext). Nothing here customises TLS.
 * - No cookies (Nook installs no CookieHandler), no HTTP cache, no credentials, no personal data: the only request
 *   headers are a fixed User-Agent naming the app version, Accept and Accept-Encoding: identity.
 * - Bounded: text bodies are read to at most maxBytes + 1; downloads must be exactly the published size and fit in
 *   the free space. Every request has an overall deadline as well as per-read timeouts, so a peer that trickles
 *   bytes cannot hold the updater (or a thread) forever.
 * - Cancellation (and a deadline) disconnects whichever connection is live, including a hop opened afterwards, and
 *   the copy loop stops at the next chunk.
 */
internal class HttpsFetcher(
    private val userAgent: String,
    private val io: CoroutineDispatcher,
    private val egress: EgressPolicy,
    private val limits: Limits = Limits(),
    private val connect: (URL) -> HttpURLConnection? = { it.openConnection() as? HttpsURLConnection },
) : ReleaseTransport {

    /** Timeouts and deadlines; tests shorten them. */
    data class Limits(
        val connectTimeoutMs: Int = CONNECT_TIMEOUT_MS,
        val readTimeoutMs: Int = READ_TIMEOUT_MS,
        val textDeadlineMs: Long = TEXT_DEADLINE_MS,
        val downloadBaseMs: Long = DOWNLOAD_BASE_MS,
        /** Slowest average rate tolerated for a download before its deadline ends it. */
        val minBytesPerSecond: Long = MIN_BYTES_PER_SECOND,
    )

    override suspend fun text(url: String, maxBytes: Int): Outcome<String?> =
        withTimeoutOrNull(limits.textDeadlineMs) {
            guarded { current ->
                val connection = open(url, rangeStart = 0, current)
                when (val code = connection.responseCode) {
                    HttpURLConnection.HTTP_OK -> success(connection.inputStream.use { readBounded(it, maxBytes) })
                    HttpURLConnection.HTTP_NOT_FOUND -> success(null)
                    else -> httpFailure(code)
                }
            }
        } ?: failure(ErrorCode.NETWORK_TIMEOUT)

    /**
     * Resume: with n bytes on disk, ask `Range: bytes=n-`. A 206 whose Content-Range starts at n is appended; a 200
     * means the server ignored the range, so the file restarts from zero; a 416 (stale partial) restarts once.
     * Time O(size), memory O(buffer).
     */
    override suspend fun download(
        url: String,
        target: File,
        expectedSize: Long,
        onProgress: (Long) -> Unit,
    ): Outcome<Unit> {
        // Deadline: a fixed allowance plus the size at the slowest tolerated rate (10 MB at 16 KiB/s: about 12 min).
        // Overflow-safe: the seconds are capped (a day) before they become milliseconds.
        val seconds = (expectedSize / limits.minBytesPerSecond + 1).coerceIn(1, MAX_DOWNLOAD_SECONDS)
        val deadline = limits.downloadBaseMs + seconds * MILLIS_PER_SECOND
        return withTimeoutOrNull(deadline) {
            guarded { current ->
                if (target.length() > expectedSize) target.delete()
                // Conservative on purpose (ignores clearable cache): a refusal says "not enough free space", and the
                // fetcher stays plain JVM code that unit tests can run.
                @Suppress("UsableSpace")
                val free = target.absoluteFile.parentFile?.usableSpace ?: 0L
                if (free - FREE_SPACE_MARGIN < expectedSize - target.length()) {
                    failure(ErrorCode.STORAGE_FULL)
                } else {
                    downloadAttempt(url, target, expectedSize, onProgress, current, allowRestart = true)
                }
            }
        } ?: failure(ErrorCode.NETWORK_TIMEOUT)
    }

    private fun downloadAttempt(
        url: String,
        target: File,
        size: Long,
        onProgress: (Long) -> Unit,
        current: AtomicReference<HttpURLConnection?>,
        allowRestart: Boolean,
    ): Outcome<Unit> {
        val have = if (target.exists()) target.length() else 0L
        if (have == size) return success(Unit)
        val connection = open(url, have, current)
        val code = connection.responseCode
        return when {
            code == HTTP_RANGE_NOT_SATISFIABLE && allowRestart -> {
                connection.disconnect()
                target.delete()
                downloadAttempt(url, target, size, onProgress, current, allowRestart = false)
            }
            code == HttpURLConnection.HTTP_OK -> copy(connection, target, append = false, size, onProgress)
            code == HttpURLConnection.HTTP_PARTIAL && have > 0 && rangeStart(connection) == have ->
                copy(connection, target, append = true, size, onProgress)
            code == HttpURLConnection.HTTP_PARTIAL -> verifyFailure(Reason.UnexpectedRange)
            else -> httpFailure(code)
        }
    }

    private fun copy(
        connection: HttpURLConnection,
        target: File,
        append: Boolean,
        limit: Long,
        onProgress: (Long) -> Unit,
    ): Outcome<Unit> {
        var total = if (append) target.length() else 0L
        connection.inputStream.use { input ->
            disk { FileOutputStream(target, append) }.use { out ->
                val buffer = ByteArray(BUFFER_BYTES)
                var n = input.read(buffer)
                while (n >= 0) {
                    stopIfInterrupted()
                    total += n
                    if (total > limit) return verifyFailure(Reason.TooLarge)
                    disk { out.write(buffer, 0, n) }
                    onProgress(total)
                    n = input.read(buffer)
                }
                disk {
                    out.flush()
                    out.fd.sync()
                }
            }
        }
        return if (total == limit) success(Unit) else verifyFailure(Reason.Truncated)
    }

    /** File-system failures are not network failures: they surface as storage errors, not "offline". */
    private inline fun <T> disk(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw DiskFailure(e)
    }

    /** Opens [url] following at most [RedirectPolicy.MAX_REDIRECTS] checked hops; the caller reads the response. */
    private fun open(url: String, rangeStart: Long, current: AtomicReference<HttpURLConnection?>): HttpURLConnection {
        var uri: URI = authorized(RedirectPolicy.parse(url))
        var hop = 0
        while (true) {
            stopIfInterrupted()
            val connection = connect(uri.toURL()) ?: throw EgressRefused()
            current.set(connection)
            // A cancel that raced with set() above would have disconnected the previous hop only.
            stopIfInterrupted()
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = limits.connectTimeoutMs
            connection.readTimeout = limits.readTimeoutMs
            connection.setRequestProperty("User-Agent", userAgent)
            connection.setRequestProperty("Accept", "*/*")
            // Sizes, ranges and checksums refer to the raw bytes, so transparent compression is refused.
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (rangeStart > 0) connection.setRequestProperty("Range", "bytes=$rangeStart-")
            val code = connection.responseCode
            if (code !in REDIRECTS) return connection
            val location = connection.getHeaderField("Location")
            connection.disconnect()
            uri = authorized(RedirectPolicy.next(uri, location, hop))
            hop++
        }
    }

    /**
     * A URL that passed [RedirectPolicy] must also pass the runtime half of the allowlist, on every hop, so the
     * endpoint checked is the endpoint contacted.
     */
    private fun authorized(uri: URI?): URI =
        uri?.takeIf { egress.authorize(it.host, HTTPS_PORT, EgressPurpose.Update) is Outcome.Success }
            ?: throw EgressRefused()

    /**
     * Runs blocking connection work on [io]. A watcher disconnects the live connection when the caller is
     * cancelled, which unblocks socket reads that thread interruption alone does not. Exceptions become typed errors.
     */
    private suspend fun <T> guarded(block: (AtomicReference<HttpURLConnection?>) -> Outcome<T>): Outcome<T> {
        val current = AtomicReference<HttpURLConnection?>(null)
        return try {
            coroutineScope {
                val watcher = launch {
                    try {
                        awaitCancellation()
                    } finally {
                        current.get()?.disconnect()
                    }
                }
                try {
                    runInterruptible(io) { block(current) }
                } finally {
                    watcher.cancel()
                }
            }
        } catch (_: EgressRefused) {
            failure(ErrorCode.NETWORK_EGRESS_DENIED)
        } catch (e: DiskFailure) {
            currentCoroutineContext().ensureActive()
            failure(ErrorCode.STORAGE_IO, cause = e.cause)
        } catch (e: SecurityException) {
            // The platform refused the socket (no INTERNET permission, or a policy): fail closed.
            failure(ErrorCode.NETWORK_EGRESS_DENIED, cause = e)
        } catch (e: IOException) {
            // A read that failed because the caller cancelled is cancellation, not a network error.
            currentCoroutineContext().ensureActive()
            failure(networkCode(e), cause = e)
        } finally {
            current.get()?.disconnect()
        }
    }

    private fun rangeStart(connection: HttpURLConnection): Long? =
        connection.getHeaderField("Content-Range")?.let { CONTENT_RANGE.matchEntire(it.trim()) }
            ?.groupValues?.get(1)?.toLongOrNull()

    /** Hop or URL refused by the egress rule. Carries no message: the URL is never logged. */
    private class EgressRefused : IOException()

    /** Writing the download failed (disk full, I/O error). */
    private class DiskFailure(cause: IOException) : IOException(cause)

    enum class Reason { TooLarge, Truncated, UnexpectedRange, HttpStatus }

    companion object {
        const val CONNECT_TIMEOUT_MS = 15_000
        const val READ_TIMEOUT_MS = 30_000
        const val TEXT_DEADLINE_MS = 60_000L
        const val DOWNLOAD_BASE_MS = 120_000L
        const val MIN_BYTES_PER_SECOND = 16L * 1024
        private const val MILLIS_PER_SECOND = 1_000L
        private const val MAX_DOWNLOAD_SECONDS = 24L * 60 * 60
        private const val FREE_SPACE_MARGIN = 32L * 1024 * 1024
        private const val HTTPS_PORT = 443
        private const val BUFFER_BYTES = 64 * 1024
        private const val HTTP_RANGE_NOT_SATISFIABLE = 416
        private const val HTTP_TOO_MANY_REQUESTS = 429
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)
        private val CONTENT_RANGE = Regex("""bytes ([0-9]{1,15})-[0-9]{1,15}/(?:[0-9]{1,15}|\*)""")

        /** Reads at most [maxBytes]; one byte more fails, so an oversized body never fills memory. */
        internal fun readBounded(input: InputStream, maxBytes: Int): String {
            val bytes = ByteArray(maxBytes + 1)
            var filled = 0
            while (filled < bytes.size) {
                val n = input.read(bytes, filled, bytes.size - filled)
                if (n < 0) break
                filled += n
            }
            if (filled > maxBytes) throw ResponseTooLarge()
            return String(bytes, 0, filled, Charsets.UTF_8)
        }

        /** Cancellation interrupts the worker thread (runInterruptible): stop at the next step, don't read on. */
        private fun stopIfInterrupted() {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
        }

        internal fun networkCode(e: IOException): ErrorCode = when (e) {
            is ResponseTooLarge -> ErrorCode.PLATFORM_UPDATE_CHECK_FAILED
            is UnknownHostException, is ConnectException, is NoRouteToHostException -> ErrorCode.NETWORK_UNAVAILABLE
            is SocketTimeoutException -> ErrorCode.NETWORK_TIMEOUT
            is SSLException -> ErrorCode.NETWORK_TLS_FAILURE
            else -> ErrorCode.NETWORK_UNAVAILABLE
        }

        internal fun httpFailure(code: Int): Outcome<Nothing> = when (code) {
            HttpURLConnection.HTTP_FORBIDDEN, HTTP_TOO_MANY_REQUESTS -> failure(ErrorCode.NETWORK_RATE_LIMITED)
            else -> failure(
                ErrorCode.PLATFORM_UPDATE_CHECK_FAILED,
                SafeContext.Builder().enum("reason", Reason.HttpStatus).int("status", code).build(),
            )
        }

        private fun verifyFailure(reason: Reason): Outcome<Nothing> = failure(
            ErrorCode.PLATFORM_UPDATE_VERIFICATION_FAILED,
            SafeContext.Builder().enum("reason", reason).build(),
        )
    }

    /** A text body larger than allowed. */
    internal class ResponseTooLarge : IOException()
}
