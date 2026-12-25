package nook.core.storage.notice

import android.annotation.SuppressLint
import android.content.Context

/**
 * "Cancel restore" pressed on the security delay's notice (ADR-103 amendment), kept outside the encrypted database so
 * a locked Nook can record it: the restore engine then sends nothing but Cancel until it has ended the restore at the
 * next unlock. One switch with no content (SECURITY_AND_THREAT_MODEL.md section 4.5), in app-private preferences that
 * the phone wipe deletes.
 */
class RestoreCancelMirror(context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun requested(): Boolean = preferences.getBoolean(REQUESTED, false)

    /** Written to disk before this returns: a lost cancel would let the restore start (fail closed). */
    @SuppressLint("ApplySharedPref")
    fun request() {
        preferences.edit().putBoolean(REQUESTED, true).commit()
    }

    @SuppressLint("ApplySharedPref") // Synchronous so a cleared request never comes back after a process death.
    fun clear() {
        preferences.edit().remove(REQUESTED).commit()
    }

    private companion object {
        const val FILE = "nook_restore"
        const val REQUESTED = "cancel_requested"
    }
}
