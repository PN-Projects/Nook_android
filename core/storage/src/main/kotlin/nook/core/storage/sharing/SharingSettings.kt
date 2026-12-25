package nook.core.storage.sharing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.storage.StorageSession
import nook.core.storage.db.SettingEntity

/** What one person may share about themselves with the partner (COUPLE_FEATURES.md section 4, CLAUDE.md rule 11). */
enum class SharedItem(
    internal val key: String,
    internal val defaultOn: Boolean = true,
    /**
     * The choice ends with the pairing ([SharingSettings.resettingPairing], ADR-092 item 10): consent to share it was
     * given to one partner, never to whoever pairs next.
     */
    internal val pairingScoped: Boolean = false,
) {
    /** "Typing…" and read receipts. Off: neither is ever sent. */
    TypingAndRead("share.typingAndRead"),

    /**
     * Being in Nook right now. Off: this phone keeps no background chat connection (which would show the partner it
     * is open) and connects only while the chat is on screen.
     */
    Presence("share.presence"),

    /**
     * That this person wrote while the phones were apart (ADR-083): one content-free alert to the partner's closed
     * Nook, which a broker also sees the timing of. Off: nothing is sent until the phones meet (rule 11).
     */
    WriteAlerts("share.writeAlerts"),

    /**
     * Short plain texts themselves, sealed under the mailbox ratchet, to a partner whose closed Nook keeps them
     * (ADR-086); only together with [WriteAlerts]. Off unless turned on: the text then waits for the chat link.
     */
    EarlyTexts("share.earlyTexts", defaultOn = false),

    /**
     * This phone's time zone, for the partner's Two Skies and the overlap finder (ADR-092). Off by default: the zone
     * is not in any value sent, and turning it off withdraws the one shared before.
     */
    LocalTime("share.localTime", defaultOn = false, pairingScoped = true),

    /**
     * The person's usual sleep window (ADR-092); sent only while [LocalTime] is shared too, since wall-clock hours mean
     * nothing without their zone. Off by default.
     */
    SleepWindow("share.sleepWindow", defaultOn = false, pairingScoped = true),
    ;

    companion object {
        /**
         * Setting rows deleted with the pairing ([nook.core.storage.db.PairingDao.resetPairingData]): the choices
         * consented to for one partner only. The pause and the older toggles are this phone's own and stay.
         */
        val PAIRING_SCOPED_KEYS: List<String> = entries.filter { it.pairingScoped }.map { it.key }
    }
}

/**
 * Every effective choice at one moment, as one value: [ready], [paused] and what is [shared]. A feature that decides
 * from several items reads this, never several flows, so it cannot see one item updated and another not yet.
 */
class SharingSnapshot internal constructor(val ready: Boolean, val paused: Boolean, private val on: Set<SharedItem>) {
    fun shared(item: SharedItem): Boolean = item in on

    override fun equals(other: Any?): Boolean =
        other is SharingSnapshot && other.ready == ready && other.paused == paused && other.on == on

    override fun hashCode(): Int = (31 * ready.hashCode() + paused.hashCode()) * 31 + on.hashCode()

    override fun toString(): String = "SharingSnapshot(ready=$ready, paused=$paused, on=$on)"

    companion object {
        val NONE = SharingSnapshot(ready = false, paused = false, on = emptySet())
    }
}

/**
 * Where the choices are kept: one setting row each. [read] gives null for a row never written. Implemented over the
 * encrypted database; faked in tests.
 */
interface SharingRows {
    suspend fun read(key: String): Outcome<String?>

    suspend fun write(key: String, value: String): Outcome<Unit>
}

/**
 * The sharing toggles, kept in the encrypted database. Each item has its default ([SharedItem.defaultOn]) until the
 * person chooses, and every toggle is explained where it is shown.
 *
 * **Pause all sharing** (COUPLE_FEATURES.md section 4, FR-LD-13, ADR-092) is one more stored choice, off by default:
 * while it is on, [shared] reads off for every item, so every feature that asks stops sharing at once, without
 * forgetting the person's individual choices ([choice]); turning the pause off brings them back.
 *
 * Until storage unlocks and the choices are read ([ready]), every item reads as off, so nothing is shared before the
 * person's choice is known (the more private default). Reads are O(1) state; a change is one row.
 *
 * [load], [set], [setPaused] and [resettingPairing] run one at a time ([io]), so a reload that read the rows before a
 * change can never apply its stale values after it (a pause pressed during the read stays on).
 */
class SharingSettings(
    private val rows: SharingRows,
    unlocked: Flow<Boolean>,
    scope: CoroutineScope,
) {
    constructor(session: StorageSession, dispatchers: DispatcherProvider, scope: CoroutineScope) :
        this(DatabaseSharingRows(session, dispatchers), session.isUnlocked, scope)

    private val lock = Any()
    private val io = Mutex()
    private val choices = SharedItem.entries.associateWith { MutableStateFlow(false) }
    private val effective = SharedItem.entries.associateWith { MutableStateFlow(false) }
    private val pausedState = MutableStateFlow(false)
    private val readyState = MutableStateFlow(false)
    private val snapshotState = MutableStateFlow(SharingSnapshot.NONE)

    init {
        scope.launch { unlocked.collectLatest { open -> if (open) load() else forget() } }
    }

    /** Whether [item] is shared now: the person's choice, and sharing not paused. What every sender reads. */
    fun shared(item: SharedItem): StateFlow<Boolean> = effective.getValue(item).asStateFlow()

    /** The person's own choice for [item], kept while sharing is paused (what Settings shows under the pause). */
    fun choice(item: SharedItem): StateFlow<Boolean> = choices.getValue(item).asStateFlow()

    /** "Pause all sharing" is on. */
    val paused: StateFlow<Boolean> = pausedState.asStateFlow()

    /**
     * True once every choice has been read after unlock; false while locked. A feature that withdraws state when a
     * toggle reads off waits for this, so the off-until-read default never withdraws what the person shares.
     */
    val ready: StateFlow<Boolean> = readyState.asStateFlow()

    /** All of the above as one value, changed atomically. */
    val snapshot: StateFlow<SharingSnapshot> = snapshotState.asStateFlow()

    /**
     * Reads every choice (after unlock). A storage failure on any row keeps [ready] false, so every item reads off
     * (fail closed) and nothing is withdrawn on its account; the next unlock reads again.
     */
    suspend fun load() {
        io.withLock { loadLocked() }
    }

    private suspend fun loadLocked() {
        val rowsRead = SharedItem.entries.associateWith { item -> rows.read(item.key) }
        val pause = rows.read(PAUSED_KEY)
        val complete = pause is Outcome.Success && rowsRead.values.all { it is Outcome.Success }
        update {
            rowsRead.forEach { (item, row) ->
                choices.getValue(item).value =
                    row is Outcome.Success && (row.value == ON || (row.value == null && item.defaultOn))
            }
            pausedState.value = (pause as? Outcome.Success)?.value == ON
            readyState.value = complete
        }
    }

    /** Locking hides the choices again until the next unlock. */
    fun forget() {
        update {
            readyState.value = false
            choices.values.forEach { it.value = false }
            pausedState.value = false
        }
    }

    /** Applies at once; the stored choice survives restarts. */
    suspend fun set(item: SharedItem, on: Boolean): Outcome<Unit> = io.withLock {
        val saved = rows.write(item.key, if (on) ON else OFF)
        if (saved is Outcome.Success) update { choices.getValue(item).value = on }
        saved
    }

    /** Pauses or resumes every shared item at once; the individual choices are kept. */
    suspend fun setPaused(on: Boolean): Outcome<Unit> = io.withLock {
        val saved = rows.write(PAUSED_KEY, if (on) ON else OFF)
        if (saved is Outcome.Success) update { pausedState.value = on }
        saved
    }

    /**
     * Runs [reset], the transaction that ends a pairing and deletes [SharedItem.PAIRING_SCOPED_KEYS] with it
     * (ADR-092 item 10). The pairing-scoped items read off in memory before [reset] starts, so no sender acts on the
     * old consent while or after the rows go, and the choices are read again afterwards, whatever [reset] did (a
     * failed reset keeps the rows, and they come back). Nothing else changes the choices meanwhile.
     */
    suspend fun <R> resettingPairing(reset: suspend () -> R): R = io.withLock {
        update { SharedItem.entries.filter { it.pairingScoped }.forEach { choices.getValue(it).value = false } }
        try {
            reset()
        } finally {
            withContext(NonCancellable) { loadLocked() }
        }
    }

    /**
     * Applies [change] and recomputes every effective value under one lock. [snapshot] changes in one step; the
     * separate flows change one after another, so a reader that combines several of them reads [snapshot] instead.
     */
    private fun update(change: () -> Unit) {
        synchronized(lock) {
            change()
            val open = readyState.value && !pausedState.value
            val on = SharedItem.entries.filterTo(HashSet()) { open && choices.getValue(it).value }
            SharedItem.entries.forEach { item -> effective.getValue(item).value = item in on }
            snapshotState.value = SharingSnapshot(readyState.value, pausedState.value, on)
        }
    }

    private companion object {
        const val ON = "on"
        const val OFF = "off"
        const val PAUSED_KEY = "share.pausedAll"
    }
}

/** The choices as rows of the encrypted database's setting table (SQLCipher at rest, never in a backup). */
private class DatabaseSharingRows(
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider,
) : SharingRows {
    override suspend fun read(key: String): Outcome<String?> = session.withStorage { storage ->
        withContext(dispatchers.io) { storage.database.chatDao().setting(key) }
    }

    override suspend fun write(key: String, value: String): Outcome<Unit> = session.withStorage { storage ->
        withContext(dispatchers.io) { storage.database.chatDao().putSetting(SettingEntity(key, value)) }
    }
}
