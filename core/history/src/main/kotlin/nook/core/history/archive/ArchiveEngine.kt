package nook.core.history.archive

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.id.TimeSortableId
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.crypto.archive.ArchiveCipher
import nook.core.crypto.archive.ArchiveHeader
import nook.core.crypto.primitive.StreamingFileCipher
import java.io.Closeable
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** Progress of an export or an import pass: [done] of [total] units (bytes), [total] null when unknown. */
data class ArchiveProgress(val done: Long, val total: Long?)

/** A finished export: what it wrote, and [omitted] rows left out because the format cannot hold them as stored. */
data class ArchiveExportResult(val counts: ArchiveRecord.End, val omitted: Long)

/**
 * Writes an encrypted archive (ADR-082). One pass over the exportable rows in identifier order, then watch progress;
 * each file streams from the vault through 64 KiB chunks, so memory stays at one page of rows plus one chunk
 * whatever the history's size. Every record is checked against the reader's rules before it is written: a message
 * (or reaction) the format cannot hold is left out and counted, never written for the importer to refuse. A file whose
 * bytes do not match its recorded size or hash stops the export (STORAGE_CORRUPT). Cancellation is checked between
 * records; a cancelled export has no End record, so it can never be imported as if whole.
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
    ): Outcome<ArchiveExportResult> {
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
                // Closed on every exit; a failure part way leaves a file without End, which import refuses.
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
    ): ArchiveExportResult {
        writer.write(ArchiveRecord.Manifest(ArchiveLimits.CONTENT_VERSION, clock.nowEpochMillis(), identity.exporter))
        val run = Run(writer, totals.messages + totals.fileBytes, progress)
        try {
            run.messages()
        } finally {
            run.buffer.fill(0)
        }
        run.watch()
        writer.write(run.counts)
        return ArchiveExportResult(run.counts, run.omitted)
    }

    /** One export's progress and counts. */
    private inner class Run(
        private val writer: RecordWriter,
        private val total: Long,
        private val progress: (ArchiveProgress) -> Unit,
    ) {
        val buffer = ByteArray(ArchiveLimits.CHUNK_BYTES)
        var counts = ArchiveRecord.End(0, 0, 0, 0, 0)
            private set
        var omitted = 0L
            private set
        private var done = 0L

        /** Pages end on the rows read, not the rows kept, so a page of unexportable rows never ends the export. */
        suspend fun messages() {
            var after: String? = ""
            while (after != null) {
                val page = store.exportPage(after, ArchiveLimits.PAGE_ROWS).orStop()
                omitted += page.scanned - page.items.size
                page.items.forEach { item(it) }
                after = page.last.takeIf { page.scanned >= ArchiveLimits.PAGE_ROWS }
            }
        }

        private suspend fun item(item: ArchiveExportItem) {
            currentCoroutineContext().ensureActive()
            val reactions = item.reactions.filter(RecordWriter::fits)
            val attachment = item.attachment
            val file = item.file
            val whole = RecordWriter.fits(item.message) && (attachment == null || RecordWriter.fits(attachment))
            if (!whole || (attachment != null) != (file != null)) {
                omitted++
                return
            }
            // The file opens before its message is written: one the vault no longer has is left out and counted
            // (protocol re-review M-2). A file that fails part way still stops the export, as it is half written.
            val input = file?.let { opened(it) }
            if (file != null && input == null) {
                omitted++
                return
            }
            omitted += item.reactions.size - reactions.size
            input.use {
                writer.write(item.message)
                reactions.forEach(writer::write)
                if (attachment != null && it != null) {
                    writer.write(attachment)
                    writeFile(writer, buffer, attachment, it) { n -> advance(n) }
                }
            }
            counts = counts.copy(
                messages = counts.messages + 1,
                reactions = counts.reactions + reactions.size,
                attachments = counts.attachments + if (attachment != null) 1 else 0,
                fileBytes = counts.fileBytes + (attachment?.byteSize ?: 0),
            )
            advance(1)
        }

        suspend fun watch() {
            var after: String? = ""
            while (after != null) {
                val page = store.watchPage(after, ArchiveLimits.PAGE_ROWS).orStop()
                val fitting = page.filter(RecordWriter::fits)
                omitted += page.size - fitting.size
                fitting.forEach(writer::write)
                counts = counts.copy(watch = counts.watch + fitting.size)
                after = page.lastOrNull()?.fingerprint?.takeIf { page.size >= ArchiveLimits.PAGE_ROWS }
            }
        }

        private fun advance(units: Long) {
            done += units
            progress(ArchiveProgress(done, total))
        }
    }

    /** The vault file, or null when the vault no longer has it; any other failure stops the export. */
    private suspend fun opened(file: ArchiveFileRef): InputStream? = when (val opened = store.openFile(file)) {
        is Outcome.Success -> opened.value
        is Outcome.Failure -> {
            if (opened.error.code != ErrorCode.STORAGE_NOT_FOUND) throw ArchiveStop(opened.error.code)
            null
        }
    }

    private suspend fun writeFile(
        writer: RecordWriter,
        buffer: ByteArray,
        attachment: ArchiveRecord.Attachment,
        input: InputStream,
        advanced: (Long) -> Unit,
    ) {
        val digest = MessageDigest.getInstance("SHA-256")
        var written = 0L
        while (true) {
            val n = readChunk(input, buffer)
            if (n <= 0) break
            written += n
            if (written > attachment.byteSize) throw ArchiveStop(ErrorCode.STORAGE_CORRUPT)
            digest.update(buffer, 0, n)
            val chunk = buffer.copyOf(n)
            try {
                writer.write(ArchiveRecord.Chunk(chunk))
            } finally {
                chunk.fill(0)
            }
            advanced(n.toLong())
            currentCoroutineContext().ensureActive()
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
        } catch (_: StreamingFileCipher.AuthenticationFailedException) {
            throw ArchiveStop(ErrorCode.STORAGE_CORRUPT)
        }
        return filled
    }
}

/**
 * What pass one found (ADR-082 item 5): shown to the person before anything is applied. [exporterKnown] is false when
 * the archive does not say which phone saved it; nothing in an archive proves who wrote it (security review M4).
 */
class ArchiveSummary(val exportedAt: Long, val counts: ArchiveRecord.End, val exporterKnown: Boolean) {
    override fun toString(): String = "ArchiveSummary(messages=${counts.messages})"
}

/**
 * An archive that passed pass one: its key, and its encrypted bytes staged where only this app can change them.
 * [close] zeroes the key and deletes the staged copy; the holder closes it after pass two, on cancel, and on lock.
 */
class CheckedArchive internal constructor(
    val summary: ArchiveSummary,
    internal val header: ArchiveHeader,
    internal val key: SecretBytes,
    internal val staging: ArchiveStaging,
) : Closeable {
    override fun close() {
        key.close()
        staging.delete()
    }

    override fun toString(): String = "CheckedArchive($summary)"
}

/** What pass two did: messages inserted, and messages already here (or not importable) left as they were. */
data class ArchiveReport(val imported: Long, val skipped: Long)

/**
 * Reads an archive in two passes (ADR-082 items 5 to 8). [check] reads the person's file once, copying its encrypted
 * bytes to [ArchiveStaging] as it validates all of them, and writes nothing else. [apply] then reads the staged copy,
 * which only this app can change, so it applies exactly the bytes that were checked; it merges them in bounded
 * transactions. The person's file is never decrypted to disk.
 */
class ArchiveImporter(private val store: ArchiveStore, private val clock: NookClock) {
    suspend fun check(
        passphrase: SecretBytes,
        length: Long?,
        open: () -> InputStream,
        staging: ArchiveStaging,
        progress: (ArchiveProgress) -> Unit = {},
    ): Outcome<CheckedArchive> {
        val identity = when (val read = store.identity()) {
            is Outcome.Failure -> return read
            is Outcome.Success -> read.value
        }
        // The staged copy is bounded by the free space found now, so an archive of unknown length cannot fill the disk.
        val budget = store.freeBytes() - FREE_MARGIN_BYTES
        if (budget <= 0 || (length != null && length > budget)) return failure(ErrorCode.STORAGE_FULL)
        staging.delete()
        var kept = false
        try {
            return checked(
                passphrase,
                length,
                open,
                staging,
                budget,
                identity,
                progress
            ).also { kept = it is Outcome.Success }
        } finally {
            // Whatever ends pass one without an archive (a failure, cancellation) leaves no staged copy behind.
            if (!kept) staging.delete()
        }
    }

    private suspend fun checked(
        passphrase: SecretBytes,
        length: Long?,
        open: () -> InputStream,
        staging: ArchiveStaging,
        budget: Long,
        identity: ArchiveIdentity,
        progress: (ArchiveProgress) -> Unit,
    ): Outcome<CheckedArchive> {
        var made: CheckedArchive? = null
        var result: Outcome<CheckedArchive>? = null
        try {
            result = made(open, passphrase, length, staging, budget, identity, progress) { made = it }
            return result
        } finally {
            // A close that fails after the archive was made (or a cancel) returns no archive: its key is zeroed here
            // (protocol re-review).
            if (result !is Outcome.Success) made?.close()
        }
    }

    @Suppress("LongParameterList")
    private suspend fun made(
        open: () -> InputStream,
        passphrase: SecretBytes,
        length: Long?,
        staging: ArchiveStaging,
        budget: Long,
        identity: ArchiveIdentity,
        progress: (ArchiveProgress) -> Unit,
        made: (CheckedArchive) -> Unit,
    ): Outcome<CheckedArchive> {
        return opened(open) { raw ->
            staging.create().use { copy ->
                val counting = Counting(Tee(raw, copy, budget), length, progress)
                val header = ArchiveHeader.read(counting).orStop()
                val key = ArchiveCipher.deriveKey(passphrase, header).orStop()
                var kept = false
                try {
                    val walker = ArchiveWalker(ArchiveCipher.decrypting(key, header, counting).orStop())
                    val end = walker.walk(Draining)
                    if (length != null && counting.count != length) throw ArchiveStop(ErrorCode.STORAGE_ARCHIVE_INVALID)
                    val exporter = walker.manifest.exporter
                    if (exporter.isNotEmpty() && hex(exporter) == identity.partnerHash) {
                        throw ArchiveStop(ErrorCode.STORAGE_ARCHIVE_FOREIGN)
                    }
                    val summary = ArchiveSummary(walker.manifest.exportedAt, end, exporter.isNotEmpty())
                    CheckedArchive(summary, header, key, staging).also {
                        kept = true
                        made(it)
                    }
                } finally {
                    // Only a returned archive keeps the key; it zeroes it on close.
                    if (!kept) key.close()
                }
            }
        }
    }

    suspend fun apply(archive: CheckedArchive, progress: (ArchiveProgress) -> Unit = {}): Outcome<ArchiveReport> {
        if (store.freeBytes() < archive.summary.counts.fileBytes + FREE_MARGIN_BYTES) {
            return failure(ErrorCode.STORAGE_FULL)
        }
        val now = clock.nowEpochMillis()
        return opened(archive.staging::open) { raw ->
            val counting = Counting(raw, null, progress)
            if (ArchiveHeader.read(counting).orStop() != archive.header) {
                throw ArchiveStop(ErrorCode.STORAGE_ARCHIVE_INVALID)
            }
            val visitor = Merging(store, now)
            try {
                ArchiveWalker(ArchiveCipher.decrypting(archive.key, archive.header, counting).orStop()).walk(visitor)
                visitor.finish()
            } finally {
                // Shredding must happen even when the work was cancelled.
                withContext(NonCancellable) { visitor.discardPending() }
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
     * Pass two (ADR-082 item 6): a file is written before its row, rows go in bounded batches, and a written file no
     * row came to hold (a message already here, an attachment identifier taken, a sticker met twice) is shredded.
     * A message whose identifier is dated more than a day after now is skipped: it would push this phone's own
     * identifiers into the future (protocol review H3, security review M1).
     */
    private class Merging(private val store: ArchiveStore, private val now: Long) : ArchiveVisitor {
        private val rows = ArrayList<ArchiveImportRow>(ArchiveLimits.PAGE_ROWS)
        private val watch = ArrayList<ArchiveRecord.Watch>(ArchiveLimits.PAGE_ROWS)

        /** Sticker hashes and attachment identifiers already pending in this batch (at most one batch's worth). */
        private val pendingStickers = HashSet<String>()
        private val pendingAttachments = HashSet<String>()
        private var bytes = 0L
        var imported = 0L
            private set
        var skipped = 0L
            private set

        override suspend fun item(item: ArchiveItem, file: InputStream?) {
            currentCoroutineContext().ensureActive()
            val attachment = item.attachment
            if (future(item.message.id) || (attachment != null && attachment.id in pendingAttachments)) {
                skipped++
                return
            }
            val sticker = attachment?.takeIf { it.kind == ArchiveKind.Sticker }?.let { hex(it.contentHash) }
            // A full batch commits before this item's file is written, so a written file is always in [rows].
            val size = rowBytes(item)
            if (rows.isNotEmpty() && bytes + size > ArchiveLimits.BATCH_BYTES) flush()
            val presence = presence(item, sticker)
            if (presence == ArchivePresence.Present) {
                skipped++
                return
            }
            val source = file.takeIf { presence == ArchivePresence.Absent }
            val written = source?.let { store.writeFile(item, it).orStop() }
            if (source != null && written == null) {
                skipped++
                return
            }
            rows += ArchiveImportRow(item, written)
            attachment?.let { pendingAttachments += it.id }
            sticker?.let { pendingStickers += it }
            bytes += size
            if (rows.size >= ArchiveLimits.PAGE_ROWS) flush()
        }

        /** An upper bound on the bytes a row adds to its transaction. */
        private fun rowBytes(item: ArchiveItem): Long {
            val body = (item.message.body?.length ?: 0).toLong() * UTF8_MAX
            return ROW_OVERHEAD + body + (item.attachment?.thumbnail?.size ?: 0)
        }

        /** Dated more than a day ahead, or not a readable identifier (the walker already refuses those). */
        private fun future(id: String): Boolean =
            (TimeSortableId.parse(id) as? Outcome.Success)?.value?.epochMillis
                ?.let { it > now + FUTURE_SKEW_MILLIS } != false

        /** A sticker whose file an earlier row of this batch writes is held, unless its message is here already. */
        private suspend fun presence(item: ArchiveItem, sticker: String?): ArchivePresence {
            val found = store.presence(item).orStop()
            return if (sticker != null && sticker in pendingStickers && found == ArchivePresence.Absent) {
                ArchivePresence.FileHeld
            } else {
                found
            }
        }

        override suspend fun watch(record: ArchiveRecord.Watch) {
            watch += record
            if (watch.size >= ArchiveLimits.PAGE_ROWS) flushWatch()
        }

        suspend fun finish() {
            flush()
            flushWatch()
        }

        /** The files of a batch that never committed; called in every exit. */
        suspend fun discardPending() {
            val pending = rows.toList()
            rows.clear()
            pending.forEach { row -> row.file?.let { store.discard(it) } }
        }

        private suspend fun flush() {
            if (rows.isEmpty()) return
            val batch = rows.toList()
            // Not cancellable: a transaction that commits must also clear [rows], or the cleanup would shred files
            // that committed rows hold.
            val result = withContext(NonCancellable) {
                store.importRows(batch).also { if (it is Outcome.Success) rows.clear() }
            }.orStop()
            pendingStickers.clear()
            pendingAttachments.clear()
            bytes = 0
            batch.forEach { row ->
                val inserted = row.item.message.id in result.inserted
                if (inserted) imported++ else skipped++
                if (!inserted) row.file?.let { withContext(NonCancellable) { store.discard(it) } }
            }
            result.unused.forEach { withContext(NonCancellable) { store.discard(it) } }
        }

        private suspend fun flushWatch() {
            if (watch.isEmpty()) return
            store.importWatch(watch.toList()).orStop()
            watch.clear()
        }
    }

    /** Copies every byte read from [input] to [copy] (pass one's staging), at most [budget] bytes (STORAGE_FULL). */
    private class Tee(
        input: InputStream,
        private val copy: OutputStream,
        private val budget: Long
    ) : FilterInputStream(input) {
        private var copied = 0L

        override fun read(): Int = super.read().also {
            if (it >= 0) {
                spend(1)
                copy.write(it)
            }
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also {
            if (it > 0) {
                spend(it.toLong())
                copy.write(b, off, it)
            }
        }

        private fun spend(n: Long) {
            copied += n
            if (copied > budget) throw ArchiveStop(ErrorCode.STORAGE_FULL)
        }

        /** Skipped bytes are read, so the copy stays whole. */
        override fun skip(n: Long): Long {
            val scratch = ByteArray(minOf(n, SKIP_BUFFER.toLong()).toInt().coerceAtLeast(1))
            var skipped = 0L
            while (skipped < n) {
                val got = read(scratch, 0, minOf(scratch.size.toLong(), n - skipped).toInt())
                if (got < 0) break
                skipped += got
            }
            return skipped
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

        override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also {
            if (it > 0) advance(it.toLong())
        }

        override fun skip(n: Long): Long = super.skip(n).also { advance(it) }

        private fun advance(n: Long) {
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
        const val SKIP_BUFFER = 8 * 1024
        const val FUTURE_SKEW_MILLIS = 24L * 60 * 60 * 1000
    }
}

/** Lowercase hex, as identity hashes are stored (Identity.toHex). */
internal fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }

private const val BYTE_MASK = 0xFF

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
