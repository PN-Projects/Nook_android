package nook.core.storage.notice

import android.annotation.SuppressLint
import android.content.Context

/**
 * The person's choice to hide message notifications, mirrored outside the encrypted database (ADR-083), so a closed,
 * locked Nook can honour it before anything can be decrypted: the Companion Link reads it before it shows a Waiting,
 * and the room connection before it announces that alerts would show. One flag with no content, in app-private
 * preferences that the phone wipe deletes.
 *
 * Fail closed: until a first unlock has written it, it reads as hidden.
 */
class NoticeMirror(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** Whether a first unlock has written the choice yet. */
    fun known(): Boolean = preferences.contains(HIDDEN)

    /** Hidden, or not yet known. */
    fun hidden(): Boolean = preferences.getBoolean(HIDDEN, true)

    /** Hiding is written to disk before this returns, so a process that dies at once still honours it. */
    @SuppressLint("ApplySharedPref") // Synchronous on purpose: a lost "hide" would show a notice (fail closed).
    fun remember(hidden: Boolean) {
        val edit = preferences.edit().putBoolean(HIDDEN, hidden)
        if (hidden) edit.commit() else edit.apply()
    }

    private companion object {
        const val FILE = "nook_chat_notice"
        const val HIDDEN = "hidden"
    }
}
