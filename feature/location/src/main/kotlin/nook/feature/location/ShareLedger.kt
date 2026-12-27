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
import nook.core.protocol.text.Base32
import nook.core.rtc.RetainedClear
import java.util.Base64

/**
 * This phone's own share as the ledger records it (ADR-106 amendments): its id, the highest update sequence that may
 * already have been used, and its boot-clock deadline with the boot-clock time that was written. [confirmBoot] and
 * [confirmWall] (ADR-117) are when the share ends unless the person confirms it again, on the boot clock (same boot)
 * and the wall clock: kept here, writable while Nook is locked, so a restart never resets the daily confirmation. A
 * ledger written before ADR-117 has none ([NO_CONFIRM]): its share was at most a day long. No coordinate, no name.
 * Redacted.
 */
data class LiveEntry(
    val id: LocationId,
    val reserved: Long,
    val bootDeadline: Long,
    val bootWritten: Long,
    val confirmBoot: Long = bootDeadline,
    val confirmWall: Long = NO_CONFIRM,
) {
    override fun toString(): String = "LiveEntry(redacted)"

    companion object {
        /** No wall-clock confirmation deadline (a ledger from before ADR-117). */
        const val NO_CONFIRM = Long.MAX_VALUE
    }
}

/**
 * A Stop to send at every new session until [untilMillis] (wall clock: the share's own end), whether or not an earlier
 * session took it (security re-review L-E): the partner may have missed it, and a repeated Stop is harmless.
 */
data class OwedStop(val stop: LocationMessage.Stop, val untilMillis: Long) {
    override fun toString(): String = "OwedStop(${stop.reason}, redacted)"
}

/**
 * A clear still owed for a topic that may hold this phone's retained location message (ADR-117 amendment 2, security
 * re-review M1): the [topic] as every broker sees it (a derived id, never a key), the [brokers] not yet known to have
 * taken it, and when it is given up: [untilBoot] on the boot clock of the boot that wrote it at [bootWritten], with
 * [untilWall] the same moment on the wall clock ([ClearLedger.left] decides how they count). [lenient] and
 * [brokerSet] (a fingerprint of the broker list the ids refer to) as in [RetainedClear]. No coordinate, no key, no
 * host name. Redacted.
 */
data class OwedClear(
    val topic: String,
    val brokers: Set<String>,
    val untilWall: Long,
    val untilBoot: Long,
    val bootWritten: Long,
    val lenient: Boolean,
    val brokerSet: String = "",
) {
    override fun toString(): String = "OwedClear(brokers=${brokers.size}, redacted)"
}

/**
 * A partner share that ended on this phone (its Stop arrived by either path, it expired here, or this person stopped
 * seeing it) at [endedAtMillis] on the wall clock, kept so a late or withheld mailbox update for it is refused even
 * after a restart (security re-review M2). Redacted.
 */
data class EndedShare(val id: LocationId, val endedAtMillis: Long) {
    override fun toString(): String = "EndedShare(redacted)"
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
 * - [clears]: topics that may still hold this phone's retained location message and the brokers still owed its clear
 *   (ADR-117 amendment 2), so a clear survives a process death; at most [MAX_CLEARS]. Topics, broker ids, times.
 * - [ended]: the partner's shares that ended here, refused if a late mailbox update for one arrives (re-review M2); at
 *   most [MAX_ENDED], oldest dropped, and none older than [ENDED_KEEP_MILLIS].
 *
 * Bounded: O(1) size. Redacted.
 */
data class LedgerState(
    val live: LiveEntry? = null,
    val owed: List<OwedStop> = emptyList(),
    val refused: List<LocationId> = emptyList(),
    val clears: List<OwedClear> = emptyList(),
    val ended: List<EndedShare> = emptyList(),
) {
    /** Owes [stop] until [untilMillis]; one per share (the newest wins), the oldest dropped beyond [MAX_OWED]. */
    fun owing(stop: LocationMessage.Stop, untilMillis: Long): LedgerState =
        copy(owed = (owed.filter { it.stop.share != stop.share } + OwedStop(stop, untilMillis)).takeLast(MAX_OWED))

    /** Drops every owed Stop whose share ended before [nowMillis] (wall clock). */
    fun lapsed(nowMillis: Long): LedgerState = copy(owed = owed.filter { it.untilMillis > nowMillis })

    fun refusing(id: LocationId): LedgerState =
        copy(refused = (refused.filter { it != id } + id).takeLast(MAX_REFUSED))

    /** The partner's share [id] ended here at [atMillis] (wall clock); entries past [ENDED_KEEP_MILLIS] go. */
    fun ending(id: LocationId, atMillis: Long): LedgerState {
        val kept = ended.filter { it.id != id && atMillis - it.endedAtMillis < ENDED_KEEP_MILLIS }
        return copy(ended = (kept + EndedShare(id, atMillis)).takeLast(MAX_ENDED))
    }

    /** Whether the partner's share [id] ended here. O(e), e at most [MAX_ENDED]. */
    fun hasEnded(id: LocationId): Boolean = ended.any { it.id == id }

    /** [clear] owed, replacing an entry for the same topic; the oldest dropped beyond [MAX_CLEARS]. */
    fun clearing(clear: OwedClear): LedgerState =
        copy(clears = (clears.filter { it.topic != clear.topic } + clear).takeLast(MAX_CLEARS))

    /**
     * [this] (read from storage) with what this process added while it could not be read: [memory]'s owed Stops and
     * refused ids. The live mark stays this one's, unless [memory] ended it.
     */
    fun merged(memory: LedgerState, stopped: Collection<LocationId>): LedgerState {
        var out = copy(live = live?.takeIf { it.id !in stopped })
        memory.owed.forEach { out = out.owing(it.stop, it.untilMillis) }
        memory.refused.forEach { out = out.refusing(it) }
        memory.clears.forEach { out = out.clearing(it) }
        memory.ended.forEach { out = out.ending(it.id, it.endedAtMillis) }
        return out
    }

    override fun toString(): String =
        "LedgerState(live=${live != null}, owed=${owed.size}, refused=${refused.size}, clears=${clears.size}, " +
            "ended=${ended.size})"

    companion object {
        const val MAX_OWED = 8
        const val MAX_REFUSED = 8

        /** The mailbox's own bound on topics owed a clear, so neither side drops what the other owes (re-review N2). */
        const val MAX_CLEARS = RetainedClear.MAX_OWED
        const val MAX_ENDED = 8

        /** Longer than any share (7 days) plus the oldest mailbox message opened (a day). */
        const val ENDED_KEEP_MILLIS = 8L * 24 * 60 * 60 * 1_000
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
 * The ledger's text form: `v4|<live>|<owed>|<refused>|<clears>|<ended>`, with live `-` or
 * `id,reserved,deadline,written,confirmBoot,confirmWall` (ADR-117), owed `id:reason:until` entries, refused ids, clears
 * `topic:broker+broker:brokerSet:untilWall:untilBoot:bootWritten:lenient` and ended `id:at` (ADR-117 amendment 2),
 * each list separated by `;`. `v3` and `v2` (four fields; v2's live without the two confirmation fields) are still
 * read. Total: any other text decodes to null. O(1): the text is at most [MAX_TEXT] characters.
 */
object LedgerCodec {
    private const val VERSION = "v4"
    private const val V3 = "v3"
    private const val V2 = "v2"
    private const val NONE = "-"
    private const val FIELDS = 6
    private const val OLD_FIELDS = 4
    private const val LIVE = 1
    private const val OWED = 2
    private const val REFUSED = 3
    private const val CLEARS = 4
    private const val ENDED = 5
    private const val OLD_LIVE_FIELDS = 4
    private const val LIVE_FIELDS = 6
    private const val OWED_FIELDS = 3
    private const val OWED_UNTIL = 2
    private const val CLEAR_FIELDS = 7
    private const val CLEAR_BROKER_SET = 2
    private const val MAX_BROKER_SET = 64
    private const val ENDED_FIELDS = 2
    private const val TOPIC_LENGTH = 32
    private const val MAX_BROKERS = 8
    private const val MAX_BROKER_ID = 32

    /** Every time kept is below this (about 140,000 years in milliseconds), so no difference of two overflows. */
    const val MAX_TIME = 1L shl 52
    const val MAX_TEXT = 4_096

    fun encode(state: LedgerState): String {
        val live = state.live?.let {
            "${it.id.hex()},${it.reserved},${it.bootDeadline},${it.bootWritten},${it.confirmBoot},${it.confirmWall}"
        } ?: NONE
        val owed = state.owed.joinToString(";") { "${it.stop.share.hex()}:${it.stop.reason.id}:${it.untilMillis}" }
        val refused = state.refused.joinToString(";") { it.hex() }
        val clears = state.clears.joinToString(";") {
            val brokers = it.brokers.sorted().joinToString("+")
            val times = "${it.untilWall}:${it.untilBoot}:${it.bootWritten}"
            "${it.topic}:$brokers:${it.brokerSet}:$times:${if (it.lenient) 1 else 0}"
        }
        val ended = state.ended.joinToString(";") { "${it.id.hex()}:${it.endedAtMillis}" }
        return listOf(VERSION, live, owed, refused, clears, ended).joinToString("|")
    }

    /** The state in [text], or null when it is not a well-formed ledger. */
    fun decode(text: String?): LedgerState? {
        val parts = text?.takeIf { it.length <= MAX_TEXT }?.split('|') ?: return null
        val liveFields = liveFieldsOf(parts) ?: return null
        val live = if (parts[LIVE] == NONE) null else live(parts[LIVE], liveFields) ?: return null
        val owed = list(parts[OWED], ::owedStop) ?: return null
        val refused = list(parts[REFUSED]) { LocationId.parseHex(it)?.takeIf { id -> !id.isZero } } ?: return null
        val (clears, ended) = extras(parts) ?: return null
        return LedgerState(
            live = live,
            owed = owed.takeLast(LedgerState.MAX_OWED),
            refused = refused.takeLast(LedgerState.MAX_REFUSED),
            clears = clears.distinctBy { it.topic }.takeLast(LedgerState.MAX_CLEARS),
            ended = ended.distinctBy { it.id }.takeLast(LedgerState.MAX_ENDED),
        )
    }

    /** How many fields the live mark has in this version, or null for anything that is not a ledger header. */
    private fun liveFieldsOf(parts: List<String>): Int? = when {
        parts.size == FIELDS && parts[0] == VERSION -> LIVE_FIELDS
        parts.size == OLD_FIELDS && parts[0] == V3 -> LIVE_FIELDS
        parts.size == OLD_FIELDS && parts[0] == V2 -> OLD_LIVE_FIELDS
        else -> null
    }

    private fun owedStop(entry: String): OwedStop? {
        val fields = entry.split(':').takeIf { it.size == OWED_FIELDS } ?: return null
        val share = LocationId.parseHex(fields[0])?.takeIf { !it.isZero }
        val why = fields[1].toIntOrNull()?.let(StopReason::fromId)
        val until = fields[OWED_UNTIL].toLongOrNull()?.takeIf { it >= 0 }
        if (share == null || why == null || until == null) return null
        return OwedStop(LocationMessage.Stop(share, why), until)
    }

    /** The owed clears and ended shares of a v4 ledger (none before v4); null when either list is damaged. */
    private fun extras(parts: List<String>): Pair<List<OwedClear>, List<EndedShare>>? {
        if (parts.size != FIELDS) return emptyList<OwedClear>() to emptyList()
        val clears = list(parts[CLEARS], ::clear) ?: return null
        val ended = list(parts[ENDED], ::ended) ?: return null
        return clears to ended
    }

    private fun live(text: String, count: Int): LiveEntry? {
        val fields = text.split(',').takeIf { it.size == count } ?: return null
        val id = LocationId.parseHex(fields[0])?.takeIf { !it.isZero } ?: return null
        val numbers = fields.drop(1).mapNotNull(String::toLongOrNull)
        if (numbers.size != count - 1 || numbers.any { it < 0 }) return null
        return if (count == LIVE_FIELDS) {
            LiveEntry(id, numbers[0], numbers[1], numbers[2], numbers[CONFIRM_BOOT], numbers[CONFIRM_WALL])
        } else {
            LiveEntry(id, numbers[0], numbers[1], numbers[2])
        }
    }

    private fun clear(text: String): OwedClear? {
        val fields = text.split(':').takeIf { it.size == CLEAR_FIELDS } ?: return null
        val topic = fields[0].takeIf { it.length == TOPIC_LENGTH && Base32.isEncoded(it) }
        val brokers = fields[1].split('+').takeIf { it.size <= MAX_BROKERS && it.all(::brokerId) }?.toSet()
        val brokerSet = fields[CLEAR_BROKER_SET].takeIf { set -> set.length <= MAX_BROKER_SET && set.all(::hexDigit) }
        val times = (CLEAR_UNTIL_WALL..CLEAR_WRITTEN).mapNotNull { at ->
            fields[at].toLongOrNull()?.takeIf { time -> time in 0 until MAX_TIME }
        }
        val lenient = when (fields[CLEAR_LENIENT]) {
            "0" -> false
            "1" -> true
            else -> null
        }
        if (topic == null || brokers.isNullOrEmpty() || lenient == null) return null
        if (times.size != CLEAR_TIMES || brokerSet == null) return null
        return OwedClear(topic, brokers, times[0], times[1], times[CLEAR_TIMES - 1], lenient, brokerSet)
    }

    private fun hexDigit(char: Char): Boolean = char in '0'..'9' || char in 'a'..'f'

    /** A broker's configuration id: short, letters, digits, dot, dash or underscore. */
    private fun brokerId(text: String): Boolean =
        text.length in 1..MAX_BROKER_ID && text.all { it.isLetterOrDigit() && it.code < ASCII || it in "._-" }

    private fun ended(text: String): EndedShare? {
        val fields = text.split(':').takeIf { it.size == ENDED_FIELDS } ?: return null
        val id = LocationId.parseHex(fields[0])?.takeIf { !it.isZero } ?: return null
        val at = fields[1].toLongOrNull()?.takeIf { it in 0 until MAX_TIME } ?: return null
        return EndedShare(id, at)
    }

    private const val CONFIRM_BOOT = 3
    private const val CONFIRM_WALL = 4
    private const val CLEAR_UNTIL_WALL = 3
    private const val CLEAR_WRITTEN = 5
    private const val CLEAR_TIMES = 3
    private const val CLEAR_LENIENT = 6
    private const val ASCII = 128

    /** Every entry parsed, or null if any is damaged. */
    private fun <T> list(text: String, parse: (String) -> T?): List<T>? =
        if (text.isEmpty()) emptyList() else text.split(';').map { parse(it) ?: return null }
}

/**
 * The ledger's owed clears and the mailbox's view of them (ADR-117 amendment 2, security re-review M1). Pure: the
 * clocks are given. O(t), t at most [LedgerState.MAX_CLEARS].
 */
internal object ClearLedger {
    /** Longer than any retained message lives on a broker (a day), plus an hour. */
    const val CAP_MILLIS = 25L * 60 * 60 * 1_000

    /** Kept a little longer than the mailbox says, so the update after next never needs a new write. */
    const val PAD_MILLIS = 60_000L

    /**
     * How long [entry] stays owed from now: the later of what the two clocks say, never more than [CAP_MILLIS]. The
     * boot clock counts only within the boot that wrote it (it has not gone back since). So a wall clock moved forward
     * never gives a clear up early within one boot (security re-review L1), one moved back keeps it longer (at most the
     * cap), and after a reboot the wall clock decides. Zero or less: given up (every broker has dropped it).
     */
    fun left(entry: OwedClear, nowWall: Long, nowBoot: Long): Long {
        val byWall = entry.untilWall - nowWall
        val byBoot = if (nowBoot >= entry.bootWritten) entry.untilBoot - nowBoot else Long.MIN_VALUE
        return maxOf(byWall, byBoot).coerceAtMost(CAP_MILLIS)
    }

    /** What the mailbox is to owe again after a process death: the entries with time left. */
    fun toPort(entries: List<OwedClear>, nowWall: Long, nowBoot: Long): List<RetainedClear> =
        entries.mapNotNull { entry ->
            val time = left(entry, nowWall, nowBoot)
            if (time > 0) RetainedClear(entry.topic, entry.brokers, time, entry.lenient, entry.brokerSet) else null
        }

    /**
     * Before a retained send: [planned] (the mailbox's whole list of what may hold a retained message once the send is
     * out) replaces [entries] (security re-review N2: the two never drift apart). A topic already kept with the same
     * brokers keeps its clocks unless the mailbox owes it longer. Null when nothing changed (no write needed). The
     * caller refuses the send when [planned] is longer than [LedgerState.MAX_CLEARS]: never truncated.
     */
    fun planned(
        entries: List<OwedClear>,
        planned: List<RetainedClear>,
        nowWall: Long,
        nowBoot: Long,
    ): List<OwedClear>? {
        val kept = entries.associateBy { it.topic }
        val out = planned.map { clear ->
            val entry = kept[clear.topic]
            val keptLeft = entry?.let { left(it, nowWall, nowBoot) } ?: 0L
            if (entry != null && same(entry, clear) && keptLeft >= clear.leftMillis) {
                entry
            } else {
                val time = maxOf(clear.leftMillis + PAD_MILLIS, keptLeft).coerceAtMost(CAP_MILLIS)
                entryOf(clear, time, nowWall, nowBoot)
            }
        }
        return if (out == entries) null else out
    }

    /**
     * After a clear (or a send that cleared topics it no longer uses): what the mailbox still owes ([owed]) replaces
     * [entries], each kept entry with its own clocks (moved later only if the mailbox owes it longer); null when
     * nothing changed. A topic the mailbox no longer owes goes: every broker took its clear, or its message has
     * expired everywhere. Null too when [owed] is longer than [LedgerState.MAX_CLEARS] (just after a process death the
     * mailbox may owe more): the ledger is then left as it is, never truncated (re-review N2).
     */
    fun settled(
        entries: List<OwedClear>,
        owed: List<RetainedClear>,
        nowWall: Long,
        nowBoot: Long,
    ): List<OwedClear>? {
        if (owed.size > LedgerState.MAX_CLEARS) return null
        val kept = entries.associateBy { it.topic }
        val out = owed.map { clear ->
            val entry = kept[clear.topic]
            if (entry != null && left(entry, nowWall, nowBoot) >= clear.leftMillis) {
                entry.copy(brokers = clear.brokers, lenient = clear.lenient, brokerSet = clear.brokerSet)
            } else {
                entryOf(clear, clear.leftMillis.coerceAtMost(CAP_MILLIS), nowWall, nowBoot)
            }
        }
        return if (out == entries) null else out
    }

    private fun same(entry: OwedClear, clear: RetainedClear): Boolean =
        entry.brokers == clear.brokers && entry.lenient == clear.lenient && entry.brokerSet == clear.brokerSet

    private fun entryOf(clear: RetainedClear, time: Long, nowWall: Long, nowBoot: Long) =
        OwedClear(clear.topic, clear.brokers, nowWall + time, nowBoot + time, nowBoot, clear.lenient, clear.brokerSet)
}

/**
 * The ledger's stored form: its text wrapped (AES-256-GCM in the Keystore, through [KeyWrapper]) under associated
 * data that binds it to this purpose, then Base64 (the pattern of ADR-089's alarm mirror). A copy of the preferences
 * file alone reveals nothing, not even whether a share runs. Total.
 */
object LedgerSeal {
    private val AD = DomainLabel.WrapLocationLedger.associatedData()
    private const val MAX_STORED = 8_192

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
