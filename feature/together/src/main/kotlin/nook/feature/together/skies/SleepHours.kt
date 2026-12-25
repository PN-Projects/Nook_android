package nook.feature.together.skies

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nook.core.common.error.ErrorCode
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.skies.SleepWindow
import nook.core.storage.StorageSession
import nook.core.storage.db.SettingEntity

/** This person's own sleep hours as far as this phone knows them. */
sealed interface SleepState {
    /** Not read yet (locked, or the read failed): features must not act on it. */
    data object Unknown : SleepState

    /** Read: [window] is null when the person never set one or cleared it. */
    data class Known(val window: SleepWindow?) : SleepState
}

/** The one setting row the sleep hours live in; implemented over the encrypted database, faked in tests. */
interface SleepRow {
    suspend fun read(): Outcome<String?>

    suspend fun write(value: String): Outcome<Unit>
}

/**
 * The person's usual sleep hours (COUPLE_FEATURES.md A2, ADR-092): local data, kept in the encrypted database on this
 * phone only. They leave the phone only through [SkyPublisher], and only while the person shares both their local time
 * and their sleep hours (CLAUDE.md rule 11). They are the person's own, not the pairing's, so an unpairing keeps them.
 * Read after every unlock; forgotten (back to [SleepState.Unknown]) while locked. O(1).
 */
class SleepHours(private val row: SleepRow, unlocked: Flow<Boolean>, scope: CoroutineScope) {
    private val current = MutableStateFlow<SleepState>(SleepState.Unknown)

    val state: StateFlow<SleepState> = current.asStateFlow()

    init {
        scope.launch {
            unlocked.collectLatest { open -> if (open) load() else current.value = SleepState.Unknown }
        }
    }

    suspend fun load() {
        current.value = when (val read = row.read()) {
            is Outcome.Failure -> SleepState.Unknown
            is Outcome.Success -> SleepState.Known(read.value?.let(::parse))
        }
    }

    /** Saves [window] (null clears it). PROTOCOL_INVALID_FIELD for a window whose two times are equal. */
    suspend fun save(window: SleepWindow?): Outcome<Unit> {
        if (window != null && !window.isValid) return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val saved = row.write(window?.let(::format) ?: NONE)
        if (saved is Outcome.Success) current.value = SleepState.Known(window)
        return saved
    }

    companion object {
        /** The setting key: the phone's own, not pairing-scoped. */
        const val KEY = "skies.sleepHours"
        private const val NONE = "none"
        private const val SEPARATOR = '-'

        fun format(window: SleepWindow): String = "${window.sleepMinute}$SEPARATOR${window.wakeMinute}"

        /** Total: anything but two valid minutes gives null (treated as not set). O(n) in the row's length. */
        fun parse(text: String): SleepWindow? {
            val at = text.indexOf(SEPARATOR)
            if (at <= 0 || text.length > MAX_TEXT) return null
            val sleep = text.substring(0, at).toIntOrNull() ?: return null
            val wake = text.substring(at + 1).toIntOrNull() ?: return null
            return SleepWindow(sleep, wake).takeIf { it.isValid }
        }

        private const val MAX_TEXT = 16
    }
}

/** [SleepRow] over the encrypted database's setting table (SQLCipher at rest, never in a backup). */
class DatabaseSleepRow(
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider,
) : SleepRow {
    override suspend fun read(): Outcome<String?> = session.withStorage { storage ->
        withContext(dispatchers.io) { storage.database.settingDao().get(SleepHours.KEY) }
    }

    override suspend fun write(value: String): Outcome<Unit> = session.withStorage { storage ->
        withContext(dispatchers.io) { storage.database.settingDao().put(SettingEntity(SleepHours.KEY, value)) }
    }
}
