package nook.core.history

import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.crypto.SecretBytes
import nook.core.crypto.restore.RestoreTransferKeys
import nook.core.protocol.chat.MessageId
import nook.core.protocol.history.RestoreScope
import nook.core.storage.db.MessageKind
import nook.core.storage.db.RestoreDao
import nook.core.storage.db.RestoreKeys
import nook.core.storage.db.RestoreServable
import nook.core.storage.db.SettingEntity
import java.util.concurrent.atomic.AtomicLong

/**
 * What the transfer engine asks before serving a file that is not one of its own live offers (ADR-073 item 5): a
 * restored item the partner's new phone requests. Never blocks on the network.
 */
interface RestoreMediaGrant {
    /** Whether, and how, restored item [messageId] may be served now. A [RestoreAnswer.Serve] key is the caller's. */
    suspend fun serve(messageId: String): RestoreAnswer

    /**
     * Changes whenever a grant ends (MediaDone, Stop, Cancel, expiry): a file being served under an earlier value
     * stops at its next chunk (protocol review M4). Read without a transaction.
     */
    val generation: Long
}

/** The answer to a Request for a restored item. */
sealed interface RestoreAnswer {
    /** Serve it under the key derived for it alone. */
    class Serve(val serve: RestoreServe) : RestoreAnswer

    /** No grant covers it, or this phone does not hold its file: refused for good (Abort). */
    data object Refused : RestoreAnswer

    /**
     * Not now (storage locked): no answer at all, so the partner asks again later and nothing fails (protocol
     * review H1).
     */
    data object Later : RestoreAnswer
}

/**
 * A restored item's file, to be served under [key] until [until] at the latest (the grant's end). A sticker's file is
 * the library's, found by [contentHash].
 */
class RestoreServe(
    val key: SecretBytes,
    val attachmentId: String,
    val sticker: Boolean,
    contentHash: ByteArray,
    val until: Long,
) {
    val contentHash: ByteArray = contentHash.copyOf()

    override fun toString(): String = "RestoreServe(redacted)"
}

/** Whether [RestoreGrants.ensure] opened a grant. */
internal enum class GrantOpen {
    /** A grant serves the partner. */
    Live,

    /** This restore's grant ended (MediaDone, Stop, Cancel, expiry): items go without keys. */
    Ended,

    /** Storage is locked or the partner changed: try again later. */
    Later,
}

/**
 * The source's media grant (ADR-073 items 2, 5 and 6): one random restore secret, sealed under the vault key and bound
 * to the partner it serves, from which every restored item's transfer key derives. It ends at MediaDone, on Cancel, on
 * Stop, on unpairing (the keys are pairing-scoped) or at [RestoreKeys.MEDIA_UNTIL]; deleting the secret destroys every
 * key, and a grant that ended is never opened again for the same restore. Every call is one or two short transactions
 * plus O(1) cryptography.
 */
internal class RestoreGrants(
    private val store: RestoreStore,
    private val random: SecureRandomSource,
    private val clock: NookClock,
) : RestoreMediaGrant {
    private val ends = AtomicLong()

    override val generation: Long get() = ends.get()

    /**
     * Opens a grant for [partner] unless one serves it already or this restore's grant ended. The grant serves only
     * what [scope], the restore's fixed scope, gives (security re-review L-5): it is stored with the grant, which
     * outlives the text restore and its settings.
     */
    suspend fun ensure(partner: String, scope: RestoreScope): GrantOpen {
        val read = store.transaction { dao ->
            when {
                ended(dao) -> GrantOpen.Ended
                dao.setting(RestoreKeys.MEDIA_PARTNER) == partner && dao.setting(RestoreKeys.MEDIA_SECRET) != null -> {
                    // The scope is fixed before any round, so this names the same scope again (or one a grant
                    // opened before this build lacked).
                    dao.putSetting(SettingEntity(RestoreKeys.MEDIA_SCOPE, RestoreScopes.encode(scope)))
                    GrantOpen.Live
                }
                else -> null
            }
        }
        val known = when (read) {
            is Outcome.Failure -> return GrantOpen.Later
            is Outcome.Success -> read.value
        }
        return known ?: open(partner, scope)
    }

    private suspend fun open(partner: String, scope: RestoreScope): GrantOpen {
        val secret = random.nextBytes(RestoreTransferKeys.SECRET_SIZE)
        val sealed = try {
            store.sealSecret(partner, secret)
        } finally {
            secret.fill(0)
        } ?: return GrantOpen.Later
        return transaction { dao ->
            // The 14 days count from the swap, never from now: without its time no grant opens (security review M1).
            val start = dao.setting(RestoreKeys.SOURCE_SWAPPED_AT)?.toLongOrNull()
            when {
                dao.verifiedPartner() != partner -> GrantOpen.Later
                start == null || ended(dao) -> GrantOpen.Ended
                else -> {
                    val until = start + RestoreLimits.MEDIA_GRANT_MILLIS
                    dao.putSetting(SettingEntity(RestoreKeys.MEDIA_SECRET, sealed.toHex()))
                    dao.putSetting(SettingEntity(RestoreKeys.MEDIA_PARTNER, partner))
                    dao.putSetting(SettingEntity(RestoreKeys.MEDIA_UNTIL, until.toString()))
                    dao.putSetting(SettingEntity(RestoreKeys.MEDIA_SCOPE, RestoreScopes.encode(scope)))
                    GrantOpen.Live
                }
            }
        } ?: GrantOpen.Later
    }

    /** This restore (named by its swap time) already had a grant, and it ended. */
    private fun ended(dao: RestoreDao): Boolean {
        val endedFor = dao.setting(RestoreKeys.MEDIA_ENDED) ?: return false
        return endedFor == dao.setting(RestoreKeys.SOURCE_SWAPPED_AT)
    }

    /**
     * The restore secret of the grant serving [partner], opened for one page; null when none serves it now. The caller
     * closes it after deriving the page's keys.
     */
    suspend fun secret(partner: String): SecretBytes? {
        val sealed = transaction { dao -> live(dao, partner) } ?: return null
        return store.openSecret(partner, sealed)
    }

    override suspend fun serve(messageId: String): RestoreAnswer {
        val id = MessageId.parse(messageId) ?: return RestoreAnswer.Refused
        val found = when (val read = store.transaction { dao -> lookup(dao, messageId) }) {
            is Outcome.Failure -> return RestoreAnswer.Later
            is Outcome.Success -> read.value ?: return RestoreAnswer.Refused
        }
        // The vault refuses only while locked: the sealed secret is bound to the partner the grant names.
        val secret = store.openSecret(found.partner, found.sealed) ?: return RestoreAnswer.Later
        val key = secret.use { RestoreTransferKeys.derive(it, id.bytes) }
        val opened = (key as? Outcome.Success)?.value ?: return RestoreAnswer.Refused
        val item = found.item
        val sticker = item.kind == MessageKind.Sticker
        return RestoreAnswer.Serve(RestoreServe(opened, item.attachmentId, sticker, item.contentHash, found.until))
    }

    private class Found(val partner: String, val sealed: ByteArray, val item: RestoreServable, val until: Long)

    private fun lookup(dao: RestoreDao, messageId: String): Found? {
        val partner = dao.verifiedPartner() ?: return null
        val sealed = live(dao, partner) ?: return null
        val until = dao.setting(RestoreKeys.MEDIA_UNTIL)?.toLongOrNull() ?: return null
        val item = dao.servable(messageId, true)?.takeIf(::held) ?: return null
        // Only what the restore's fixed scope gave (security re-review L-5). A grant without a stored scope was opened
        // by a build before scopes, which gave everything; one that does not read gives nothing.
        val stored = dao.setting(RestoreKeys.MEDIA_SCOPE)
        val scope = if (stored == null) RestoreScope.EVERYTHING else RestoreScopes.decode(stored) ?: return null
        if (!inScope(item, scope)) return null
        return Found(partner, sealed, item, until)
    }

    /** A file's kind and creation time inside [scope]: its dates, and photos and files or stickers. O(1). */
    private fun inScope(item: RestoreServable, scope: RestoreScope): Boolean =
        scope.covers(item.createdAt) && if (item.kind == MessageKind.Sticker) scope.stickers else scope.media

    /**
     * The grant ends (MediaDone, Cancel, Stop, expiry): its secret, and so every restore key, is gone, and it is not
     * opened again for this restore. Files being served stop at their next chunk ([generation]).
     */
    fun end(dao: RestoreDao) {
        // The grant's end is its swap time plus the window, so the swap it served is known even after the text
        // restore finished and its session settings went.
        val swappedAt = dao.setting(RestoreKeys.SOURCE_SWAPPED_AT)
            ?: dao.setting(RestoreKeys.MEDIA_UNTIL)?.toLongOrNull()
                ?.let { (it - RestoreLimits.MEDIA_GRANT_MILLIS).toString() }
        dao.deleteSettings(RestoreKeys.MEDIA)
        swappedAt?.let { dao.putSetting(SettingEntity(RestoreKeys.MEDIA_ENDED, it)) }
        ends.incrementAndGet()
    }

    /** Streams served under the grant stop at their next chunk, before its end is stored (fail closed). */
    fun interrupt() {
        ends.incrementAndGet()
    }

    /** Ends a grant past its time; true when one is live for [partner]. */
    fun expire(dao: RestoreDao, partner: String?): Boolean {
        val until = dao.setting(RestoreKeys.MEDIA_UNTIL)?.toLongOrNull()
        if (until != null && until <= clock.nowEpochMillis()) end(dao)
        return partner != null && live(dao, partner) != null
    }

    /** When the grant serving [partner] ends, or null when none does. */
    fun until(dao: RestoreDao, partner: String): Long? =
        live(dao, partner)?.let { dao.setting(RestoreKeys.MEDIA_UNTIL)?.toLongOrNull() }

    /** The sealed secret of a grant serving [partner] now, or null. */
    private fun live(dao: RestoreDao, partner: String): ByteArray? {
        if (dao.setting(RestoreKeys.MEDIA_PARTNER) != partner) return null
        val until = dao.setting(RestoreKeys.MEDIA_UNTIL)?.toLongOrNull() ?: return null
        if (until <= clock.nowEpochMillis()) return null
        return dao.setting(RestoreKeys.MEDIA_SECRET)?.fromHex()
    }

    private fun held(item: RestoreServable): Boolean =
        if (item.kind == MessageKind.Sticker) item.stickerHeld else item.attachmentHeld

    private suspend fun <T> transaction(block: (RestoreDao) -> T): T? =
        (store.transaction(block) as? Outcome.Success)?.value

    private fun ByteArray.toHex(): String = joinToString("") { HEX.format(it.toInt() and BYTE_MASK) }

    private fun String.fromHex(): ByteArray? {
        if (length % 2 != 0) return null
        return ByteArray(length / 2) { i ->
            substring(i * 2, i * 2 + 2).toIntOrNull(RADIX)?.toByte() ?: return null
        }
    }

    private companion object {
        const val HEX = "%02x"
        const val BYTE_MASK = 0xFF
        const val RADIX = 16
    }
}
