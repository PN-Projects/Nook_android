package nook.feature.planner.widget

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.platform.NookClock
import nook.core.protocol.chat.MessageId
import nook.core.shared.Entry
import nook.feature.planner.countdown.Countdown
import nook.feature.planner.countdown.CountdownCheck
import nook.feature.planner.countdown.CountdownWhen
import nook.feature.planner.countdown.LocalZone
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * ADR-114 with a fake home screen: countdowns are read only while Nook shows content and a widget exists; locking
 * drops the title at once and shows the kept number; discreet mode shows the number only; the kept value is a number
 * and a day; removing the last widget forgets it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CountdownWidgetsTest {
    private class FakeSurface : WidgetSurface {
        var widgets = 1
        val faces = mutableListOf<WidgetFace>()
        var tick: Long? = null
        var expiry: Long? = null
        var failShows = 0

        override fun installed() = widgets > 0

        override fun show(face: WidgetFace) {
            if (failShows > 0) {
                failShows--
                error("host refused")
            }
            faces += face
        }

        override fun armExpiry(atBootMillis: Long) {
            expiry = atBootMillis
        }

        override fun cancelExpiry() {
            expiry = null
        }

        override fun armTick(atMillis: Long) {
            tick = atMillis
        }

        override fun cancelTick() {
            tick = null
        }
    }

    private class FakeMemory : WidgetMemory {
        var value: LastDays? = null

        override fun read() = value

        override fun write(last: LastDays?) {
            value = last
        }
    }

    private class Clock(var now: Long) : NookClock {
        var boot = 0L

        override fun nowEpochMillis() = now

        override fun monotonicNanos() = 0L

        override fun bootElapsedMillis() = boot
    }

    private val today = LocalDate.of(2026, 12, 27)
    private val noon = today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() + 12 * 3_600_000L

    private inner class Harness(test: TestScope) {
        val surface = FakeSurface()
        val memory = FakeMemory()
        val shown = MutableStateFlow(false)
        val until = MutableStateFlow<Long?>(null)
        val wiped = MutableStateFlow(false)
        val discreet = MutableStateFlow(false)
        var zoneFails = false
        val list = MutableStateFlow(listOf(entry("Visit", today.plusDays(12))))
        var readers = 0
        var reads = 0
        val clock = Clock(noon)
        private val counted: Flow<List<Entry<Countdown>>> = list
            .onStart { readers++ }
            .onCompletion { readers-- }
        val widgets = CountdownWidgets(
            surface = surface,
            memory = memory,
            countdowns = counted.onStart { reads++ },
            gate = WidgetGate(shown, until, wiped),
            discreet = discreet,
            clock = clock,
            zone = LocalZone { if (zoneFails) error("no zone") else ZoneOffset.UTC },
            scope = test.backgroundScope,
        ).also { it.start() }

        fun last() = surface.faces.last()
    }

    private fun entry(title: String, date: LocalDate): Entry<Countdown> {
        val countdown = (Countdown.of(title, CountdownWhen.OnDay(date)) as CountdownCheck.Valid).countdown
        return Entry(MessageId.of(1, ByteArray(10)), countdown)
    }

    @Test
    fun `nothing is read while locked, and the title goes the moment Nook locks`() = runTest {
        val h = Harness(this)
        runCurrent()
        assertEquals("locked: not one read", 0, h.reads)
        assertEquals(WidgetFace.Brand, h.last())
        h.shown.value = true
        runCurrent()
        assertEquals(1, h.readers)
        assertEquals(WidgetFace.Titled("Visit", 12), h.last())
        assertEquals("a number and a day only", LastDays(12, today.toEpochDay()), h.memory.value)
        h.shown.value = false
        runCurrent()
        assertEquals("the list is no longer read", 0, h.readers)
        assertEquals(WidgetFace.Days(12), h.last())
    }

    @Test
    fun `a render after the lock never uses the list read before it`() = runTest {
        val h = Harness(this)
        h.shown.value = true
        runCurrent()
        h.shown.value = false
        // Before the collector sees the lock, a broadcast asks for an update: still the number only.
        h.widgets.render()
        assertEquals(WidgetFace.Days(12), h.last())
    }

    @Test
    fun `discreet mode shows the number only, at once`() = runTest {
        val h = Harness(this)
        h.shown.value = true
        runCurrent()
        h.discreet.value = true
        runCurrent()
        assertEquals(WidgetFace.Days(12), h.last())
        h.discreet.value = false
        runCurrent()
        assertEquals(WidgetFace.Titled("Visit", 12), h.last())
    }

    @Test
    fun `no widget means nothing read, kept or ticking, until one is added`() = runTest {
        val h = Harness(this)
        h.surface.widgets = 0
        h.shown.value = true
        runCurrent()
        assertEquals(0, h.reads)
        assertNull(h.memory.value)
        assertNull(h.surface.tick)
        h.surface.widgets = 1
        h.widgets.refresh()
        runCurrent()
        assertEquals(1, h.reads)
        assertEquals(WidgetFace.Titled("Visit", 12), h.last())
        val midnight = today.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        assertEquals("ticks at the next local midnight", midnight, h.surface.tick)
    }

    @Test
    fun `no countdown ahead clears the kept number, and removing the widget forgets it`() = runTest {
        val h = Harness(this)
        h.shown.value = true
        runCurrent()
        h.list.value = emptyList()
        runCurrent()
        assertEquals(WidgetFace.Brand, h.last())
        assertNull(h.memory.value)
        h.list.value = listOf(entry("Trip", today.plusDays(3)))
        runCurrent()
        assertEquals(LastDays(3, today.toEpochDay()), h.memory.value)
        h.widgets.removed()
        assertNull(h.memory.value)
        assertNull(h.surface.tick)
    }

    @Test
    fun `while locked the kept number counts down by the day`() = runTest {
        val h = Harness(this)
        h.shown.value = true
        runCurrent()
        h.shown.value = false
        runCurrent()
        h.clock.now = noon + 2 * 86_400_000L
        h.widgets.refresh()
        runCurrent()
        assertEquals(WidgetFace.Days(10), h.last())
    }

    @Test
    fun `a title never outlives the departure bound, even before the lock runs`() = runTest {
        // ADR-114, security review: the lock's timer may not have run (deep sleep, a frozen or killed process).
        val h = Harness(this)
        h.shown.value = true
        runCurrent()
        assertEquals(WidgetFace.Titled("Visit", 12), h.last())
        assertNull("in front: no expiry alarm", h.surface.expiry)
        // Nook leaves with a 30 s delay: the title may stay until then, with an alarm armed for that moment.
        h.clock.boot = 1_000
        h.until.value = 31_000
        runCurrent()
        assertEquals(WidgetFace.Titled("Visit", 12), h.last())
        assertEquals("an alarm for the bound, which survives the process", 31_000L, h.surface.expiry)
        // The bound passed; contentShown is still true (the timer is late). A broadcast's refresh draws no title.
        h.clock.boot = 31_000
        h.widgets.refresh()
        runCurrent()
        assertEquals(WidgetFace.Days(12), h.last())
        assertNull("no title, no expiry alarm", h.surface.expiry)
        // Back in Nook: the bound is cleared and the title returns.
        h.until.value = null
        runCurrent()
        assertEquals(WidgetFace.Titled("Visit", 12), h.last())
    }

    @Test
    fun `a wipe draws Nook and reads nothing kept`() = runTest {
        val h = Harness(this)
        h.shown.value = true
        runCurrent()
        assertEquals(LastDays(12, today.toEpochDay()), h.memory.value)
        // The wipe marks itself first, then locks; the preferences file goes with every other file.
        h.wiped.value = true
        h.shown.value = false
        runCurrent()
        assertEquals(WidgetFace.Brand, h.last())
        h.memory.value = null
        assertNull("no tick after a wipe", h.surface.tick)
        assertNull(h.surface.expiry)
        // A late broadcast still draws Nook, even if a stale preferences object still held the number.
        h.memory.value = LastDays(12, today.toEpochDay())
        h.widgets.refresh()
        runCurrent()
        assertEquals(WidgetFace.Brand, h.last())
        h.widgets.removed()
        assertEquals("removal after a wipe writes nothing back", LastDays(12, today.toEpochDay()), h.memory.value)
    }

    @Test
    fun `a fault while drawing shows Nook and the widget still follows the lock`() = runTest {
        val h = Harness(this)
        h.shown.value = true
        runCurrent()
        assertEquals(WidgetFace.Titled("Visit", 12), h.last())
        h.zoneFails = true
        h.discreet.value = true
        runCurrent()
        assertEquals("fail closed", WidgetFace.Brand, h.last())
        h.zoneFails = false
        h.surface.failShows = 1
        h.discreet.value = false
        runCurrent()
        // The title could not be drawn; the neutral face was. Then the lock still redraws: the collector lives.
        assertEquals(WidgetFace.Brand, h.last())
        h.shown.value = false
        runCurrent()
        assertEquals(WidgetFace.Days(12), h.last())
    }
}
