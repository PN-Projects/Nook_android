package nook.core.storage

import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import nook.core.common.platform.JvmSecureRandomSource
import nook.core.common.result.Outcome
import nook.core.crypto.SecretBytes
import nook.core.storage.vault.AttachmentVault
import org.junit.After
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer

/**
 * Vault streaming benchmark (ROADMAP.md M1 acceptance; results in docs/perf/vault-streaming.md). Opt-in because it
 * writes hundreds of megabytes:
 *
 *   adb shell am instrument -w -e nook.benchmark true -e class nook.core.storage.VaultBenchmark \
 *     nook.core.storage.test/androidx.test.runner.AndroidJUnitRunner
 *
 * Results are reported as instrumentation status lines (no logging of any kind).
 */
@RunWith(AndroidJUnit4::class)
class VaultBenchmark {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val directory = File(instrumentation.targetContext.noBackupFilesDir, "bench")
    private val random = JvmSecureRandomSource()

    @After
    fun tearDown() {
        directory.deleteRecursively()
    }

    @Test
    fun streamingThroughput() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("nook.benchmark") == "true")
        val size = SIZE_MIB * MIB
        val results = Bundle()

        // Baseline: the same bytes written and read as a plain file, to separate crypto cost from storage cost.
        directory.mkdirs()
        val plain = File(directory, "baseline.bin")
        results.putString(
            "baseline_write_mib_s",
            rate(size) { FileOutputStream(plain).use { out -> copy(source(size), out) } }
        )
        results.putString("baseline_read_mib_s", rate(size) { plain.inputStream().use { drain(it) } })
        plain.delete()

        val vault = AttachmentVault(File(directory, "vault"), random)
        val key = SecretBytes.random(32, random)
        var stored: AttachmentVault.StoredFile? = null
        results.putString(
            "vault_write_mib_s",
            rate(size) { stored = (vault.write(key, "bench", source(size), size) as Outcome.Success).value },
        )
        val file = requireNotNull(stored)
        results.putString(
            "vault_read_mib_s",
            rate(size) {
                val stream = vault.openStream(key, "bench", file.fileName, file.wrappedFileKey)
                (stream as Outcome.Success).value.use { drain(it) }
            },
        )
        // Seeking: 64 random 256 KiB reads, as a video player scrubbing would.
        val channel = (vault.openSeekable(key, "bench", file.fileName, file.wrappedFileKey) as Outcome.Success).value
        val buffer = ByteBuffer.allocate(SEEK_READ)
        val seekStart = SystemClock.elapsedRealtimeNanos()
        repeat(SEEKS) {
            channel.position(random.nextLong(size - SEEK_READ))
            buffer.clear()
            while (buffer.hasRemaining()) if (channel.read(buffer) < 0) break
        }
        channel.close()
        val seekMillis = (SystemClock.elapsedRealtimeNanos() - seekStart) / NANOS_PER_MILLI.toDouble()
        results.putString("vault_seek_ms_per_read", "%.2f".format(seekMillis / SEEKS))
        results.putString("size_mib", SIZE_MIB.toString())
        instrumentation.sendStatus(0, results)
        key.close()
    }

    private inline fun rate(bytes: Long, block: () -> Unit): String {
        val start = SystemClock.elapsedRealtimeNanos()
        block()
        val seconds = (SystemClock.elapsedRealtimeNanos() - start) / NANOS_PER_SECOND
        return "%.1f".format(bytes / MIB.toDouble() / seconds)
    }

    private fun source(size: Long): InputStream = object : InputStream() {
        private val chunk = ByteArray(CHUNK).also { random.fill(it) }
        private var remaining = size
        override fun read(): Int = throw UnsupportedOperationException("bulk reads only")
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining == 0L) return -1
            val count = minOf(len.toLong(), remaining, CHUNK.toLong()).toInt()
            chunk.copyInto(b, off, 0, count)
            remaining -= count
            return count
        }
    }

    private fun copy(input: InputStream, output: FileOutputStream) {
        val buffer = ByteArray(CHUNK)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
        }
        output.fd.sync()
    }

    private fun drain(input: InputStream) {
        val buffer = ByteArray(CHUNK)
        var read = 0
        while (read >= 0) read = input.read(buffer)
    }

    private companion object {
        const val MIB = 1024L * 1024L
        const val SIZE_MIB = 256L
        const val CHUNK = 64 * 1024
        const val SEEK_READ = 256 * 1024
        const val SEEKS = 64
        const val NANOS_PER_SECOND = 1_000_000_000.0
        const val NANOS_PER_MILLI = 1_000_000L
    }
}
