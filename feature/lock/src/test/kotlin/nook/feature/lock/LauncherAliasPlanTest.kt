package nook.feature.lock

import android.content.pm.PackageManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-112: the neutral launcher entry is switched without ever leaving Nook with no launcher entry. */
class LauncherAliasPlanTest {
    @Test
    fun `the entry to show is enabled before the other is disabled`() {
        LauncherEntry.entries.forEach { target ->
            val steps = LauncherAliasPlan.steps(target)
            assertEquals(listOf(target to true), steps.take(1))
            assertEquals(2, steps.size)
            assertEquals(LauncherEntry.entries.toSet(), steps.map { it.first }.toSet())
            assertEquals(false, steps[1].second)
        }
    }

    @Test
    fun `a switch cut short after any step still leaves at least one entry enabled`() {
        // Start from either entry, apply only a prefix of the steps toward either target: one entry stays enabled.
        LauncherEntry.entries.forEach { start ->
            LauncherEntry.entries.forEach { target ->
                val steps = LauncherAliasPlan.steps(target)
                (0..steps.size).forEach { applied ->
                    val enabled = LauncherEntry.entries.associateWith { it == start }.toMutableMap()
                    steps.take(applied).forEach { (which, on) -> enabled[which] = on }
                    assertTrue("start=$start target=$target applied=$applied", enabled.values.any { it })
                }
            }
        }
    }

    @Test
    fun `the plain icon reads on only when the neutral alias is enabled and the ordinary one disabled`() {
        val states = ComponentState.entries
        states.forEach { standard ->
            states.forEach { discreet ->
                val standardOn = standard != ComponentState.Disabled
                val discreetOn = discreet == ComponentState.Enabled
                val expected = when {
                    discreetOn && !standardOn -> LauncherReading.Discreet
                    standardOn && !discreetOn -> LauncherReading.Standard
                    else -> LauncherReading.Incomplete
                }
                val actual = LauncherAliasPlan.current(standard, discreet)
                assertEquals("standard=$standard discreet=$discreet", expected, actual)
            }
        }
        // Manifest defaults: the ordinary entry only.
        assertEquals(
            LauncherReading.Standard,
            LauncherAliasPlan.current(ComponentState.Default, ComponentState.Default),
        )
    }

    @Test
    fun `a switch cut short with both entries enabled never reads as the plain icon`() {
        // Security review (ADR-112): both icons on the home screen must not be shown to the person as "plain icon on".
        listOf(ComponentState.Enabled, ComponentState.Default).forEach { standard ->
            val reading = LauncherAliasPlan.current(standard, ComponentState.Enabled)
            assertEquals(LauncherReading.Incomplete, reading)
            assertNotEquals(LauncherReading.Discreet, reading)
        }
    }

    @Test
    fun `only a mixed state is repaired, toward the last choice or else the ordinary entry`() {
        LauncherEntry.entries.forEach { intended ->
            assertEquals(intended, LauncherAliasPlan.repair(LauncherReading.Incomplete, intended))
            listOf(LauncherReading.Standard, LauncherReading.Discreet, LauncherReading.Unknown).forEach {
                assertNull(LauncherAliasPlan.repair(it, intended))
            }
        }
        assertEquals(LauncherEntry.Standard, LauncherAliasPlan.repair(LauncherReading.Incomplete, null))
    }

    @Test
    fun `package manager states map fail closed to off`() {
        assertEquals(ComponentState.Default, LauncherAliasPlan.state(PackageManager.COMPONENT_ENABLED_STATE_DEFAULT))
        assertEquals(ComponentState.Enabled, LauncherAliasPlan.state(PackageManager.COMPONENT_ENABLED_STATE_ENABLED))
        listOf(
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER,
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED,
            -1,
            Int.MAX_VALUE,
        ).forEach { assertEquals(ComponentState.Disabled, LauncherAliasPlan.state(it)) }
    }
}
