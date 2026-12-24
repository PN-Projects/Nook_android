package nook.core.history.archive

import java.io.InputStream
import nook.core.common.result.Outcome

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

/** Totals for an export's progress. */
data class ArchiveTotals(val messages: Long, val fileBytes: Long)

/**
 * The archive's view of storage (ADR-082 items 4, 6 and 7). Reads are bounded pages; every import write is merge
 * only. STORAGE_LOCKED while storage is locked.
 */
interface ArchiveStore {
    suspend fun identity(): Outcome<ArchiveIdentity>

    suspend fun totals(): Outcome<ArchiveTotals>

    /** Exportable messages after [after] (exclusive) in identifier order, at most [limit]. */
    suspend fun exportPage(after: String, limit: Int): Outcome<List<ArchiveExportItem>>

    /** Watch progress after [after] (exclusive) in fingerprint order, at most [limit]. */
    suspend fun watchPage(after: String, limit: Int): Outcome<List<ArchiveRecord.Watch>>

    /** The decrypted bytes of [file]; the caller reads it to its end before trusting what it read. */
    suspend fun openFile(file: ArchiveFileRef): Outcome<InputStream>

    suspend fun presence(item: ArchiveItem): Outcome<ArchivePresence>

    /** Streams [source] into the vault for [item]'s attachment; at most its declared size. */
    suspend fun writeFile(item: ArchiveItem, source: InputStream): Outcome<ArchiveWrittenFile>

    /** Inserts [rows] in one transaction, merge only; returns the identifiers of the messages it inserted. */
    suspend fun importRows(rows: List<ArchiveImportRow>): Outcome<Set<String>>

    /** Shreds a written file that no row came to reference. */
    suspend fun discard(file: ArchiveWrittenFile)

    /** Inserts watch progress this phone does not have; its own progress for a film is kept. */
    suspend fun importWatch(rows: List<ArchiveRecord.Watch>): Outcome<Unit>

    /** Bytes free where the vault lives. */
    suspend fun freeBytes(): Long
}
