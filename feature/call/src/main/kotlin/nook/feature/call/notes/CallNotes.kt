package nook.feature.call.notes

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.platform.NookClock
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.storage.StorageSession
import nook.core.storage.db.CallNoteEntity
import nook.core.storage.db.CallNoteLimits
import nook.core.storage.db.NookDatabase
import nook.feature.call.mode.CallMode
import nook.feature.call.mode.CallModeState

/**
 * Where call notes may be written (ADR-114). Pure, O(1): only in a running Standard call. Never in a Private call
 * (nothing of it is kept, ADR-096) nor a Sleep call (its dark screen has no editor), and never before a call runs.
 */
object CallNotePolicy {
    fun available(state: CallModeState): Boolean = state is CallModeState.Running && state.mode == CallMode.Standard
}

/** Why a note's text was refused. */
enum class CallNoteProblem { TooLong, Characters }

/**
 * The text rules of a call note (ADR-114). Total and O(n) for n UTF-16 units, which [CallNoteLimits.MAX_UNITS] bounds
 * before anything else is looked at. Line breaks and tabs are kept (a note is free text); other control characters,
 * bidirectional overrides and lone surrogates are refused (they can make text read differently).
 */
object CallNoteText {
    /** Null when [text] may be stored. */
    fun problem(text: String): CallNoteProblem? = when {
        text.length > CallNoteLimits.MAX_UNITS -> CallNoteProblem.TooLong
        text.codePointCount(0, text.length) > CallNoteLimits.MAX_CHARS -> CallNoteProblem.TooLong
        !wellFormed(text) -> CallNoteProblem.Characters
        else -> null
    }

    /** At most [CallNoteLimits.MAX_CHARS] code points of [text], never splitting a surrogate pair. O(n). */
    fun clamp(text: String): String {
        if (text.length <= CallNoteLimits.MAX_CHARS) return text
        val points = text.codePointCount(0, text.length)
        if (points <= CallNoteLimits.MAX_CHARS) return text
        return text.substring(0, text.offsetByCodePoints(0, CallNoteLimits.MAX_CHARS))
    }

    /**
     * What the editor hands over, made storable without changing what the person wrote (security review): CRLF and a
     * lone CR become LF (pasted text), and a high surrogate left alone at the very end (a field trimmed by UTF-16
     * units can split a pair at its limit) is dropped. Anything else is left for [problem] to judge. O(n).
     */
    fun normalise(text: String): String {
        val lines = if (text.indexOf(CARRIAGE_RETURN) < 0) text else text.replace("\r\n", "\n").replace('\r', '\n')
        val end = lines.length
        return if (end > 0 && Character.isHighSurrogate(lines[end - 1])) lines.substring(0, end - 1) else lines
    }

    /** A note with nothing but white space is no note: saving it deletes the note. */
    fun blank(text: String): Boolean = text.isBlank()

    private fun wellFormed(text: String): Boolean {
        var index = 0
        while (index < text.length) {
            val char = text[index]
            val point = text.codePointAt(index)
            val lone = Character.isSurrogate(char) && Character.charCount(point) == 1
            if (lone || forbidden(point)) return false
            index += Character.charCount(point)
        }
        return true
    }

    private fun forbidden(point: Int): Boolean =
        (Character.isISOControl(point) && point != LINE_FEED && point != TAB) ||
            point in BIDI_EMBEDDINGS || point in BIDI_ISOLATES

    private const val CARRIAGE_RETURN = '\r'
    private const val LINE_FEED = 0x0A
    private const val TAB = 0x09
    private val BIDI_EMBEDDINGS = 0x202A..0x202E
    private val BIDI_ISOLATES = 0x2066..0x2069
}

/**
 * Where call notes live (ADR-114): the encrypted database, this phone only. Every operation is one transaction and
 * fails with STORAGE_LOCKED while storage is locked.
 */
interface CallNoteStore {
    /** Writes a new note [id] and keeps only the newest [CallNoteLimits.MAX_NOTES] (older ones go with their lines). */
    suspend fun create(id: String, body: String, at: Long): Outcome<Unit>

    /** Replaces the text of note [id]; false when it is gone. */
    suspend fun update(id: String, body: String, at: Long): Outcome<Boolean>

    /** The text of note [id], or null when it is gone. */
    suspend fun read(id: String): Outcome<String?>

    /** Removes note [id] and its chat line, if it has one. */
    suspend fun delete(id: String): Outcome<Unit>
}

/** [CallNoteStore] over the SQLCipher database: one Room transaction per operation, on the IO dispatcher. */
class RoomCallNoteStore(
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider,
) : CallNoteStore {
    override suspend fun create(id: String, body: String, at: Long): Outcome<Unit> = transaction<Unit> { database ->
        val dao = database.callNoteDao()
        dao.insert(CallNoteEntity(id, at, at, null, body))
        // The bound (ADR-114): the newest notes stay; older ones go with their chat lines, in this transaction.
        if (dao.count() > CallNoteLimits.MAX_NOTES) {
            dao.deleteOldLines(CallNoteLimits.MAX_NOTES)
            dao.deleteOld(CallNoteLimits.MAX_NOTES)
        }
    }

    override suspend fun update(id: String, body: String, at: Long): Outcome<Boolean> = transaction { database ->
        database.callNoteDao().update(id, body, at) > 0
    }

    override suspend fun read(id: String): Outcome<String?> = transaction { database ->
        database.callNoteDao().note(id)?.body
    }

    override suspend fun delete(id: String): Outcome<Unit> = transaction<Unit> { database ->
        val dao = database.callNoteDao()
        dao.note(id)?.lineId?.let(dao::deleteLine)
        dao.delete(id)
    }

    private suspend fun <T> transaction(block: (NookDatabase) -> T): Outcome<T> =
        withTimeoutOrNull(WRITE_TIMEOUT_MILLIS) {
            session.withStorage { storage ->
                withContext(dispatchers.io) {
                    val database = storage.database
                    database.runInTransaction<T> { block(database) }
                }
            }
        } ?: failure(ErrorCode.STORAGE_IO)

    private companion object {
        const val WRITE_TIMEOUT_MILLIS = 10_000L
    }
}

/**
 * Writes the chat's "Call note" line for every note whose call ended (ADR-114). The app binds it to the chat engine,
 * so this feature never imports feature:chat. Returns the number of lines written.
 */
fun interface CallNoteLines {
    suspend fun line(): Outcome<String>
}

/**
 * Private call notes (ADR-114, ROADMAP M9D): during a running Standard call, one optional note attached to that call,
 * kept on this phone only and never sent.
 *
 * - The note of the current call is remembered by its identifier in memory only, so opening the editor again edits
 *   the same note; the end of the call forgets it, and the next call starts a new one.
 * - Once no call runs and storage is open, the chat gets a "Call note" line for every note without one
 *   ([CallNoteLines]); a pass that fails (Nook locked when the call ended) is repeated at the next unlock.
 * - Saving empty text deletes the note. Text is bounded ([CallNoteText]); every store call is bounded in time.
 *
 * Writes are serialized, so a quick second save never creates a second note. O(1) apart from the store's work.
 */
class CallNotes(
    private val store: CallNoteStore,
    private val lines: CallNoteLines,
    private val random: SecureRandomSource,
    private val clock: NookClock,
    modes: StateFlow<CallModeState>,
    private val inCall: Flow<Boolean>,
    private val unlocked: Flow<Boolean>,
    private val scope: CoroutineScope,
) : CallNoteActions {
    private val writes = Mutex()

    @Volatile
    private var current: String? = null

    /** Whether the call screen offers "Note" now ([CallNotePolicy]). */
    val available: StateFlow<Boolean> = modes.map(CallNotePolicy::available).distinctUntilChanged()
        .stateIn(scope, SharingStarted.Eagerly, CallNotePolicy.available(modes.value))

    override val notesAvailable: StateFlow<Boolean> get() = available

    override suspend fun openNote(): Outcome<String> = open()

    override suspend fun saveNote(text: String): Outcome<Unit> = save(text)

    fun start() {
        scope.launch {
            // The end of a call forgets its note: the next call starts a new one.
            inCall.distinctUntilChanged().filter { !it }.collect { writes.withLock { current = null } }
        }
        scope.launch {
            // Lines only while no call runs (a note still being written waits) and storage is open; again at each
            // unlock, so a pass refused by a lock is not lost.
            combine(inCall, unlocked) { calling, open -> !calling && open }
                .distinctUntilChanged()
                .filter { it }
                .collect { withTimeoutOrNull(LINE_TIMEOUT_MILLIS) { lines.line() } }
        }
    }

    /** The current call's note text, or "" when it has none yet. Refused outside a Standard call. */
    suspend fun open(): Outcome<String> = writes.withLock {
        if (!available.value) return@withLock failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val id = current ?: return@withLock Outcome.Success("")
        when (val read = store.read(id)) {
            is Outcome.Failure -> read
            is Outcome.Success -> Outcome.Success(read.value.orEmpty())
        }
    }

    /**
     * Saves [text] as the current call's note: creates it on the first save, replaces it after, deletes it when the
     * text is blank. Refused outside a running Standard call (PROTOCOL_INVALID_FIELD), for text over the bound or with
     * forbidden characters (PROTOCOL_INVALID_FIELD), and while locked (STORAGE_LOCKED). [raw] is normalised first
     * ([CallNoteText.normalise]); the editor checks [CallNoteText.problem] itself to name the reason.
     */
    suspend fun save(raw: String): Outcome<Unit> = writes.withLock {
        val text = CallNoteText.normalise(raw)
        if (!available.value || CallNoteText.problem(text) != null) {
            return@withLock failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        }
        val now = clock.nowEpochMillis()
        val id = current
        when {
            CallNoteText.blank(text) -> if (id == null) Outcome.Unit else store.delete(id).also { forgetOn(it) }
            id == null -> newId().let { fresh ->
                store.create(fresh, text, now).also { if (it is Outcome.Success) current = fresh }
            }
            else -> when (val updated = store.update(id, text, now)) {
                is Outcome.Failure -> updated
                // Gone meanwhile (pruned or deleted elsewhere): a new note keeps what was written.
                is Outcome.Success -> if (updated.value) Outcome.Unit else recreate(text, now)
            }
        }
    }

    private suspend fun recreate(text: String, now: Long): Outcome<Unit> {
        val fresh = newId()
        return store.create(fresh, text, now).also { current = if (it is Outcome.Success) fresh else null }
    }

    private fun forgetOn(result: Outcome<Unit>) {
        if (result is Outcome.Success) current = null
    }

    private fun newId(): String =
        random.nextBytes(CallNoteLimits.ID_CHARS / 2).joinToString("") { "%02x".format(it.toInt() and BYTE_MASK) }

    private companion object {
        const val BYTE_MASK = 0xFF

        /** A line pass waits at most this long for the chat engine and storage. */
        const val LINE_TIMEOUT_MILLIS = 15_000L
    }
}
