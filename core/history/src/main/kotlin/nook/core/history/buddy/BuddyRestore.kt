package nook.core.history.buddy

import kotlinx.coroutines.CancellationException
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.SecretBytes
import nook.core.crypto.buddy.BuddyHeader
import java.io.IOException

/**
 * Opens a fetched buddy backup and merges it (ADR-104 item 8, HISTORY_AND_RESTORE.md section 5).
 *
 * Pass one reads the whole blob through [BuddyBlobReader] with a visitor that writes nothing: the header, every
 * authenticated segment, every record, count and sticker are checked. Only when it succeeds does pass two read the same
 * vault copy again and merge: settings this phone never set, stickers it lacks (the file before the row), and packs it
 * does not have with their memberships. The key was derived from the typed recovery code when the backup was asked
 * for (the keeper returned it only on proof of that code); a blob whose header is not the one the key was derived for
 * fails as invalid, a damaged or tampered one in pass one, before anything is written. Merging never replaces newer
 * local data.
 *
 * Time O(blob size) twice; memory one sticker plus at most [BuddyLimits.MAX_SETTINGS]
 * settings, [BuddyLimits.MAX_PACKS] packs and [BuddyLimits.MAX_MEMBERSHIPS] memberships held for their transactions.
 */
internal class BuddyRestore(private val store: BuddyStore) {
    /** [key] was derived for [header]; the caller owns and closes it. */
    suspend fun restore(id: String, file: BuddyFile, key: SecretBytes, header: BuddyHeader): Outcome<BuddyMerged> {
        when (val read = readHeader(id, file)) {
            is Outcome.Failure -> return read
            is Outcome.Success -> if (read.value != header) return failure(ErrorCode.STORAGE_ARCHIVE_INVALID)
        }
        return when (val checked = walk(id, file, key, header, object : BuddyVisitor {})) {
            is Outcome.Failure -> checked
            is Outcome.Success -> merge(id, file, key, header)
        }
    }

    private suspend fun readHeader(id: String, file: BuddyFile): Outcome<BuddyHeader> =
        when (val opened = store.openFile(id, file)) {
            is Outcome.Failure -> opened
            is Outcome.Success -> try {
                opened.value.use { BuddyHeader.read(it) }
            } catch (_: IOException) {
                failure(ErrorCode.STORAGE_IO)
            }
        }

    private suspend fun merge(
        id: String,
        file: BuddyFile,
        key: SecretBytes,
        header: BuddyHeader,
    ): Outcome<BuddyMerged> {
        val merging = Merging(store)
        return when (val walked = walk(id, file, key, header, merging)) {
            is Outcome.Failure -> walked
            is Outcome.Success -> merging.finish()
        }
    }

    /** One walk over the vault copy; the header is read again and must be the one pass one derived the key for. */
    private suspend fun walk(
        id: String,
        file: BuddyFile,
        key: SecretBytes,
        header: BuddyHeader,
        visitor: BuddyVisitor,
    ): Outcome<BuddySummary> {
        val opened = when (val result = store.openFile(id, file)) {
            is Outcome.Failure -> return result
            is Outcome.Success -> result.value
        }
        return try {
            opened.use { source ->
                val again = BuddyHeader.read(source)
                if (again !is Outcome.Success || !again.value.encoded.contentEquals(header.encoded)) {
                    return failure(ErrorCode.STORAGE_ARCHIVE_INVALID)
                }
                Outcome.Success(BuddyBlobReader.walk(key, header, source, visitor))
            }
        } catch (stop: BuddyStop) {
            failure(stop.code)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: IOException) {
            failure(ErrorCode.STORAGE_IO)
        }
    }

    /** Pass two: stickers merge one by one as they stream; settings and packs at the end, each in one transaction. */
    private class Merging(private val store: BuddyStore) : BuddyVisitor {
        private val settings = ArrayList<BuddyRecord.Setting>()
        private val packs = ArrayList<BuddyRecord.Pack>()
        private val memberships = ArrayList<BuddyRecord.Membership>()
        private var stickers = 0
        private var skipped = 0
        private var failed: Outcome.Failure? = null

        override suspend fun setting(record: BuddyRecord.Setting) {
            if (BuddySettings.allowed(record.key, record.value)) settings += record else skipped++
        }

        override suspend fun sticker(record: BuddyRecord.Sticker, bytes: ByteArray) {
            if (failed != null) return
            when (val merged = store.mergeSticker(record, bytes)) {
                is Outcome.Failure -> failed = merged
                is Outcome.Success -> if (merged.value) stickers++ else skipped++
            }
        }

        override suspend fun pack(record: BuddyRecord.Pack) {
            packs += record
        }

        override suspend fun membership(record: BuddyRecord.Membership) {
            memberships += record
        }

        suspend fun finish(): Outcome<BuddyMerged> {
            failed?.let { return it }
            val setCount = when (val merged = store.mergeSettings(settings)) {
                is Outcome.Failure -> return merged
                is Outcome.Success -> merged.value
            }
            val packCount = when (val merged = store.mergePacks(packs, memberships)) {
                is Outcome.Failure -> return merged
                is Outcome.Success -> merged.value
            }
            skipped += settings.size - setCount + packs.size - packCount
            return Outcome.Success(BuddyMerged(setCount, stickers, packCount, skipped))
        }
    }
}
