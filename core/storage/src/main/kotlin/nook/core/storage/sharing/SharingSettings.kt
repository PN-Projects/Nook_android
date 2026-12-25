package nook.core.storage.sharing

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import nook.core.common.platform.DispatcherProvider
import nook.core.common.result.Outcome
import nook.core.storage.StorageSession
import nook.core.storage.db.SettingEntity

/** What one person may share about themselves with the partner (COUPLE_FEATURES.md section 4, CLAUDE.md rule 11). */
enum class SharedItem(internal val key: String, internal val defaultOn: Boolean = true) {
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
}

/**
 * The sharing toggles, kept in the encrypted database. Each item has its default ([SharedItem.defaultOn]) until the
 * person chooses, and every toggle is explained where it is shown. Until storage unlocks every item reads as off, so
 * nothing is shared before the person's choice is known (the more private default). Reads are O(1) state; a change
 * is one row.
 */
class SharingSettings(
    private val session: StorageSession,
    private val dispatchers: DispatcherProvider,
    scope: CoroutineScope,
) {
    private val states = SharedItem.entries.associateWith { MutableStateFlow(false) }

    init {
        scope.launch { session.isUnlocked.collectLatest { unlocked -> if (unlocked) load() else forget() } }
    }

    fun shared(item: SharedItem): StateFlow<Boolean> = states.getValue(item).asStateFlow()

    /** Reads every choice (after unlock); on a storage failure everything stays off. */
    suspend fun load() {
        SharedItem.entries.forEach { item ->
            val stored = session.withStorage { storage ->
                withContext(dispatchers.io) { storage.database.chatDao().setting(item.key) }
            }
            states.getValue(item).value = stored is Outcome.Success &&
                (stored.value == ON || (stored.value == null && item.defaultOn))
        }
    }

    /** Locking hides the choices again until the next unlock. */
    fun forget() {
        states.values.forEach { it.value = false }
    }

    /** Applies at once; the stored choice survives restarts. */
    suspend fun set(item: SharedItem, on: Boolean): Outcome<Unit> {
        val saved = session.withStorage { storage ->
            withContext(dispatchers.io) {
                storage.database.chatDao().putSetting(SettingEntity(item.key, if (on) ON else OFF))
            }
        }
        if (saved is Outcome.Success) states.getValue(item).value = on
        return saved
    }

    private companion object {
        const val ON = "on"
        const val OFF = "off"
    }
}
