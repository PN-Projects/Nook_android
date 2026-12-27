package nook.core.testing

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import nook.core.location.BatterySource
import nook.core.location.BatteryState
import nook.core.location.LocationSource
import nook.core.location.SourceAccess
import nook.core.location.SourceEvent

/**
 * A [LocationSource] driven by the test (ADR-106): [emit] pushes an event to every running collector, [access] is
 * whatever the test sets, and [intervals] records each interval a collector asked for, so sampling plans can be
 * checked. [active] counts running collectors, so a test can prove that sampling stopped.
 */
class FakeLocationSource(var accessNow: SourceAccess = SourceAccess.Precise) : LocationSource {
    private val events = MutableSharedFlow<SourceEvent>(
        extraBufferCapacity = BUFFER,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val intervals = mutableListOf<Long>()
    var active = 0
        private set

    override fun access(): SourceAccess = accessNow

    override fun updates(intervalMillis: Long): Flow<SourceEvent> = events
        .onStart {
            intervals += intervalMillis
            active++
        }
        .onCompletion { active-- }

    fun emit(event: SourceEvent) {
        events.tryEmit(event)
    }

    private companion object {
        const val BUFFER = 64
    }
}

/** A [BatterySource] the test sets. */
class FakeBatterySource(var state: BatteryState = BatteryState(percent = 80, charging = false)) : BatterySource {
    override fun read(): BatteryState = state
}
