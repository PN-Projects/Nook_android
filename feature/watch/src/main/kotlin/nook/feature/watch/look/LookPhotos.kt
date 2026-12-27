package nook.feature.watch.look

import nook.core.common.result.Outcome
import nook.core.media.VaultCursor
import nook.core.media.VaultEntry
import nook.core.media.VaultKind
import nook.core.media.VaultLibrary
import nook.core.media.VaultPage
import nook.core.media.VaultRef
import nook.core.protocol.chat.MessageId
import javax.inject.Inject

/**
 * A photo that may be looked at together: an ordinary vault photo of this phone (ADR-118). Never logged: it points
 * into the vault.
 */
class LookPhoto(val id: String, val ref: VaultRef, val mine: Boolean, thumbnail: ByteArray?) {
    val thumbnail: ByteArray? = thumbnail?.copyOf()

    override fun toString(): String = "LookPhoto(redacted)"
}

/** One page of photos to choose from, and where the next starts (null when none is left). */
class LookChoices(val photos: List<LookPhoto>, val next: VaultCursor?)

/** Where the shared viewer finds its photos: this phone's vault, through the rules of [LookRules]. */
interface LookPhotos {
    /** The photo [id] names when this phone holds it as an ordinary photo; null otherwise (or locked). */
    suspend fun find(id: String): LookPhoto?

    /** One page of photos this person may offer, newest first. */
    suspend fun choices(from: VaultCursor): LookChoices
}

/**
 * Which photos may enter the shared viewer (ADR-118, INTIMATE_MEDIA_PROTECTION.md): a complete vault photo whose
 * message is not view-once, not sender-protected (capture-protected) and not disappearing. View-once items never
 * reach a vault row ([VaultLibrary.page] leaves them out, and [VaultLibrary.shareablePhoto] reads only ordinary rows);
 * the other two are refused here too, so each check stands even if the other changes. Both phones apply them: the
 * leader before offering, the partner to every identifier it receives.
 */
object LookRules {
    fun admits(entry: VaultEntry): Boolean =
        entry.kind == VaultKind.Photos && !entry.captureProtected && !entry.disappears

    /** The 16 wire bytes of a photo's identifier, or null when it is not a message identifier (a sticker's, say). */
    fun wireId(id: String): ByteArray? = MessageId.parse(id)?.bytes

    /** The identifier the partner's 16 bytes name. O(1). */
    fun idOf(bytes: ByteArray): String? = MessageId.fromBytes(bytes)?.text
}

/**
 * [LookPhotos] over the vault library: one indexed read per lookup, pages of [PAGE] for the chooser. Every entry the
 * library returns passes [LookRules] again here, so a change to either check alone never lets protected media in.
 */
class VaultLookPhotos(
    private val entry: suspend (String) -> VaultEntry?,
    private val page: suspend (VaultCursor) -> VaultPage?,
) : LookPhotos {
    @Inject
    constructor(library: VaultLibrary) : this(
        { id -> (library.shareablePhoto(id) as? Outcome.Success)?.value },
        { from -> (library.page(VaultKind.Photos, mine = null, from, PAGE) as? Outcome.Success)?.value },
    )

    override suspend fun find(id: String): LookPhoto? = entry(id)?.takeIf(LookRules::admits)?.let(::photoOf)

    override suspend fun choices(from: VaultCursor): LookChoices {
        val found = page(from) ?: return LookChoices(emptyList(), null)
        return LookChoices(found.entries.filter(LookRules::admits).map(::photoOf), found.next)
    }

    private fun photoOf(entry: VaultEntry) = LookPhoto(entry.ref.attachmentId, entry.ref, entry.mine, entry.thumbnail)

    private companion object {
        const val PAGE = 60
    }
}
