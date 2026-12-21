package nook.core.signaling.mqtt

import io.reactivex.plugins.RxJavaPlugins
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Process-wide settings the MQTT stack needs, applied once:
 * - Netty logs through java.util.logging, which reaches logcat on Android, and its messages can carry addresses.
 *   The **root** java.util.logging logger is switched off (CLAUDE.md rule 2), not "io.netty": in the release build
 *   R8 renames Netty's classes, so its loggers (named after their classes) no longer sit under "io.netty" and the
 *   narrower switch missed them (found by the release end-to-end run). Nothing in Nook logs through
 *   java.util.logging, so silencing the root costs nothing. The reference is held so the level setting cannot be
 *   garbage collected. HiveMQ itself logs through SLF4J when present, which this app does not ship, so it is silent.
 * - Netty's leak detector is switched off before any Netty class loads: it samples buffers and reports through the
 *   (silenced) logger, so it only costs time and memory in a shipped app.
 * - Installed at process start by [nook.core.signaling.SignalingRuntime] (TEST_REPORT F9), so even a Netty class
 *   loaded before the first connection finds logging already off; the transport installs it again, idempotently.
 * - RxJava reports errors that arrive after a subscriber is gone to the global handler, which by default crashes
 *   the process. Every MQTT operation already has a typed result, so these are only counted in
 *   [undeliverableErrors] (for the diagnostics screen), never logged: they can carry addresses.
 */
internal object HiveMqRuntime {
    private val root: Logger = Logger.getLogger("")
    private val undeliverable = AtomicLong()

    @Volatile
    private var installed = false

    val undeliverableErrors: Long get() = undeliverable.get()

    @Synchronized
    fun install() {
        if (installed) return
        root.level = Level.OFF
        // Without handlers nothing is published even if a library later raises some logger's level (review L4/F9).
        root.handlers.forEach(root::removeHandler)
        System.setProperty(LEAK_DETECTION_PROPERTY, "disabled")
        RxJavaPlugins.setErrorHandler { undeliverable.incrementAndGet() }
        installed = true
    }

    const val LEAK_DETECTION_PROPERTY = "io.netty.leakDetection.level"
}
