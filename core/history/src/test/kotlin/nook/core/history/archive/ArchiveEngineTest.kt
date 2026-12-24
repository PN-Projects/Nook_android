package nook.core.history.archive

import kotlinx.coroutines.runBlocking
import nook.core.common.error.ErrorCode
import nook.core.common.id.TimeSortableId
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.archive.ArchiveCipher
import nook.core.crypto.archive.ArchiveHeader
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** Export, check and apply end to end over an in-memory store (ADR-082 items 2 and 4 to 8). */
class ArchiveEngineTest {
    private val now = 1_800_000_000_000
    private val clock = object : NookClock {
        override fun nowEpochMillis() = now
        override fun monotonicNanos() = 0L
        override fun bootElapsedMillis() = 0L
    }
    private val passphrase = "a long enough passphrase"

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    /** The staged copy in memory; [tamper] changes it between the passes. */
    private class MemoryStaging : ArchiveStaging {
        var bytes: ByteArray? = null

        override fun create(): OutputStream = object : ByteArrayOutputStream() {
            override fun close() {
                bytes = toByteArray()
            }
        }

        override fun open(): InputStream = ByteArrayInputStream(bytes ?: throw java.io.FileNotFoundException())

        override fun delete() {
            bytes = null
        }
    }

    /** Holds rows as records; files as plaintext bytes. Counts every write, so a check pass can prove it wrote none. */
    private class MemoryStore(
        val exporter: ByteArray = ByteArray(32) { 1 },
        val partnerHash: String? = null,
        var free: Long = Long.MAX_VALUE,
    ) : ArchiveStore {
        val items = sortedMapOf<String, ArchiveExportItem>()
        val files = mutableMapOf<String, ByteArray>()
        val watch = sortedMapOf<String, ArchiveRecord.Watch>()
        val held = mutableSetOf<String>()
        val attachmentIds = mutableSetOf<String>()

        /** Rows the store reads but cannot export (as Room's mapping drops a sticker without its library row). */
        val dropped = mutableSetOf<String>()

        /** Attachments whose bytes the store refuses (a sticker that is not a WebP of its recorded shape). */
        val unusable = mutableSetOf<String>()
        var writes = 0
        var discarded = 0

        override suspend fun identity() = Outcome.Success(ArchiveIdentity(exporter, partnerHash))
        override suspend fun totals() = Outcome.Success(
            ArchiveTotals(items.size.toLong(), items.values.sumOf { it.attachment?.byteSize ?: 0 }),
        )
        override suspend fun exportPage(after: String, limit: Int): Outcome<ArchiveExportPage> {
            val rows = items.tailMap(after + "\u0000").values.take(limit)
            return Outcome.Success(
                ArchiveExportPage(rows.filter { it.message.id !in dropped }, rows.size, rows.lastOrNull()?.message?.id),
            )
        }
        override suspend fun watchPage(after: String, limit: Int) =
            Outcome.Success(watch.tailMap(after + "\u0000").values.take(limit))
        override suspend fun openFile(file: ArchiveFileRef): Outcome<InputStream> =
            files[file.fileName]?.let { Outcome.Success(ByteArrayInputStream(it)) }
                ?: failure(ErrorCode.STORAGE_NOT_FOUND)
        override suspend fun presence(item: ArchiveItem) = Outcome.Success(
            when {
                item.message.id in items || item.attachment?.id in attachmentIds -> ArchivePresence.Present
                item.attachment?.let {
                    it.kind == ArchiveKind.Sticker && hex(it.contentHash) in held
                } == true -> ArchivePresence.FileHeld
                else -> ArchivePresence.Absent
            },
        )
        override suspend fun writeFile(item: ArchiveItem, source: InputStream): Outcome<ArchiveWrittenFile?> {
            writes++
            val bytes = source.readBytes()
            if (item.attachment?.id in unusable) return Outcome.Success(null)
            val name = "f$writes"
            files[name] = bytes
            return Outcome.Success(ArchiveWrittenFile(item.attachment!!.id, name, bytes.size.toLong(), ByteArray(4)))
        }
        override suspend fun importRows(rows: List<ArchiveImportRow>): Outcome<ArchiveImported> {
            writes++
            val unused = mutableListOf<ArchiveWrittenFile>()
            val inserted = rows.filter { row ->
                val attachment = row.item.attachment
                row.item.message.id !in items && (attachment == null || attachmentIds.add(attachment.id))
            }
            inserted.forEach { row ->
                val file = row.file?.let { ArchiveFileRef(it.fileId, it.fileName, it.wrappedKey) }
                items[row.item.message.id] =
                    ArchiveExportItem(row.item.message, row.item.reactions, row.item.attachment, file)
                row.item.attachment?.takeIf { it.kind == ArchiveKind.Sticker }?.let {
                    if (!held.add(hex(it.contentHash))) row.file?.let(unused::add)
                }
            }
            return Outcome.Success(ArchiveImported(inserted.map { it.item.message.id }.toSet(), unused))
        }
        override suspend fun discard(file: ArchiveWrittenFile) {
            discarded++
            files.remove(file.fileName)
        }
        override suspend fun importWatch(rows: List<ArchiveRecord.Watch>): Outcome<Unit> {
            writes++
            rows.forEach { watch.putIfAbsent(it.fingerprint, it) }
            return Outcome.Success(Unit)
        }
        override suspend fun freeBytes() = free

        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    }

    private fun id(n: Int) = "01HZX" + n.toString().padStart(21, '0')

    /** A sent attachment's identifier: 32 lowercase hex characters (protocol review C1). */
    private fun hexId(n: Int) = n.toString(16).padStart(32, '0')

    private fun text(id: String, n: Int) = ArchiveRecord.Message(
        id = id, outgoing = n % 3 == 0, kind = ArchiveKind.Text, body = "message $n", replyTo = null,
        read = n % 2 == 0, createdAt = n.toLong(), sentAt = n.toLong(), deliveredAt = null, readAt = null,
        edited = false, editedAt = null, captureProtected = false, attachmentId = null,
    )

    /**
     * A history of [count] messages: text, a 200 KB photo every 50th (sent ones with hex attachment identifiers), a
     * sticker every 97th (one file, many uses).
     */
    private fun source(count: Int): MemoryStore = MemoryStore().apply {
        val sticker = ByteArray(3_000) { (it * 7).toByte() }
        files["sticker"] = sticker
        for (n in 1..count) {
            val base = text(id(n), n)
            val reactions = if (n % 10 == 0) listOf(ArchiveRecord.Reaction(true, "\u2764", 5)) else emptyList()
            items[id(n)] = when {
                n % 50 == 0 -> {
                    val bytes = ByteArray(200_000 + n) { (it xor n).toByte() }
                    files["p$n"] = bytes
                    val attachmentId = if (n % 100 == 0) hexId(n) else id(n)
                    val record = ArchiveRecord.Attachment(
                        attachmentId, ArchiveKind.Photo, "p$n.jpg", bytes.size.toLong(),
                        "image/jpeg", sha(bytes), byteArrayOf(9), 4, 3, null, n.toLong(), false
                    )
                    ArchiveExportItem(
                        base.copy(kind = ArchiveKind.Photo, body = null, attachmentId = attachmentId),
                        reactions, record, ArchiveFileRef(attachmentId, "p$n", ByteArray(4))
                    )
                }
                n % 97 == 0 -> {
                    val record = ArchiveRecord.Attachment(
                        id(n), ArchiveKind.Sticker, null, sticker.size.toLong(),
                        "image/webp", sha(sticker), null, 512, 512, 0, n.toLong(), false, frames = 1
                    )
                    ArchiveExportItem(
                        base.copy(kind = ArchiveKind.Sticker, body = null, attachmentId = id(n)), reactions,
                        record, ArchiveFileRef("sticker-x", "sticker", ByteArray(4))
                    )
                }
                else -> ArchiveExportItem(base, reactions, null, null)
            }
        }
        watch["film"] = ArchiveRecord.Watch("film", "A film", 1000, 9000, 5, "en", null)
    }

    private fun exportResult(store: MemoryStore, text: String = passphrase, seed: Long = 1) = runBlocking {
        val out = ByteArrayOutputStream()
        val result = ArchiveCipher.passphrase(text).value().use {
            ArchiveExporter(store, SeededRandomSource(seed), clock).export(it, out).value()
        }
        result to out.toByteArray()
    }

    private fun export(store: MemoryStore, text: String = passphrase, seed: Long = 1): ByteArray {
        val (result, file) = exportResult(store, text, seed)
        assertEquals(store.items.size.toLong(), result.counts.messages)
        assertEquals(0L, result.omitted)
        return file
    }

    private fun check(
        store: MemoryStore,
        file: ByteArray,
        text: String = passphrase,
        staging: MemoryStaging = MemoryStaging(),
    ): Outcome<CheckedArchive> = runBlocking {
        ArchiveCipher.passphrase(text).value().use {
            ArchiveImporter(store, clock).check(it, file.size.toLong(), { ByteArrayInputStream(file) }, staging)
        }
    }

    private fun apply(store: MemoryStore, archive: CheckedArchive) = runBlocking {
        ArchiveImporter(
            store,
            clock
        ).apply(archive)
    }

    private fun <T> Outcome<T>.value(): T = (this as Outcome.Success).value
    private fun Outcome<*>.code(): ErrorCode = (this as Outcome.Failure).error.code

    @Test
    fun `an exported history imports whole into an empty phone, and a second import changes nothing`() {
        val from = source(500)
        val file = export(from)
        val into = MemoryStore()
        val staging = MemoryStaging()
        val checked = check(into, file, staging = staging).value()
        assertEquals(0, into.writes)
        assertArrayEquals(file, staging.bytes)
        assertEquals(500L, checked.summary.counts.messages)
        assertEquals(now, checked.summary.exportedAt)
        assertTrue(checked.summary.exporterKnown)

        val report = checked.use { apply(into, it).value() }
        assertNull("closing deletes the staged copy", staging.bytes)
        assertEquals(ArchiveReport(imported = 500, skipped = 0), report)
        assertEquals(from.items.keys, into.items.keys)
        from.items.forEach { (key, item) ->
            val copy = into.items.getValue(key)
            assertEquals(item.message, copy.message)
            assertEquals(item.reactions, copy.reactions)
            // A sticker met again after its file arrived is held already, so only the first copy carries a file.
            val mine = copy.file
            if (item.file != null && mine != null) {
                assertArrayEquals(from.files.getValue(item.file.fileName), into.files.getValue(mine.fileName))
            }
        }
        // Ten photos and one sticker file: the sticker's second use in the same batch wrote nothing.
        assertEquals(11, into.files.size)
        assertEquals(from.watch, into.watch)

        // Merge only: the same archive again skips everything and writes no file.
        val again = check(into, file).value().use { apply(into, it).value() }
        assertEquals(ArchiveReport(imported = 0, skipped = 500), again)
        assertEquals(11, into.files.size)
    }

    @Test
    fun `paging continues past rows the store could not export, at every page boundary`() {
        for (count in listOf(0, 199, 200, 201, 400, 401)) {
            val from = source(count)
            // A whole page of unexportable rows, then a few more around the next boundary.
            from.dropped += (1..minOf(count, 200)).map(::id)
            from.dropped += (395..405).filter { it <= count }.map(::id)
            val (result, file) = exportResult(from)
            val expected = (count - from.dropped.size).toLong()
            assertEquals("$count", expected, result.counts.messages)
            assertEquals("$count", from.dropped.size.toLong(), result.omitted)
            val into = MemoryStore()
            check(into, file).value().use { apply(into, it).value() }
            assertEquals("$count", from.items.keys - from.dropped, into.items.keys)
        }
    }

    @Test
    fun `rows the format cannot hold are left out and counted, never written for the importer to refuse`() {
        val from = source(30).apply {
            // An empty reaction (security review H3) and a message longer than the format allows.
            items[id(5)] = items.getValue(id(5)).let {
                ArchiveExportItem(it.message, listOf(ArchiveRecord.Reaction(false, "", 7)), null, null)
            }
            items[id(6)] = ArchiveExportItem(
                text(id(6), 6).copy(body = "x".repeat(ArchiveLimits.MAX_BODY_BYTES + 1)), emptyList(), null, null,
            )
        }
        val (result, file) = exportResult(from)
        assertEquals(29L, result.counts.messages)
        assertEquals(2L, result.omitted)
        val into = MemoryStore()
        check(into, file).value().use { apply(into, it).value() }
        assertEquals(29, into.items.size)
        assertTrue(into.items.getValue(id(5)).reactions.isEmpty())
        assertFalse(id(6) in into.items)
    }

    @Test
    fun `a wrong passphrase, a changed byte or a cut file is refused, nothing is written and nothing stays staged`() {
        val file = export(source(120))
        val into = MemoryStore()
        val staging = MemoryStaging()
        assertEquals(
            ErrorCode.STORAGE_ARCHIVE_UNREADABLE,
            check(into, file, "a long enough passphrasE", staging).code()
        )
        val random = java.util.Random(9)
        repeat(12) {
            val at = ArchiveHeader.SIZE + random.nextInt(file.size - ArchiveHeader.SIZE)
            val damaged = file.copyOf().also { it[at] = (it[at] + 1).toByte() }
            assertEquals(ErrorCode.STORAGE_ARCHIVE_UNREADABLE, check(into, damaged, staging = staging).code())
        }
        listOf(ArchiveHeader.SIZE - 1, ArchiveHeader.SIZE + 10, file.size / 2, file.size - 1).forEach { size ->
            val code = check(into, file.copyOf(size), staging = staging).code()
            assertTrue(
                "$size: $code",
                code == ErrorCode.STORAGE_ARCHIVE_UNREADABLE || code == ErrorCode.STORAGE_ARCHIVE_INVALID
            )
        }
        assertEquals(
            ErrorCode.STORAGE_ARCHIVE_INVALID,
            check(into, "not an archive at all, just text".toByteArray()).code()
        )
        assertEquals(0, into.writes)
        assertNull(staging.bytes)
        assertTrue(into.items.isEmpty())
    }

    @Test
    fun `the partner's own archive is refused`() {
        val file = export(source(3))
        val partnerOfExporter = MemoryStore(partnerHash = ByteArray(32) { 1 }.joinToString("") { "%02x".format(it) })
        assertEquals(ErrorCode.STORAGE_ARCHIVE_FOREIGN, check(partnerOfExporter, file).code())
    }

    @Test
    fun `an archive without an exporter is checked but flagged as of unknown origin`() {
        val file = export(
            MemoryStore(
                exporter = ByteArray(0)
            ).apply { items[id(1)] = ArchiveExportItem(text(id(1), 1), emptyList(), null, null) }
        )
        check(MemoryStore(), file).value().use { assertFalse(it.summary.exporterKnown) }
    }

    @Test
    fun `no room refuses before staging or applying, and a staged copy changed between the passes is caught`() {
        val file = export(source(60))
        assertEquals(ErrorCode.STORAGE_FULL, check(MemoryStore(free = 1_000), file).code())

        val into = MemoryStore()
        check(into, file).value().use {
            into.free = 1_000
            assertEquals(ErrorCode.STORAGE_FULL, apply(into, it).code())
        }

        val roomy = MemoryStore()
        val staging = MemoryStaging()
        check(roomy, file, staging = staging).value().use { checked ->
            staging.bytes = export(source(60), seed = 2)
            assertEquals(ErrorCode.STORAGE_ARCHIVE_INVALID, apply(roomy, checked).code())
        }
        assertEquals(0, roomy.writes)
    }

    @Test
    fun `a sticker already in the library is not written again`() {
        val from = source(97)
        val file = export(from)
        val into = MemoryStore().apply { held += hex(sha(from.files.getValue("sticker"))) }
        check(into, file).value().use { apply(into, it).value() }
        assertEquals(1, into.files.size) // the photo; the sticker's file was held already
        assertEquals(97, into.items.size)
    }

    @Test
    fun `a message whose attachment identifier is taken is skipped and its file shredded`() {
        val from = source(100)
        val file = export(from)
        val into = MemoryStore().apply { attachmentIds += id(50) }
        val report = check(into, file).value().use { apply(into, it).value() }
        assertEquals(ArchiveReport(imported = 99, skipped = 1), report)
        assertFalse(id(50) in into.items)
        assertEquals(2, into.files.size) // photo 100 and the sticker; photo 50 was never written
    }

    @Test
    fun `a message dated far in the future is skipped`() {
        val future = TimeSortableId((now + 2L * 24 * 60 * 60 * 1000) shl 16, 1).toString()
        val near = TimeSortableId((now + 60_000) shl 16, 1).toString()
        val from = source(3).apply {
            items[near] = ArchiveExportItem(text(near, 4), emptyList(), null, null)
            items[future] = ArchiveExportItem(text(future, 5), emptyList(), null, null)
        }
        val file = export(from)
        val into = MemoryStore()
        val report = check(into, file).value().use { apply(into, it).value() }
        assertEquals(ArchiveReport(imported = 4, skipped = 1), report)
        assertFalse(future in into.items)
    }

    @Test
    fun `a vault file that is gone leaves its message out of the export, counted`() {
        val from = source(100).apply { files.remove("p50") }
        val (result, file) = exportResult(from)
        assertEquals(99L, result.counts.messages)
        assertEquals(1L, result.omitted)
        val into = MemoryStore()
        check(into, file).value().use { apply(into, it).value() }
        assertFalse(id(50) in into.items)
        assertTrue(id(100) in into.items)
    }

    @Test
    fun `an attachment whose bytes the store refuses is skipped, with nothing written`() {
        val file = export(source(100))
        val into = MemoryStore().apply { unusable += id(97) }
        val report = check(into, file).value().use { apply(into, it).value() }
        assertEquals(ArchiveReport(imported = 99, skipped = 1), report)
        assertFalse(id(97) in into.items)
        assertEquals(2, into.files.size) // the two photos
    }

    @Test
    fun `a check cancelled part way leaves no staged copy`() {
        val file = export(source(60))
        val staging = MemoryStaging()
        val cancelling = object : InputStream() {
            private val inner = ByteArrayInputStream(file)
            private var read = 0
            override fun read(): Int = inner.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (read > file.size / 2) throw kotlinx.coroutines.CancellationException("cancelled")
                return inner.read(b, off, len).also { if (it > 0) read += it }
            }
        }
        val thrown = runCatching {
            runBlocking {
                ArchiveCipher.passphrase(passphrase).value().use {
                    ArchiveImporter(MemoryStore(), clock).check(it, file.size.toLong(), { cancelling }, staging)
                }
            }
        }.exceptionOrNull()
        assertTrue("the check did not stop", thrown != null)
        assertNull(staging.bytes)
    }

    @Test
    fun `a damaged vault file stops the export`() {
        val from = source(50).apply { files["p50"] = files.getValue("p50").copyOf().also { it[0] = 1 } }
        val outcome = runBlocking {
            ArchiveCipher.passphrase(passphrase).value().use {
                ArchiveExporter(from, SeededRandomSource(1), clock).export(it, ByteArrayOutputStream())
            }
        }
        assertEquals(ErrorCode.STORAGE_CORRUPT, outcome.code())
    }

    @Test
    fun `imported rows are clamped to now and keep no edit time`() {
        val record = text(id(1), 1).copy(
            createdAt = now + 10,
            sentAt = now + 20,
            deliveredAt = now + 30,
            readAt = now + 40,
            edited = true,
            editedAt = now + 50,
        )
        val row = ArchiveRows.messageEntity(record, now)
        assertEquals(now, row.createdAt)
        assertEquals(now, row.sentAt)
        assertEquals(now, row.deliveredAt)
        assertEquals(now, row.readAt)
        assertTrue(row.edited)
        assertNull(row.editedAt)
        val item = ArchiveItem(record, emptyList(), null)
        assertEquals(now, ArchiveRows.reactionEntity(item, ArchiveRecord.Reaction(true, "\u2764", now + 5), now).time)
    }
}
