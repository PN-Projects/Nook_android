package nook.feature.lock

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import nook.core.testing.TestDispatcherProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-112 security review: the plain-icon switch fails closed and finishes a switch cut short. */
class LauncherIconTest {
    private class FakeComponents : LauncherComponents {
        val enabled = mutableMapOf(LauncherEntry.Standard to true, LauncherEntry.Discreet to false)
        var failSetOf: LauncherEntry? = null
        var failReads = false
        var failure: RuntimeException = SecurityException("refused")

        override fun state(which: LauncherEntry): ComponentState {
            if (failReads) throw failure
            return if (enabled.getValue(which)) ComponentState.Enabled else ComponentState.Disabled
        }

        override fun set(which: LauncherEntry, enabled: Boolean) {
            if (which == failSetOf) throw failure
            this.enabled[which] = enabled
        }
    }

    private class FakeIntent(var value: LauncherEntry? = null) : LauncherIntent {
        override fun get(): LauncherEntry? = value

        override fun set(target: LauncherEntry) {
            value = target
        }
    }

    private fun TestScope.icon(components: LauncherComponents, intent: LauncherIntent = FakeIntent()) =
        LauncherIcon(components, intent, TestDispatcherProvider(StandardTestDispatcher(testScheduler)))

    @Test
    fun `nothing is read until the first refresh, which reads the manifest default as off`() = runTest {
        val icon = icon(FakeComponents())
        assertNull(icon.current.value)
        icon.refresh()
        assertEquals(LauncherReading.Standard, icon.current.value)
    }

    @Test
    fun `a full switch reads on and back off`() = runTest {
        val components = FakeComponents()
        val intent = FakeIntent()
        val icon = icon(components, intent)
        assertTrue(icon.show(LauncherEntry.Discreet))
        assertEquals(LauncherReading.Discreet, icon.current.value)
        assertEquals(LauncherEntry.Discreet, intent.value)
        assertTrue(icon.show(LauncherEntry.Standard))
        assertEquals(LauncherReading.Standard, icon.current.value)
    }

    @Test
    fun `a refused second step reports failure and never reads as on`() = runTest {
        listOf(SecurityException("x"), IllegalArgumentException("x"), IllegalStateException("binder")).forEach {
            val components = FakeComponents().apply {
                failSetOf = LauncherEntry.Standard
                failure = it
            }
            val icon = icon(components)
            assertFalse(icon.show(LauncherEntry.Discreet))
            // Both entries are enabled: the "Nook" icon still shows, so the switch must not say "plain icon on".
            assertEquals(LauncherReading.Incomplete, icon.current.value)
        }
    }

    @Test
    fun `a crash between the two steps is finished toward the last choice at the next start`() = runTest {
        // The process died after enabling the neutral alias and before disabling the ordinary one.
        val components = FakeComponents().apply { enabled[LauncherEntry.Discreet] = true }
        val icon = icon(components, FakeIntent(LauncherEntry.Discreet))
        icon.refresh()
        assertEquals(LauncherReading.Discreet, icon.current.value)
        assertEquals(false, components.enabled[LauncherEntry.Standard])

        val back = FakeComponents().apply { enabled[LauncherEntry.Discreet] = true }
        val off = icon(back, FakeIntent(LauncherEntry.Standard))
        off.refresh()
        assertEquals(LauncherReading.Standard, off.current.value)
        assertEquals(false, back.enabled[LauncherEntry.Discreet])
    }

    @Test
    fun `a mixed state with no recorded choice returns to the ordinary entry`() = runTest {
        val components = FakeComponents().apply { enabled[LauncherEntry.Discreet] = true }
        val icon = icon(components, FakeIntent(null))
        icon.refresh()
        assertEquals(LauncherReading.Standard, icon.current.value)
    }

    @Test
    fun `an unreadable state is unknown, not a crash and not on`() = runTest {
        val components = FakeComponents().apply {
            failReads = true
            failure = IllegalStateException("binder died")
        }
        val icon = icon(components)
        icon.refresh()
        assertEquals(LauncherReading.Unknown, icon.current.value)
        assertFalse(icon.show(LauncherEntry.Discreet))
        assertEquals(LauncherReading.Unknown, icon.current.value)
    }
}
