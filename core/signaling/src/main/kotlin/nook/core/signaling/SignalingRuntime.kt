package nook.core.signaling

import nook.core.signaling.mqtt.HiveMqRuntime

/**
 * Process-wide setup of the signaling stack (TEST_REPORT F9), called from Application.attachBaseContext so it runs
 * before any content provider and before any Netty class can load:
 * - turns off java.util.logging and removes its handlers (Netty's messages can carry addresses, CLAUDE.md rule 2);
 * - turns off Netty's leak detector;
 * - routes late RxJava errors to a counter instead of a crash.
 *
 * Opens no connection. Idempotent and thread-safe.
 */
object SignalingRuntime {
    fun install() = HiveMqRuntime.install()
}
