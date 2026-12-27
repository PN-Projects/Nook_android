package nook.app.perf

import android.os.StrictMode

/**
 * Debug builds only (ADR-111): StrictMode reports disk and network access on the main thread, and leaked closeables
 * and activities, to logcat. Penalty log only: a violation is a bug to fix, not a crash. StrictMode's reports carry
 * stack traces of Nook's own code and never message content or addresses. Release builds install nothing.
 */
internal object DebugChecks {
    fun install() {
        StrictMode.setThreadPolicy(
            StrictMode.ThreadPolicy.Builder()
                .detectDiskReads()
                .detectDiskWrites()
                .detectNetwork()
                .detectCustomSlowCalls()
                .penaltyLog()
                .build(),
        )
        StrictMode.setVmPolicy(
            StrictMode.VmPolicy.Builder()
                .detectLeakedClosableObjects()
                .detectActivityLeaks()
                .detectLeakedRegistrationObjects()
                .penaltyLog()
                .build(),
        )
    }
}
