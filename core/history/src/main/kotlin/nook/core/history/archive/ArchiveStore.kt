package nook.core.history.archive

import nook.core.common.result.Outcome
import java.io.InputStream

/** A file in the vault: the identifier its encryption is bound to, its name and its sealed key. */
class ArchiveFileRef(val fileId: String, val fileName: String, wrappedKey: ByteArray) {
    val wrappedKey: ByteArray = wrappedKey.copyOf()
    override fun toString(): String = "ArchiveFileRef(redacted)"
}

/** One message to export, with its reactions and, for media, its attachment and the vault file holding it. */
class ArchiveExportItem(
    val message: ArchiveRecord.Message,
    val reactions: List<ArchiveRecord.Reaction>,
    val attachment: ArchiveRecord.Attachment?,
    val file: ArchiveFileRef?,
) {
    override fun toString(): String = "ArchiveExportItem(${message.kind})"
}

/** Who this phone is, for the Manifest, and who its partner is, for the foreign-archive check (ADR-082 item 8). */
class ArchiveIdentity(exporter: ByteArray, val partnerHash: String?) {
    val exporter: ByteArray = exporter.copyOf()
    override fun toString(): String = "ArchiveIdentity(redacted)"
}

/** What an import found already here for one message. */
enum class ArchivePresence {
    /** Neither the message nor its attachment is here: import both, writing the file. */
    Absent,

    /** The message is absent and the file is already held (a sticker in the library): import without writing it. */
    FileHeld,

    /** The message (or its attachment identifier) is already here: skip it with everything that belongs to it. */
    Present,
}

/** A file an import wrote to the vault, not yet referenced by a row. */
class ArchiveWrittenFile(val fileId: String, val fileName: String, val byteSize: Long, wrappedKey: ByteArray) {
    val wrappedKey: ByteArray = wrappedKey.copyOf()
    override fun toString(): String = "ArchiveWrittenFile(redacted)"
}

/** One message an import inserts, with what belongs to it. */
class ArchiveImportRow(val item: ArchiveItem, val file: ArchiveWrittenFile?) {
    override fun toString(): String = "ArchiveImportRow(${item.message.kind})"
}

/**
 * One export read: the items to write and the database page they came from. [scanned] and [last] describe the rows
 * read, before any was left out, so paging never ends early or skips (protocol review M1).
 */
class ArchiveExportPage(val items: List<ArchiveExportItem>, val scanned: Int, val last: String?)

/** What one import transaction did: the messages it inserted, and written files no row came to hold (to shred). */
class ArchiveImported(val inserted: Set<String>, val unused: List<ArchiveWrittenFile>)

/**
 * Where pass one keeps the archive's encrypted bytes while it checks them, so pass two reads exactly what was checked
 * (ADR-082 item 5, security review H2): a private, never backed up file, still encrypted under the archive key.
 */
interface ArchiveStaging {
    fun create(): java.io.OutputStream

    fun open(): InputStream

    /** Deletes the staged copy; nothing when there is none. */
    fun delete()
}

/** [ArchiveStaging] in one private file. */
class FileArchiveStaging(private val file: java.io.File) : ArchiveStaging {
    override fun create(): java.io.OutputStream {
        file.parentFile?.mkdirs()
        return java.io.FileOutputStream(file)
    }

    override fun open(): InputStream = java.io.FileInputStream(file)

    override fun delete() {
        file.delete()
    }

    companion object {
        /** The staged copy's name inside the no-backup directory; deleted at every start. */
        const val NAME = "archive-staged"
    }
}

/** Totals for an export's progress. */
data class ArchiveTotals(val messages: Long, val fileBytes: Long)

/**
 * The archive's view of storage (ADR-082 items 4, 6 and 7). Reads are bounded pages; every import write is merge
 * only. STORAGE_LOCKED while storage is locked.
 */
interface ArchiveStore {
    suspend fun identity(): Outcome<ArchiveIdentity>

    suspend fun totals(): Outcome<ArchiveTotals>

    /** Exportable messages after [after] (exclusive) in identifier order: at most [limit] rows read. */
    suspend fun exportPage(after: String, limit: Int): Outcome<ArchiveExportPage>

    /** Watch progress after [after] (exclusive) in fingerprint order, at most [limit]. */
    suspend fun watchPage(after: String, limit: Int): Outcome<List<ArchiveRecord.Watch>>

    /** The decrypted bytes of [file]; the caller reads it to its end before trusting what it read. */
    suspend fun openFile(file: ArchiveFileRef): Outcome<InputStream>

    suspend fun presence(item: ArchiveItem): Outcome<ArchivePresence>

    /**
     * Streams [source] into the vault for [item]'s attachment; at most its declared size. Success(null) when the bytes
     * are not usable as that attachment (a sticker that is not a WebP of its recorded shape): the item is skipped.
     */
    suspend fun writeFile(item: ArchiveItem, source: InputStream): Outcome<ArchiveWrittenFile?>

    /**
     * Inserts [rows] in one transaction, merge only. A message whose attachment identifier turns out to be taken is not
     * inserted; a written file no row holds is returned as unused.
     */
    suspend fun importRows(rows: List<ArchiveImportRow>): Outcome<ArchiveImported>

    /** Shreds a written file that no row came to reference. */
    suspend fun discard(file: ArchiveWrittenFile)

    /** Inserts watch progress this phone does not have; its own progress for a film is kept. */
    suspend fun importWatch(rows: List<ArchiveRecord.Watch>): Outcome<Unit>

    /** Bytes free where the vault lives. */
    suspend fun freeBytes(): Long
}
