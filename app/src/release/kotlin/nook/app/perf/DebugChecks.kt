package nook.app.perf

/** Release builds install no StrictMode policy (ADR-111): it is a developer tool and logs to logcat. */
internal object DebugChecks {
    fun install() = Unit
}
