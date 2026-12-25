package nook.feature.lock

import android.content.Context
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * "Shake to lock" (FR-SEC-6, ADR-098 item 3): off by default, as a shake can happen by accident and locking ends a
 * running call (ADR-061). One switch, not personal data, so an app-private preferences file holds it; it is written
 * synchronously and deleted by a wipe with every preferences file. Read once at construction (a tiny file). O(1).
 */
@Singleton
class PanicSettings @Inject constructor(@ApplicationContext context: Context) {
    private val preferences = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    private val shake = MutableStateFlow(preferences.getBoolean(KEY_SHAKE, DEFAULT_SHAKE))

    val shakeToLock: StateFlow<Boolean> = shake.asStateFlow()

    fun setShakeToLock(on: Boolean) {
        preferences.edit(commit = true) { putBoolean(KEY_SHAKE, on) }
        shake.value = on
    }

    private companion object {
        const val FILE = "nook_panic"
        const val KEY_SHAKE = "shake_to_lock"
        const val DEFAULT_SHAKE = false
    }
}
