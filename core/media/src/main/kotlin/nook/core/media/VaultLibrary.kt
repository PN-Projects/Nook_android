package nook.core.media

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.storage.StorageSession
import nook.core.storage.db.AttachmentSource
import nook.core.storage.db.MessageKind
import nook.core.storage.db.SettingEntity
import nook.core.storage.db.VaultRow
import javax.inject.Inject
import javax.inject.Singleton

/** What the vault grid shows (UX_SPEC.md 3.7). */
enum class VaultKind(internal val kind: MessageKind) {
    Photos(MessageKind.Photo),
    Videos(MessageKind.Video),
    Voice(MessageKind.VoiceNote),
    Files(MessageKind.File),
}

/** One vault item. The thumbnail stays inside the encrypted database until shown, blurred, on screen. */
// A flat row model: one value per thing the grid and viewer show.
@Suppress("LongParameterList")
class VaultEntry(
    val ref: VaultRef,
    val kind: VaultKind,
    val mine: Boolean,
    val displayName: String,
    val mediaType: String,
    val byteSize: Long,
    val createdAt: Long,
    val durationMillis: Long,
    val captureProtected: Boolean,
    val exported: Boolean,
    thumbnail: ByteArray?,
    /** Its message disappears: it may not become a sticker that outlives it (ADR-070). */
    val disappears: Boolean = false,
) {
    val thumbnail: ByteArray? = thumbnail?.copyOf()

    override fun toString(): String = "VaultEntry($kind)"
}

/** Where the next page starts: after the last item of the previous one (keyset, never an offset). */
class VaultCursor internal constructor(internal val createdAt: Long, internal val id: String) {
    override fun toString(): String = "VaultCursor(redacted)"

    companion object {
        val FIRST = VaultCursor(Long.MAX_VALUE, "")
    }
}

/** A page of the vault and where the next starts; null when nothing is left. */
class VaultPage(val entries: List<VaultEntry>, val next: VaultCursor?)

/**
 * The vault's library: browse by kind, crypto-shred, and the export switch. Reads are bounded pages on
 * index_attachment_kind_created; nothing here caches entries or thumbnails.
 */
@Singleton
class VaultLibrary @Inject constructor(private val session: StorageSession) {
    /** One page of [kind], newest first; [mine] true for sent items only, false for received, null for both. */
    suspend fun page(kind: VaultKind, mine: Boolean?, from: VaultCursor, size: Int): Outcome<VaultPage> {
        val bounded = size.coerceIn(1, MAX_PAGE)
        val source = when (mine) {
            true -> AttachmentSource.Sent
            false -> AttachmentSource.Received
            null -> null
        }
        return session.withStorage { storage ->
            val rows = storage.database.attachmentDao().vaultPage(kind.kind, source, from.createdAt, from.id, bounded)
            val entries = rows.mapNotNull { entryOf(it, kind) }
            val last = rows.lastOrNull()?.attachment
            VaultPage(entries, if (rows.size == bounded && last != null) VaultCursor(last.createdAt, last.id) else null)
        }
    }

    /**
     * The photo [attachmentId] names, for a reference from Our story (ADR-110 item 7): null when this phone's vault
     * does not hold it, or holds it only as view-once, sender-protected or disappearing media, which never appears
     * outside the chat. Reads one row; nothing is copied out of the vault. O(log n).
     */
    suspend fun shareablePhoto(attachmentId: String): Outcome<VaultEntry?> = session.withStorage { storage ->
        storage.database.attachmentDao().shareableVaultItem(attachmentId, VaultKind.Photos.kind)
            ?.let { entryOf(it, VaultKind.Photos) }
    }

    /**
     * Crypto-shreds [entry] on this phone (FR-MEDIA-8): its row with the wrapped key and thumbnail, the WAL page
     * images, then the file. The chat message stays and shows that the item is no longer on this phone.
     */
    suspend fun delete(entry: VaultEntry): Outcome<Unit> = flatten(
        session.withStorage { it.shredAttachment(entry.ref.attachmentId) },
    )

    suspend fun markExported(entry: VaultEntry): Outcome<Unit> =
        flatten(
            session.withStorage {
                if (it.database.attachmentDao().markExported(entry.ref.attachmentId) > 0) {
                    Outcome.Unit
                } else {
                    failure(ErrorCode.STORAGE_NOT_FOUND)
                }
            },
        )

    /** Export to shared storage is off until the person turns it on (FR-MEDIA-17). */
    suspend fun exportAllowed(): Boolean =
        (session.withStorage { it.database.settingDao().get(EXPORT_ALLOWED) } as? Outcome.Success)?.value == ON

    suspend fun setExportAllowed(allowed: Boolean): Outcome<Unit> = session.withStorage { storage ->
        if (allowed) {
            storage.database.settingDao().put(SettingEntity(EXPORT_ALLOWED, ON))
        } else {
            storage.database.settingDao().remove(EXPORT_ALLOWED)
        }
    }

    private fun entryOf(row: VaultRow, kind: VaultKind): VaultEntry? {
        val attachment = row.attachment
        val fileName = attachment.vaultFileName ?: return null
        val wrapped = attachment.wrappedFileKey ?: return null
        return VaultEntry(
            ref = VaultRef(attachment.id, fileName, wrapped),
            kind = kind,
            mine = attachment.source == AttachmentSource.Sent,
            displayName = attachment.displayName.orEmpty(),
            mediaType = attachment.mimeType,
            byteSize = attachment.byteSize,
            createdAt = attachment.createdAt,
            durationMillis = attachment.durationMs ?: 0,
            captureProtected = row.captureProtected,
            exported = attachment.exported,
            thumbnail = attachment.thumbnail,
            disappears = row.disappears,
        )
    }

    private fun <T> flatten(outcome: Outcome<Outcome<T>>): Outcome<T> = when (outcome) {
        is Outcome.Failure -> outcome
        is Outcome.Success -> outcome.value
    }

    companion object {
        /** The largest page; the screen asks for more as the person scrolls. */
        const val MAX_PAGE = 120
        private const val EXPORT_ALLOWED = "vault.exportAllowed"
        private const val ON = "1"
    }
}
