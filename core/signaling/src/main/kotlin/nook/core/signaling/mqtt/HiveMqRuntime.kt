package nook.core.signaling.mqtt

import io.reactivex.plugins.RxJavaPlugins
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Process-wide settings the MQTT stack needs, applied once:
 * - Netty logs through java.util.logging, which reaches logcat on Android, and its messages can carry addresses.
 *   The "io.netty" logger is switched off (CLAUDE.md rule 2); the reference is held so the level setting cannot be
 *   garbage collected. HiveMQ itself logs through SLF4J when present, which this app does not ship, so it is silent.
 * - RxJava reports errors that arrive after a subscriber is gone to the global handler, which by default crashes
 *   the process. Every MQTT operation already has a typed result, so these are only counted in
 *   [undeliverableErrors] (for the diagnostics screen), never logged: they can carry addresses.
 */
internal object HiveMqRuntime {
    private val netty: Logger = Logger.getLogger("io.netty")
    private val undeliverable = AtomicLong()

    @Volatile
    private var installed = false

    val undeliverableErrors: Long get() = undeliverable.get()

    @Synchronized
    fun install() {
        if (installed) return
        netty.level = Level.OFF
        RxJavaPlugins.setErrorHandler { undeliverable.incrementAndGet() }
        installed = true
    }
}
