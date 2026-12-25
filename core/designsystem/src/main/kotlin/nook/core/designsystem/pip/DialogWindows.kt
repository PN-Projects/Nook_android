package nook.core.designsystem.pip

import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether any dialog or popup window of Nook is open (ADR-097 amendment M1). A Compose dialog, alert dialog or
 * dropdown menu is a window of its own, outside the activity window, so neither of the picture-in-picture blanking
 * layers (the skipped draw beneath a call or film, the opaque blank) reaches it: one left open would float over
 * another app. Every such window goes through a design-system wrapper (`NookDialog`, `NookAlertDialog`,
 * `NookDatePickerDialog`, `NookDropdownMenu`) that holds a [present] handle for as long as its window can exist, and
 * picture in picture is refused while [open], and an open window is closed if one appears (`PipPolicy`).
 *
 * A counter, like `ScreenCapture.protect`: each handle counts once however often it is closed. Main thread only (it
 * is UI state); JVM tests, which have no main looper, run inline. O(1) per operation.
 */
object DialogWindows {
    private var count = 0
    private val openFlow = MutableStateFlow(false)

    /** True while at least one [present] handle is open. */
    val open: StateFlow<Boolean> = openFlow.asStateFlow()

    /** Open handles; for tests. */
    internal val openHandles: Int get() = count

    /** Counts a dialog or popup window as open until the handle is closed; closing twice is harmless. */
    fun present(): AutoCloseable {
        checkMain()
        count++
        openFlow.value = true
        var closed = false
        return AutoCloseable {
            checkMain()
            if (!closed) {
                closed = true
                count = maxOf(0, count - 1)
                openFlow.value = count > 0
            }
        }
    }

    private fun checkMain() {
        val main = runCatching { Looper.getMainLooper() }.getOrNull()
        check(main == null || main.isCurrentThread) { "Invariant: DialogWindows is used on the main thread" }
    }
}
