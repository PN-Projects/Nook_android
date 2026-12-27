package nook.core.location

import kotlinx.coroutines.flow.Flow

/** Whether positions can be had at all, and how finely. */
enum class SourceAccess {
    /** Precise location is granted and the location setting is on. */
    Precise,

    /** Only approximate location is granted (Android 12's choice); Nook then never offers Exact. */
    ApproximateOnly,

    /** The phone's location setting is off. */
    Off,

    /** No location permission. */
    Denied,
}

/** What a running sampling flow reports. */
sealed interface SourceEvent {
    class Fix(val fix: LocationFix) : SourceEvent {
        override fun toString(): String = "Fix(redacted)"
    }

    /** The location setting or every provider turned off: no fixes until [On]. */
    data object Off : SourceEvent

    data object On : SourceEvent

    /** Permission was withdrawn while sampling: the flow ends after this. */
    data object Denied : SourceEvent
}

/**
 * Positions from the platform's own location manager (LOCATION_SHARING.md section 4): never Play Services, never a
 * fused provider and never any proprietary location library. Implemented by [PlatformLocationSource]; faked in
 * tests (core:testing FakeLocationSource).
 */
interface LocationSource {
    /** Checked now, without side effects. O(1). */
    fun access(): SourceAccess

    /**
     * Cold: collecting starts platform updates at about [intervalMillis] and cancelling stops them, always. Conflated
     * (only the newest event waits), so a slow collector never builds a queue of positions.
     */
    fun updates(intervalMillis: Long): Flow<SourceEvent>
}

/** The battery level and charging state, read when a sampling plan is made. */
fun interface BatterySource {
    fun read(): BatteryState
}
