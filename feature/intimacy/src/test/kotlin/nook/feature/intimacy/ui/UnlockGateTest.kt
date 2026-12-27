package nook.feature.intimacy.ui

import androidx.lifecycle.Lifecycle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Re-review L1: a credential prompt that succeeds only unlocks the section while the page is still started. If the
 * app stopped between the prompt's success and the coroutine resuming, its ON_STOP lock already ran and the section
 * must stay locked.
 */
class UnlockGateTest {
    @Test
    fun `a passed prompt unlocks only while the page is started`() {
        assertTrue(mayUnlockAfterPrompt(passed = true, state = Lifecycle.State.STARTED))
        assertTrue(mayUnlockAfterPrompt(passed = true, state = Lifecycle.State.RESUMED))
        for (state in listOf(Lifecycle.State.CREATED, Lifecycle.State.INITIALIZED, Lifecycle.State.DESTROYED)) {
            assertFalse("unlocked in $state", mayUnlockAfterPrompt(passed = true, state = state))
        }
        for (state in Lifecycle.State.entries) {
            assertFalse(mayUnlockAfterPrompt(passed = false, state = state))
        }
    }

    @Test
    fun `the locked page asks the gate before every unlock`() {
        val screen = File(FEATURE, "kotlin/nook/feature/intimacy/ui/JustUsScreen.kt").readText()
        val page = screen.substringAfter("private fun LockedPage(").substringBefore("\n}\n")
        // Exactly one unlock call, and it sits behind the gate.
        assertEquals(1, Regex("""viewModel\.unlock\(\)""").findAll(page).count())
        assertTrue(page.contains("if (mayUnlockAfterPrompt(passed, lifecycle.currentState)) viewModel.unlock()"))
    }

    private companion object {
        /** The module's main sources, found from the project root whatever the working directory. */
        val FEATURE: File by lazy {
            var dir: File? = File("").absoluteFile
            while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
            File(requireNotNull(dir) { "project root not found" }, "feature/intimacy/src/main")
        }
    }
}
