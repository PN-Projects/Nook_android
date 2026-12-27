package nook.feature.planner.widget

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import nook.core.common.platform.NookClock
import nook.core.shared.Entry
import nook.feature.planner.countdown.Countdown
import nook.feature.planner.countdown.LocalZone

/** Where the widget is drawn (ADR-114): the home screen through AppWidgetManager, or a fake in tests. */
interface WidgetSurface {
    /** Whether any countdown widget is on a home screen; nothing is read or kept without one. */
    fun installed(): Boolean

    fun show(face: WidgetFace)

    /** An inexact, non-waking tick at [atMillis] (wall time), so the number changes after midnight. */
    fun armTick(atMillis: Long)

    fun cancelTick()

    /**
     * A non-waking redraw at [atBootMillis] (boot-elapsed, SystemClock.elapsedRealtime), when a title must leave the
     * home screen (StorageSession.contentShownUntil). An alarm, not a coroutine: it survives process death and a
     * frozen process, and the redraw it starts checks the bound itself.
     */
    fun armExpiry(atBootMillis: Long)

    fun cancelExpiry()
}

/**
 * What decides whether the widget may draw content (ADR-114), all from StorageSession: [shown] (contentShown,
 * ADR-084), [shownUntil] (contentShownUntil, the boot-clock bound of a departure) and [wiped] (isWiped).
 */
class WidgetGate(
    val shown: StateFlow<Boolean>,
    val shownUntil: StateFlow<Long?>,
    val wiped: StateFlow<Boolean>,
)

/** The widget's one kept value (ADR-114): a number only, in app-private preferences. */
interface WidgetMemory {
    fun read(): LastDays?

    /** Null clears it. */
    fun write(last: LastDays?)
}

/**
 * The privacy-safe home screen widget (ADR-114, COUPLE_FEATURES.md A5, ROADMAP M9D).
 *
 * - Countdowns are read only while Nook shows content ([WidgetGate.shown], StorageSession.contentShown, ADR-084) and
 *   a widget is on a home screen; the moment content stops showing, the list in memory is dropped and the widget
 *   falls back to the last number ([WidgetRules.face]). Nothing is read while Nook is locked.
 * - Away from Nook with a lock delay, content counts as hidden from [WidgetGate.shownUntil] on (boot clock), whether
 *   or not the lock's own timer has run (deep sleep, a frozen or killed process); a title is drawn only with a
 *   non-waking alarm armed for that time ([WidgetSurface.armExpiry]), so the title leaves even if this process never
 *   runs again.
 * - After "Wipe this phone" ([WidgetGate.wiped]) the widget says "Nook" and reads and keeps nothing.
 * - A fault while drawing draws "Nook" (fail closed) and never stops the collectors.
 * - Discreet mode (ADR-098) shows the number only.
 * - The only value kept outside the encrypted database is that number and its day ([WidgetMemory]).
 * - Updates: whenever the list, the lock or discreet mode changes while Nook runs; otherwise the system's update
 *   period, the widget being added, and an inexact non-waking alarm at local midnight ([WidgetSurface.armTick]).
 *   No exact alarm, no WorkManager.
 *
 * [render] is synchronized: it runs from the collectors and from the provider's broadcasts. O(n log n) per render for
 * n ≤ CountdownLimits.MAX_SHOWN countdowns while content shows, O(1) otherwise.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CountdownWidgets(
    private val surface: WidgetSurface,
    private val memory: WidgetMemory,
    private val countdowns: Flow<List<Entry<Countdown>>>,
    gate: WidgetGate,
    private val discreet: StateFlow<Boolean>,
    private val clock: NookClock,
    private val zone: LocalZone,
    private val scope: CoroutineScope,
) {
    private val shown = gate.shown
    private val shownUntil = gate.shownUntil
    private val wiped = gate.wiped
    private val nudges = MutableStateFlow(0)
    private val lock = Any()

    /** The countdowns read while content shows; null otherwise (never kept behind the lock). */
    @Volatile
    private var entries: List<Entry<Countdown>>? = null

    fun start() {
        scope.launch {
            combine(shown, nudges) { open, _ -> open && surface.installed() }
                .distinctUntilChanged()
                .flatMapLatest<Boolean, List<Entry<Countdown>>?> { reading ->
                    if (reading) countdowns else flowOf(null)
                }
                .collect { list ->
                    entries = list
                    render()
                }
        }
        // Discreet mode, the departure bound and a wipe apply at once; their first values are drawn above.
        scope.launch {
            merge(discreet.drop(1).map { }, shownUntil.drop(1).map { }, wiped.drop(1).map { })
                .collect { render() }
        }
    }

    /** The system asked for an update (added, update period, midnight tick, boot): draw from what is known now. */
    fun refresh() {
        nudges.update { it + 1 }
        render()
    }

    /** The last widget was removed: the kept number goes and the tick stops. */
    fun removed() {
        synchronized(lock) {
            guarded {
                // After a wipe the preferences file is gone; writing would only create it again.
                if (!wiped.value) memory.write(null)
                surface.cancelTick()
                surface.cancelExpiry()
            }
        }
    }

    /**
     * Draws the widget from the current state; nothing when no widget is installed. Never throws a RuntimeException:
     * a fault draws "Nook" instead, so a collector that calls this keeps following the lock.
     */
    fun render() {
        synchronized(lock) {
            guarded { renderLocked() }
        }
    }

    /** Caller holds [lock]. */
    private fun renderLocked() {
        if (wiped.value) {
            // Nothing of Nook stays on the home screen after a wipe; nothing kept is read (ADR-114).
            entries = null
            surface.cancelTick()
            surface.cancelExpiry()
            surface.show(WidgetFace.Brand)
            return
        }
        if (!surface.installed()) {
            surface.cancelTick()
            surface.cancelExpiry()
            return
        }
        val now = clock.nowEpochMillis()
        val here = zone.current()
        val today = WidgetRules.epochDay(now, here)
        val until = shownUntil.value
        // Fail closed: a list is used only while content shows now, whatever was read before, and never past the
        // bound of a departure, even if the lock's timer has not run yet.
        val list = entries.takeIf { shown.value && (until == null || clock.bootElapsedMillis() < until) }
        val next = list?.let { WidgetRules.next(it, now, here) }
        if (list != null) memory.write(WidgetRules.memory(next, today))
        val face = WidgetRules.face(list != null, discreet.value, next, memory.read(), today)
        // The expiry is armed before a title is drawn: if arming fails, the fault draws "Nook" instead.
        if (face is WidgetFace.Titled && until != null) surface.armExpiry(until) else surface.cancelExpiry()
        surface.show(face)
        surface.armTick(WidgetRules.nextMidnight(now, here))
    }

    /** Runs [block]; on any RuntimeException draws "Nook" (fail closed), itself guarded. Caller holds [lock]. */
    @Suppress("TooGenericExceptionCaught", "SwallowedException") // A widget fault must never end the collectors.
    private inline fun guarded(block: () -> Unit) {
        try {
            block()
        } catch (fault: RuntimeException) {
            try {
                surface.show(WidgetFace.Brand)
            } catch (_: RuntimeException) {
                // The home screen refused even the neutral face: the next update draws again.
            }
        }
    }
}
