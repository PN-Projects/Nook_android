package nook.app.perf

import android.app.Activity
import nook.core.common.log.NookLogger

/** Release builds watch no frames (ADR-111): JankStats is a debug-only dependency and release logs nothing. */
internal object FrameWatch {
    @Suppress("UNUSED_PARAMETER", "UnusedParameter")
    fun attach(activity: Activity, logger: NookLogger): AutoCloseable = AutoCloseable { }
}
