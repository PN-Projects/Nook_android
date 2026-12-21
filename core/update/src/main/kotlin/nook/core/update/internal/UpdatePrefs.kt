package nook.core.update.internal

import android.content.Context
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/** Update preferences. Nothing here is personal: a switch, a timestamp and a version string. */
internal interface UpdatePrefs {
    val autoCheck: StateFlow<Boolean>

    suspend fun read(): Values

    suspend fun write(transform: (Values) -> Values)

    data class Values(
        val autoCheck: Boolean = true,
        val lastCheck: Long = 0,
        val snoozedVersion: String = "",
        val snoozedUntil: Long = 0,
        /** The person has seen what the daily check sends and chose; no automatic request happens before. */
        val noticeSeen: Boolean = false,
        /** A release refused because it was not signed with Nook's key; it is never offered again. */
        val refusedVersion: String = "",
    )
}

/**
 * App-private SharedPreferences file of its own, apart from the encrypted database: the updater must work before
 * the vault is unlocked and stores nothing sensitive. Backups are disabled app-wide (manifest), so it never leaves
 * the phone. Reads and writes run on [io]; writes are serialised by the caller (the state machine's serial scope).
 */
internal class SharedUpdatePrefs(context: Context, private val io: CoroutineDispatcher) : UpdatePrefs {
    private val prefs = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val autoCheckFlow = MutableStateFlow(prefs.getBoolean(AUTO_CHECK, true))

    override val autoCheck: StateFlow<Boolean> = autoCheckFlow.asStateFlow()

    override suspend fun read(): UpdatePrefs.Values = withContext(io) { current() }

    override suspend fun write(transform: (UpdatePrefs.Values) -> UpdatePrefs.Values) {
        val next = withContext(io) {
            transform(current()).also { v ->
                prefs.edit()
                    .putBoolean(AUTO_CHECK, v.autoCheck)
                    .putLong(LAST_CHECK, v.lastCheck)
                    .putString(SNOOZED_VERSION, v.snoozedVersion.take(MAX_VERSION_CHARS))
                    .putLong(SNOOZED_UNTIL, v.snoozedUntil)
                    .putBoolean(NOTICE_SEEN, v.noticeSeen)
                    .putString(REFUSED_VERSION, v.refusedVersion.take(MAX_VERSION_CHARS))
                    .commit()
            }
        }
        autoCheckFlow.value = next.autoCheck
    }

    private fun current() = UpdatePrefs.Values(
        autoCheck = prefs.getBoolean(AUTO_CHECK, true),
        lastCheck = prefs.getLong(LAST_CHECK, 0),
        snoozedVersion = prefs.getString(SNOOZED_VERSION, "").orEmpty(),
        snoozedUntil = prefs.getLong(SNOOZED_UNTIL, 0),
        noticeSeen = prefs.getBoolean(NOTICE_SEEN, false),
        refusedVersion = prefs.getString(REFUSED_VERSION, "").orEmpty(),
    )

    private companion object {
        const val FILE = "nook_updates"
        const val AUTO_CHECK = "auto_check"
        const val LAST_CHECK = "last_check"
        const val SNOOZED_VERSION = "snoozed_version"
        const val SNOOZED_UNTIL = "snoozed_until"
        const val NOTICE_SEEN = "notice_seen"
        const val REFUSED_VERSION = "refused_version"
        const val MAX_VERSION_CHARS = 16
    }
}
