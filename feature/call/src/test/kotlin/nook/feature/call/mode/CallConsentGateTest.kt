package nook.feature.call.mode

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The consent gate over a running call (ADR-121): a veil holds while any handle is open (counted, closes idempotent),
 * the same for an unrecorded call; and the call's own code honours both (a source check, since CallCoordinator needs
 * the whole room connection to run).
 */
class CallConsentGateTest {
    @Test
    fun `a veil holds while any handle is open, and a second close lifts nothing`() {
        val gate = CallConsentGate()
        assertFalse(gate.veiled.value)
        val first = gate.holdVeil()
        val second = gate.holdVeil()
        assertTrue(gate.veiled.value)
        first.close()
        first.close()
        assertTrue("a second close of the same handle must not lift the other hold", gate.veiled.value)
        second.close()
        assertFalse(gate.veiled.value)
    }

    @Test
    fun `an unrecorded hold is counted the same way`() {
        val gate = CallConsentGate()
        assertFalse(gate.unrecorded)
        val a = gate.holdUnrecorded()
        val b = gate.holdUnrecorded()
        a.close()
        a.close()
        assertTrue(gate.unrecorded)
        b.close()
        assertFalse(gate.unrecorded)
    }

    @Test
    fun `the call refuses the camera and the record while held, and hides the partner's picture`() {
        val main = File(root(), "feature/call/src/main/kotlin/nook/feature/call")
        val coordinator = File(main, "CallCoordinator.kt").readText()
        val setCamera = coordinator.substringAfter("fun setCamera(on: Boolean) {").substringBefore("}")
        assertTrue(setCamera.contains("if (on && !cameraAllowed()) return"))
        val record = coordinator.substringAfter("private suspend fun record(").substringBefore("private fun endCode")
        assertTrue(record.contains("if (unrecorded) return"))
        assertTrue(record.indexOf("if (unrecorded) return") < record.indexOf("appendSessionLog"))
        val module = File(main, "CallModule.kt").readText()
        assertTrue(module.contains("cameraAllowed = { !consent.veiled.value }"))
        assertTrue(module.contains("recorded = { !consent.unrecorded }"))
        assertTrue(module.contains("consent.veiled.filter { it }.collect { coordinator.setCamera(false) }"))
        val screen = File(main, "CallScreen.kt").readText()
        assertTrue(screen.contains("view.partner?.cameraOn == true && !veiled"))
        // One gate for the process: Hilt makes it a singleton by its own constructor.
        val gate = File(main, "mode/CallConsentGate.kt").readText()
        assertTrue(gate.contains("@Singleton\nclass CallConsentGate @Inject constructor()"))
    }

    private fun root(): File {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        return requireNotNull(dir)
    }
}
