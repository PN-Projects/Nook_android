package nook.feature.location

import android.annotation.SuppressLint
import android.content.Context
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.keystore.AndroidKeystoreKeyWrapper
import nook.core.crypto.keystore.KeyWrapper
import nook.core.protocol.location.LocationId
import nook.core.protocol.location.LocationMessage
import nook.core.protocol.location.StopReason
import java.util.Base64

/**
 * This phone's own share as the ledger records it (ADR-106 amendments): its id, the highest update sequence that may
 * already have been used, and its boot-clock deadline with the boot-clock time that was written. No coordinate, no
 * name. Redacted.
 */
data class LiveEntry(
    val id: LocationId,
    val reserved: Long,
    val bootDeadline: Long,
    val bootWritten: Long,
) {
    override fun toString(): String = "LiveEntry(redacted)"
}

/**
 * A Stop to send at every new session until [untilMillis] (wall clock: the share's own end), whether or not an earlier
 * session took it (security re-review L-E): the partner may have missed it, and a repeated Stop is harmless.
 */
data class OwedStop(val stop: LocationMessage.Stop, val untilMillis: Long) {
    override fun toString(): String = "OwedStop(${stop.reason}, redacted)"
}

/**
 * What location must remember even while storage is locked (ADR-106 amendments):
 *
 * - [live]: the own share that was running. After a process death it is never resumed by itself (re-review M-B): it is
 *   offered as "interrupted" and runs again only on the person's tap. A stop removes the mark before anything else, so
 *   a stop is final even when the database is closed at the time.
 * - [owed]: Stop messages for this phone's share or for the partner's ("Stop seeing"), sent at every new session until
 *   the share's end; at most [MAX_OWED], oldest dropped first.
 * - [refused]: the partner's shares this phone stopped seeing, refused if they arrive again; at most [MAX_REFUSED].
 *
 * Bounded: O(1) size. Redacted.
 */
data class LedgerState(
    val live: LiveEntry? = null,
    val owed: List<OwedStop> = emptyList(),
    val refused: List<LocationId> = emptyList(),
) {
    /** Owes [stop] until [untilMillis]; one per share (the newest wins), the oldest dropped beyond [MAX_OWED]. */
    fun owing(stop: LocationMessage.Stop, untilMillis: Long): LedgerState =
        copy(owed = (owed.filter { it.stop.share != stop.share } + OwedStop(stop, untilMillis)).takeLast(MAX_OWED))

    /** Drops every owed Stop whose share ended before [nowMillis] (wall clock). */
    fun lapsed(nowMillis: Long): LedgerState = copy(owed = owed.filter { it.untilMillis > nowMillis })

    fun refusing(id: LocationId): LedgerState =
        copy(refused = (refused.filter { it != id } + id).takeLast(MAX_REFUSED))

    /**
     * [this] (read from storage) with what this process added while it could not be read: [memory]'s owed Stops and
     * refused ids. The live mark stays this one's, unless [memory] ended it.
     */
    fun merged(memory: LedgerState, stopped: Collection<LocationId>): LedgerState {
        var out = copy(live = live?.takeIf { it.id !in stopped })
        memory.owed.forEach { out = out.owing(it.stop, it.untilMillis) }
        memory.refused.forEach { out = out.refusing(it) }
        return out
    }

    override fun toString(): String = "LedgerState(live=${live != null}, owed=${owed.size}, refused=${refused.size})"

    companion object {
        const val MAX_OWED = 8
        const val MAX_REFUSED = 8
    }
}

/** What reading the ledger gave (re-review L-C: a failed read is never taken as an empty ledger). */
sealed interface LedgerRead {
    data class Loaded(val state: LedgerState) : LedgerRead

    /** The Keystore could not be used just now: the caller tries again later, and never writes over it meanwhile. */
    data object Unreadable : LedgerRead

    /**
     * What is kept can never be opened (malformed, tampered with, or its key is gone): the caller erases it and goes on
     * with an empty ledger, which holds no live mark (fail closed).
     */
    data object Damaged : LedgerRead
}

/** Where [LedgerState] is kept: outside the encrypted database, writable while Nook is locked. Faked in tests. */
interface ShareLedger {
    suspend fun read(): LedgerRead

    /** Keeps [state]; false when it could not be kept (the old state may still be there: the caller erases it). */
    suspend fun write(state: LedgerState): Boolean

    /**
     * Makes whatever is kept unreadable: deletes the file, and if that fails destroys its key (crypto-shredding), so a
     * stale live mark can never come back (re-review M-A). True when the old state is gone.
     */
    suspend fun erase(): Boolean
}

/**
 * The ledger's text form: `v2|<live>|<owed>|<refused>`, with live `-` or `id,reserved,deadline,written`, owed
 * `id:reason:until` entries and refused ids, each list separated by `;`. Total: any other text decodes to null.
 * O(1): the text is at most [MAX_TEXT] characters.
 */
object LedgerCodec {
    private const val VERSION = "v2"
    private const val NONE = "-"
    private const val FIELDS = 4
    private const val LIVE = 1
    private const val OWED = 2
    private const val REFUSED = 3
    private const val LIVE_FIELDS = 4
    private const val OWED_FIELDS = 3
    private const val OWED_UNTIL = 2
    const val MAX_TEXT = 1_024

    fun encode(state: LedgerState): String {
        val live = state.live?.let { "${it.id.hex()},${it.reserved},${it.bootDeadline},${it.bootWritten}" } ?: NONE
        val owed = state.owed.joinToString(";") { "${it.stop.share.hex()}:${it.stop.reason.id}:${it.untilMillis}" }
        val refused = state.refused.joinToString(";") { it.hex() }
        return listOf(VERSION, live, owed, refused).joinToString("|")
    }

    /** The state in [text], or null when it is not a well-formed ledger. */
    fun decode(text: String?): LedgerState? {
        val parts = text?.takeIf { it.length <= MAX_TEXT }?.split('|')
        if (parts == null || parts.size != FIELDS || parts[0] != VERSION) return null
        val live = if (parts[LIVE] == NONE) null else live(parts[LIVE]) ?: return null
        val owed = list(parts[OWED]) { entry ->
            val fields = entry.split(':').takeIf { it.size == OWED_FIELDS } ?: return@list null
            val share = LocationId.parseHex(fields[0])?.takeIf { !it.isZero }
            val why = fields[1].toIntOrNull()?.let(StopReason::fromId)
            val until = fields[OWED_UNTIL].toLongOrNull()?.takeIf { it >= 0 }
            if (share == null || why == null || until == null) return@list null
            OwedStop(LocationMessage.Stop(share, why), until)
        } ?: return null
        val refused = list(parts[REFUSED]) { LocationId.parseHex(it)?.takeIf { id -> !id.isZero } } ?: return null
        return LedgerState(live, owed.takeLast(LedgerState.MAX_OWED), refused.takeLast(LedgerState.MAX_REFUSED))
    }

    private fun live(text: String): LiveEntry? {
        val fields = text.split(',').takeIf { it.size == LIVE_FIELDS } ?: return null
        val id = LocationId.parseHex(fields[0])?.takeIf { !it.isZero } ?: return null
        val numbers = fields.drop(1).mapNotNull(String::toLongOrNull)
        if (numbers.size != LIVE_FIELDS - 1 || numbers.any { it < 0 }) return null
        return LiveEntry(id, numbers[0], numbers[1], numbers[2])
    }

    /** Every entry parsed, or null if any is damaged. */
    private fun <T> list(text: String, parse: (String) -> T?): List<T>? =
        if (text.isEmpty()) emptyList() else text.split(';').map { parse(it) ?: return null }
}

/**
 * The ledger's stored form: its text wrapped (AES-256-GCM in the Keystore, through [KeyWrapper]) under associated
 * data that binds it to this purpose, then Base64 (the pattern of ADR-089's alarm mirror). A copy of the preferences
 * file alone reveals nothing, not even whether a share runs. Total.
 */
object LedgerSeal {
    private val AD = DomainLabel.WrapLocationLedger.associatedData()
    private const val MAX_STORED = 2_048

    /** [state] sealed for storage, or null when the key cannot be used. */
    fun seal(state: LedgerState, wrapper: KeyWrapper): String? =
        SecretBytes.adopt(LedgerCodec.encode(state).toByteArray(Charsets.UTF_8)).use { plain ->
            when (val wrapped = wrapper.wrap(plain, AD)) {
                is Outcome.Failure -> null
                is Outcome.Success -> Base64.getEncoder().encodeToString(wrapped.value)
            }
        }

    /**
     * What [stored] holds: an empty ledger when nothing is stored; [LedgerRead.Damaged] when it is malformed, tampered
     * with or its key is gone; [LedgerRead.Unreadable] when the Keystore failed for another reason (try again).
     */
    fun open(stored: String?, wrapper: KeyWrapper): LedgerRead {
        if (stored == null) return LedgerRead.Loaded(LedgerState())
        if (stored.isEmpty() || stored.length > MAX_STORED) return LedgerRead.Damaged
        val blob = try {
            Base64.getDecoder().decode(stored)
        } catch (_: IllegalArgumentException) {
            return LedgerRead.Damaged
        }
        return when (val opened = wrapper.unwrap(blob, AD)) {
            is Outcome.Failure -> if (opened.error.code in PERMANENT) LedgerRead.Damaged else LedgerRead.Unreadable
            is Outcome.Success -> opened.value.use { plain ->
                plain.read { LedgerCodec.decode(String(it, Charsets.UTF_8)) }
            }?.let { LedgerRead.Loaded(it) } ?: LedgerRead.Damaged
        }
    }

    /** Failures that will never go away: the blob does not authenticate, or its key no longer exists. */
    private val PERMANENT = setOf(ErrorCode.CRYPTO_AUTHENTICATION_FAILED, ErrorCode.CRYPTO_KEY_UNAVAILABLE)
}

/**
 * [ShareLedger] in app-private preferences, sealed under a Keystore key of its own that needs no user authentication
 * and no unlocked device (a share runs, and can be stopped, while Nook and the phone are locked). Excluded from backup
 * like every Nook file; a wipe deletes the key with every Nook key. Written synchronously (commit), so a stop is on
 * disk before the engine goes on. A write that fails, for any reason, erases what was kept ([erase]): a failed write
 * never leaves an older live mark behind (re-review M-A).
 */
internal class KeystoreShareLedger(
    context: Context,
    private val dispatchers: DispatcherProvider,
    private val wrapper: KeyWrapper = AndroidKeystoreKeyWrapper(ALIAS),
) : ShareLedger {
    private val context = context.applicationContext

    /** Fetched for every call: after [erase] deleted the file, a cached instance would still hold the old values. */
    private fun preferences() = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    override suspend fun read(): LedgerRead = withContext(dispatchers.io) {
        runCatching { LedgerSeal.open(preferences().getString(KEY, null), wrapper) }.getOrDefault(LedgerRead.Unreadable)
    }

    // The KTX edit { } discards commit()'s result, which this needs: a stop must be on disk before it counts.
    @SuppressLint("UseKtx")
    override suspend fun write(state: LedgerState): Boolean = withContext(dispatchers.io) {
        val kept = runCatching {
            val sealed = LedgerSeal.seal(state, wrapper)
            sealed != null && preferences().edit().putString(KEY, sealed).commit()
        }.getOrDefault(false)
        if (!kept) eraseNow()
        kept
    }

    override suspend fun erase(): Boolean = withContext(dispatchers.io) { eraseNow() }

    private fun eraseNow(): Boolean {
        val deleted = runCatching { context.deleteSharedPreferences(FILE) }.getOrDefault(false)
        // The file could not be deleted: destroy its key instead, so what it holds can never be opened again.
        return deleted || wrapper.destroy() is Outcome.Success
    }

    private companion object {
        const val FILE = "nook_location_ledger"
        const val KEY = "state"

        /** Keystore alias base; the wrapper adds the "nook." prefix (wiped with every Nook key) and the policy. */
        const val ALIAS = "location-ledger"
    }
}
