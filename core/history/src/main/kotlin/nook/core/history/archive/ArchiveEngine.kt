package nook.core.history.archive

import java.io.Closeable
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.crypto.archive.ArchiveCipher
import nook.core.crypto.archive.ArchiveHeader

/** Progress of an export or an import pass: [done] of [total] units (bytes), [total] null when unknown. */
data class ArchiveProgress(val done: Long, val total: Long?)

/**
 * Writes an encrypted archive (ADR-082). One pass over the exportable rows in identifier order, then watch progress;
 * each file streams from the vault through 64 KiB chunks, so memory stays at one page of rows plus one chunk
 * whatever the history's size. A file whose bytes do not match its recorded size or hash stops the export
 * (STORAGE_CORRUPT): the importer would refuse the archive anyway. Cancellation is checked between records.
 */
class ArchiveExporter(
    private val store: ArchiveStore,
    private val random: SecureRandomSource,
    private val clock: NookClock,
) {
    suspend fun export(
        passphrase: SecretBytes,
        target: OutputStream,
        progress: (ArchiveProgress) -> Unit = {},
    ): Outcome<ArchiveRecord.End> {
        val identity = when (val read = store.identity()) {
            is Outcome.Failure -> return read
            is Outcome.Success -> read.value
        }
        val totals = when (val read = store.totals()) {
            is Outcome.Failure -> return read
            is Outcome.Success -> read.value
        }
        val header = ArchiveHeader.fresh(random)
        val key = when (val derived = ArchiveCipher.deriveKey(passphrase, header)) {
            is Outcome.Failure -> return derived
            is Outcome.Success -> derived.value
        }
        return key.use {
            when (val opened = ArchiveCipher.encrypting(it, header, target)) {
                is Outcome.Failure -> opened
                is Outcome.Success -> stopping {
                    opened.value.use { out -> write(RecordWriter(out), identity, totals, progress) }
                }
            }
        }
    }

    private suspend fun write(
        writer: RecordWriter,
        identity: ArchiveIdentity,
        totals: ArchiveTotals,
        progress: (ArchiveProgress) -> Unit,
    ): ArchiveRecord.End {
        val total = totals.messages + totals.fileBytes
        var done = 0L
        writer.write(ArchiveRecord.Manifest(ArchiveLimits.CONTENT_VERSION, clock.nowEpochMillis(), identity.exporter))
        var counts = ArchiveRecord.End(0, 0, 0, 0, 0)
        var after = ""
        while (true) {
            val page = store.exportPage(after, ArchiveLimits.PAGE_ROWS).orStop()
            for (item in page) {
                currentCoroutineContext().ensureActive()
                writer.write(item.message)
                item.reactions.forEach(writer::write)
                val attachment = item.attachment
                val file = item.file
                if (attachment != null && file != null) {
                    writer.write(attachment)
                    writeFile(writer, attachment, file) { done += it; progress(ArchiveProgress(done, total)) }
                }
                counts = counts.copy(
                    messages = counts.messages + 1,
                    reactions = counts.reactions + item.reactions.size,
                    attachments = counts.attachments + if (attachment != null) 1 else 0,
                    fileBytes = counts.fileBytes + (attachment?.byteSize ?: 0),
                )
                done++
                progress(ArchiveProgress(done, total))
            }
            if (page.size < ArchiveLimits.PAGE_ROWS) break
            after = page.last().message.id
        }
        var lastWatch = ""
        while (true) {
            val page = store.watchPage(lastWatch, ArchiveLimits.PAGE_ROWS).orStop()
            page.forEach(writer::write)
            counts = counts.copy(watch = counts.watch + page.size)
            if (page.size < ArchiveLimits.PAGE_ROWS) break
            lastWatch = page.last().fingerprint
        }
        writer.write(counts)
        return counts
    }

    private suspend fun writeFile(
        writer: RecordWriter,
        attachment: ArchiveRecord.Attachment,
        file: ArchiveFileRef,
        advanced: (Long) -> Unit,
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        store.openFile(file).orStop().use { input ->
            val buffer = ByteArray(ArchiveLimits.CHUNK_BYTES)
            while (true) {
                val n = readChunk(input, buffer)
                if (n <= 0) break
                written += n
                if (written > attachment.byteSize) throw ArchiveStop(ErrorCode.STORAGE_CORRUPT)
                digest.update(buffer, 0, n)
                writer.write(ArchiveRecord.Chunk(buffer.copyOf(n)))
                advanced(n.toLong())
                currentCoroutineContext().ensureActive()
            }
        }
        // The vault authenticated every segment to its end above; a size or hash that differs is a damaged row.
        if (written != attachment.byteSize || !MessageDigest.isEqual(digest.digest(), attachment.contentHash)) {
            throw ArchiveStop(ErrorCode.STORAGE_CORRUPT)
        }
    }

    /** Fills [buffer] as far as the stream allows; a vault read failure is STORAGE_CORRUPT (authentication). */
    private fun readChunk(input: InputStream, buffer: ByteArray): Int {
        var filled = 0
        try {
            while (filled < buffer.size) {
                val n = input.read(buffer, filled, buffer.size - filled)
                if (n < 0) break
                filled += n
            }
        } catch (_: nook.core.crypto.primitive.StreamingFileCipher.AuthenticationFailedException) {
            throw ArchiveStop(ErrorCode.STORAGE_CORRUPT)
        }
        return filled
    }
}

/** What pass one found (ADR-082 item 5): shown to the person before anything is applied. */
class ArchiveSummary(val exportedAt: Long, val counts: ArchiveRecord.End) {
    override fun toString(): String = "ArchiveSummary(messages=${counts.messages})"
}

/**
 * An archive that passed pass one, holding its key until [close] (which zeroes it). [header] and [length] pin the
 * file pass two must read.
 */
class CheckedArchive internal constructor(
    val summary: ArchiveSummary,
    internal val header: ArchiveHeader,
    internal val key: SecretBytes,
    internal val length: Long?,
) : Closeable {
    override fun close() = key.close()
    override fun toString(): String = "CheckedArchive($summary)"
}

/** What pass two did: messages inserted, and messages already here and left as they were. */
data class ArchiveReport(val imported: Long, val skipped: Long)

/**
 * Reads an archive in two passes (ADR-082 items 5 to 8). [check] validates the whole file without writing anything;
 * [apply] reads it again and merges it in bounded transactions. The opener is called once per pass: the file is
 * never copied or decrypted to disk. [length] is the file's size when the provider reports it.
 */
class ArchiveImporter(private val store: ArchiveStore) {
    suspend fun check(
        passphrase: SecretBytes,
        length: Long?,
        open: () -> InputStream,
        progress: (ArchiveProgress) -> Unit = {},
    ): Outcome<CheckedArchive> {
        val identity = when (val read = store.identity()) {
            is Outcome.Failure -> return read
            is Outcome.Success -> read.value
        }
        return opened(open) { raw ->
            val counting = Counting(raw, length, progress)
            val header = ArchiveHeader.read(counting).orStop()
            val key = ArchiveCipher.deriveKey(passphrase, header).orStop()
            try {
                val walker = ArchiveWalker(ArchiveCipher.decrypting(key, header, counting).orStop())
                val end = walker.walk(Draining)
                if (length != null && counting.count != length) throw ArchiveStop(ErrorCode.STORAGE_ARCHIVE_INVALID)
                val exporter = walker.manifest.exporter
                if (exporter.isNotEmpty() && hex(exporter) == identity.partnerHash) {
                    throw ArchiveStop(ErrorCode.STORAGE_ARCHIVE_FOREIGN)
                }
                CheckedArchive(ArchiveSummary(walker.manifest.exportedAt, end), header, key, length)
            } catch (failure: Throwable) {
                key.close()
                throw failure
            }
        }
    }

    suspend fun apply(
        archive: CheckedArchive,
        length: Long?,
        open: () -> InputStream,
        progress: (ArchiveProgress) -> Unit = {},
    ): Outcome<ArchiveReport> {
        if (store.freeBytes() < archive.summary.counts.fileBytes + FREE_MARGIN_BYTES) {
            return failure(ErrorCode.STORAGE_FULL)
        }
        if (length != archive.length) return failure(ErrorCode.STORAGE_ARCHIVE_INVALID)
        return opened(open) { raw ->
            val counting = Counting(raw, length, progress)
            if (ArchiveHeader.read(counting).orStop() != archive.header) {
                throw ArchiveStop(ErrorCode.STORAGE_ARCHIVE_INVALID)
            }
            val visitor = Merging(store)
            try {
                ArchiveWalker(ArchiveCipher.decrypting(archive.key, archive.header, counting).orStop()).walk(visitor)
                visitor.finish()
            } finally {
                visitor.discardPending()
            }
            ArchiveReport(visitor.imported, visitor.skipped)
        }
    }

    private suspend fun <T> opened(open: () -> InputStream, block: suspend (InputStream) -> T): Outcome<T> {
        val input = try {
            open()
        } catch (_: IOException) {
            return failure(ErrorCode.STORAGE_IO)
        } catch (_: SecurityException) {
            return failure(ErrorCode.STORAGE_NOT_FOUND)
        }
        return stopping { input.use { block(it) } }
    }

    /** Pass one: every record is read and checked by the walker; nothing is kept. */
    private object Draining : ArchiveVisitor {
        override suspend fun item(item: ArchiveItem, file: InputStream?) = currentCoroutineContext().ensureActive()
        override suspend fun watch(record: ArchiveRecord.Watch) = Unit
    }

    /**
     * Pass two (ADR-082 item 6): a file is written before its row, rows go in bounded batches, and a written file whose
     * row was not inserted (or whose batch failed) is shredded.
     */
    private class Merging(private val store: ArchiveStore) : ArchiveVisitor {
        private val rows = ArrayList<ArchiveImportRow>(ArchiveLimits.PAGE_ROWS)
        private val watch = ArrayList<ArchiveRecord.Watch>(ArchiveLimits.PAGE_ROWS)
        private var bytes = 0L
        var imported = 0L
            private set
        var skipped = 0L
            private set

        override suspend fun item(item: ArchiveItem, file: InputStream?) {
            currentCoroutineContext().ensureActive()
            val presence = store.presence(item).orStop()
            val written = when {
                presence == ArchivePresence.Present -> {
                    skipped++
                    return
                }
                presence == ArchivePresence.Absent && file != null -> store.writeFile(item, file).orStop()
                else -> null
            }
            rows += ArchiveImportRow(item, written)
            bytes += ROW_OVERHEAD + (item.message.body?.length ?: 0) * UTF8_MAX + (item.attachment?.thumbnail?.size ?: 0)
            if (rows.size >= ArchiveLimits.PAGE_ROWS || bytes >= ArchiveLimits.BATCH_BYTES) flush()
        }

        override suspend fun watch(record: ArchiveRecord.Watch) {
            watch += record
            if (watch.size >= ArchiveLimits.PAGE_ROWS) flushWatch()
        }

        suspend fun finish() {
            flush()
            flushWatch()
        }

        suspend fun discardPending() {
            rows.forEach { row -> row.file?.let { store.discard(it) } }
            rows.clear()
        }

        private suspend fun flush() {
            if (rows.isEmpty()) return
            val inserted = store.importRows(rows).orStop()
            rows.forEach { row ->
                if (row.item.message.id in inserted) imported++ else skipped++
                if (row.item.message.id !in inserted) row.file?.let { store.discard(it) }
            }
            rows.clear()
            bytes = 0
        }

        private suspend fun flushWatch() {
            if (watch.isEmpty()) return
            store.importWatch(watch.toList()).orStop()
            watch.clear()
        }
    }

    /** Counts the raw (encrypted) bytes read, for progress and the length pin. */
    private class Counting(
        input: InputStream,
        private val total: Long?,
        private val progress: (ArchiveProgress) -> Unit,
    ) : FilterInputStream(input) {
        var count = 0L
            private set
        private var reported = 0L

        override fun read(): Int = super.read().also { if (it >= 0) advance(1) }

        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also { if (it > 0) advance(it) }

        override fun skip(n: Long): Long = super.skip(n).also { advance(it.toInt()) }

        private fun advance(n: Int) {
            count += n
            if (count - reported >= REPORT_EVERY || count == total) {
                reported = count
                progress(ArchiveProgress(count, total))
            }
        }
    }

    private companion object {
        /** Room beyond the files themselves: the database rows, its journal and the vault's per-file overhead. */
        const val FREE_MARGIN_BYTES = 64L shl 20
        const val ROW_OVERHEAD = 256
        const val UTF8_MAX = 3
        const val REPORT_EVERY = 256L * 1024

        fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }
}

private fun <T> Outcome<T>.orStop(): T = when (this) {
    is Outcome.Success -> value
    is Outcome.Failure -> throw ArchiveStop(error.code)
}

/** Runs [block], turning an [ArchiveStop] into its typed failure and any other read or write error into STORAGE_IO. */
private suspend fun <T> stopping(block: suspend () -> T): Outcome<T> = try {
    Outcome.Success(block())
} catch (stop: ArchiveStop) {
    failure(stop.code)
} catch (_: IOException) {
    failure(ErrorCode.STORAGE_IO)
}
