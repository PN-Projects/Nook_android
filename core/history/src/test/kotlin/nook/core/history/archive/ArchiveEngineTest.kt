package nook.core.history.archive

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import nook.core.common.error.ErrorCode
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.archive.ArchiveCipher
import nook.core.crypto.archive.ArchiveHeader
import nook.core.testing.SeededRandomSource
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Export, check and apply end to end over an in-memory store (ADR-082 items 2 and 4 to 8). */
class ArchiveEngineTest {
    private val clock = object : NookClock {
        override fun nowEpochMillis() = 1_800_000_000_000
        override fun monotonicNanos() = 0L
        override fun bootElapsedMillis() = 0L
    }
    private val passphrase = "a long enough passphrase"

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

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
        var writes = 0
        var discarded = 0

        override suspend fun identity() = Outcome.Success(ArchiveIdentity(exporter, partnerHash))
        override suspend fun totals() = Outcome.Success(
            ArchiveTotals(items.size.toLong(), items.values.sumOf { it.attachment?.byteSize ?: 0 }),
        )
        override suspend fun exportPage(after: String, limit: Int) =
            Outcome.Success(items.tailMap(after + "\u0000").values.take(limit))
        override suspend fun watchPage(after: String, limit: Int) =
            Outcome.Success(watch.tailMap(after + "\u0000").values.take(limit))
        override suspend fun openFile(file: ArchiveFileRef): Outcome<InputStream> =
            files[file.fileName]?.let { Outcome.Success(ByteArrayInputStream(it)) } ?: failure(ErrorCode.STORAGE_NOT_FOUND)
        override suspend fun presence(item: ArchiveItem) = Outcome.Success(
            when {
                item.message.id in items -> ArchivePresence.Present
                item.attachment?.let { it.kind == ArchiveKind.Sticker && hex(it.contentHash) in held } == true -> ArchivePresence.FileHeld
                else -> ArchivePresence.Absent
            },
        )
        override suspend fun writeFile(item: ArchiveItem, source: InputStream): Outcome<ArchiveWrittenFile> {
            writes++
            val bytes = source.readBytes()
            val name = "f$writes"
            files[name] = bytes
            return Outcome.Success(ArchiveWrittenFile(item.attachment!!.id, name, bytes.size.toLong(), ByteArray(4)))
        }
        override suspend fun importRows(rows: List<ArchiveImportRow>): Outcome<Set<String>> {
            writes++
            val inserted = rows.filter { it.item.message.id !in items }
            inserted.forEach { row ->
                val file = row.file?.let { ArchiveFileRef(it.fileId, it.fileName, it.wrappedKey) }
                items[row.item.message.id] = ArchiveExportItem(row.item.message, row.item.reactions, row.item.attachment, file)
                row.item.attachment?.takeIf { it.kind == ArchiveKind.Sticker }?.let { held += hex(it.contentHash) }
            }
            return Outcome.Success(inserted.map { it.item.message.id }.toSet())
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

    /** A history of [count] messages: text, a 200 KB photo every 50th, a sticker every 97th (one file, many uses). */
    private fun source(count: Int): MemoryStore = MemoryStore().apply {
        val sticker = ByteArray(3_000) { (it * 7).toByte() }
        files["sticker"] = sticker
        for (n in 1..count) {
            val base = ArchiveRecord.Message(
                id = id(n), outgoing = n % 3 == 0, kind = ArchiveKind.Text, body = "message $n", replyTo = null,
                read = n % 2 == 0, createdAt = n.toLong(), sentAt = n.toLong(), deliveredAt = null, readAt = null,
                edited = false, editedAt = null, captureProtected = false, attachmentId = null,
            )
            val reactions = if (n % 10 == 0) listOf(ArchiveRecord.Reaction(true, "\u2764", 5)) else emptyList()
            items[id(n)] = when {
                n % 50 == 0 -> {
                    val bytes = ByteArray(200_000 + n) { (it xor n).toByte() }
                    files["p$n"] = bytes
                    val record = ArchiveRecord.Attachment(id(n), ArchiveKind.Photo, "p$n.jpg", bytes.size.toLong(),
                        "image/jpeg", sha(bytes), byteArrayOf(9), 4, 3, null, n.toLong(), false)
                    ArchiveExportItem(base.copy(kind = ArchiveKind.Photo, body = null, attachmentId = id(n)), reactions,
                        record, ArchiveFileRef(id(n), "p$n", ByteArray(4)))
                }
                n % 97 == 0 -> {
                    val record = ArchiveRecord.Attachment(id(n), ArchiveKind.Sticker, null, sticker.size.toLong(),
                        "image/webp", sha(sticker), null, 512, 512, 0, n.toLong(), false, frames = 1)
                    ArchiveExportItem(base.copy(kind = ArchiveKind.Sticker, body = null, attachmentId = id(n)), reactions,
                        record, ArchiveFileRef("sticker-x", "sticker", ByteArray(4)))
                }
                else -> ArchiveExportItem(base, reactions, null, null)
            }
        }
        watch["film"] = ArchiveRecord.Watch("film", "A film", 1000, 9000, 5, "en", null)
    }

    private fun export(store: MemoryStore, text: String = passphrase, seed: Long = 1): ByteArray = runBlocking {
        val out = ByteArrayOutputStream()
        val end = ArchiveCipher.passphrase(text).value().use {
            ArchiveExporter(store, SeededRandomSource(seed), clock).export(it, out).value()
        }
        assertEquals(store.items.size.toLong(), end.messages)
        out.toByteArray()
    }

    private fun check(store: MemoryStore, file: ByteArray, text: String = passphrase): Outcome<CheckedArchive> = runBlocking {
        ArchiveCipher.passphrase(text).value().use {
            ArchiveImporter(store).check(it, file.size.toLong(), { ByteArrayInputStream(file) })
        }
    }

    private fun apply(store: MemoryStore, archive: CheckedArchive, file: ByteArray) = runBlocking {
        ArchiveImporter(store).apply(archive, file.size.toLong(), { ByteArrayInputStream(file) })
    }

    private fun <T> Outcome<T>.value(): T = (this as Outcome.Success).value
    private fun Outcome<*>.code(): ErrorCode = (this as Outcome.Failure).error.code

    @Test
    fun `an exported history imports whole into an empty phone, and a second import changes nothing`() {
        val from = source(500)
        val file = export(from)
        val into = MemoryStore()
        val checked = check(into, file).value()
        assertEquals(0, into.writes)
        assertEquals(500L, checked.summary.counts.messages)
        assertEquals(clock.nowEpochMillis(), checked.summary.exportedAt)

        val report = checked.use { apply(into, it, file).value() }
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
        assertEquals(from.watch, into.watch)

        // Merge only: the same archive again skips everything and writes no file.
        val filesBefore = into.files.size
        val again = check(into, file).value().use { apply(into, it, file).value() }
        assertEquals(ArchiveReport(imported = 0, skipped = 500), again)
        assertEquals(filesBefore, into.files.size)
    }

    @Test
    fun `a wrong passphrase, a changed byte or a cut file is refused and nothing is written`() {
        val file = export(source(120))
        val into = MemoryStore()
        assertEquals(ErrorCode.STORAGE_ARCHIVE_UNREADABLE, check(into, file, "a long enough passphrasE").code())
        val random = java.util.Random(9)
        repeat(12) {
            val at = ArchiveHeader.SIZE + random.nextInt(file.size - ArchiveHeader.SIZE)
            val damaged = file.copyOf().also { it[at] = (it[at] + 1).toByte() }
            assertEquals(ErrorCode.STORAGE_ARCHIVE_UNREADABLE, check(into, damaged).code())
        }
        listOf(ArchiveHeader.SIZE - 1, ArchiveHeader.SIZE + 10, file.size / 2, file.size - 1).forEach { size ->
            val code = check(into, file.copyOf(size)).code()
            assertTrue("$size: $code", code == ErrorCode.STORAGE_ARCHIVE_UNREADABLE || code == ErrorCode.STORAGE_ARCHIVE_INVALID)
        }
        assertEquals(ErrorCode.STORAGE_ARCHIVE_INVALID, check(into, "not an archive at all, just text".toByteArray()).code())
        assertEquals(0, into.writes)
        assertTrue(into.items.isEmpty())
    }

    @Test
    fun `the partner's own archive is refused`() {
        val file = export(source(3))
        val partnerOfExporter = MemoryStore(partnerHash = ByteArray(32) { 1 }.joinToString("") { "%02x".format(it) })
        assertEquals(ErrorCode.STORAGE_ARCHIVE_FOREIGN, check(partnerOfExporter, file).code())
    }

    @Test
    fun `apply refuses without room, and a different file between the passes is caught before any write`() {
        val file = export(source(60))
        val into = MemoryStore(free = 1_000)
        check(into, file).value().use { assertEquals(ErrorCode.STORAGE_FULL, apply(into, it, file).code()) }

        val roomy = MemoryStore()
        val other = export(source(60), seed = 2)
        check(roomy, file).value().use { checked ->
            // Same length, another archive (its own salt): the pinned header differs.
            assertEquals(file.size, other.size)
            assertEquals(ErrorCode.STORAGE_ARCHIVE_INVALID, apply(roomy, checked, other).code())
            assertEquals(ErrorCode.STORAGE_ARCHIVE_INVALID, apply(roomy, checked, file + 0).code())
        }
        assertEquals(0, roomy.writes)
    }

    @Test
    fun `a sticker already in the library is not written again`() {
        val from = source(97)
        val file = export(from)
        val into = MemoryStore().apply { held += hex(sha(from.files.getValue("sticker"))) }
        check(into, file).value().use { apply(into, it, file).value() }
        assertEquals(1, into.files.size) // the photo; the sticker's file was held already
        assertEquals(97, into.items.size)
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
}
