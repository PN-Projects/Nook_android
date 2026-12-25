package nook.core.storage

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.storage.sharing.SharedItem
import nook.core.storage.sharing.SharingRows
import nook.core.storage.sharing.SharingSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sharing choices (COUPLE_FEATURES.md section 4, FR-LD-13, ADR-092): defaults, off until read, "Pause all
 * sharing" turning every item off at once while keeping each choice, and failing closed on storage errors.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SharingSettingsTest {
    private class MemoryRows : SharingRows {
        val rows = HashMap<String, String>()
        var failReads = false

        override suspend fun read(key: String): Outcome<String?> =
            if (failReads) failure(ErrorCode.STORAGE_IO) else Outcome.Success(rows[key])

        override suspend fun write(key: String, value: String): Outcome<Unit> {
            rows[key] = value
            return Outcome.Success(Unit)
        }
    }

    private val unlocked = MutableStateFlow(false)
    private val rows = MemoryRows()

    private fun TestScope.settings(): SharingSettings =
        SharingSettings(rows, unlocked, backgroundScope).also { runCurrent() }

    private fun SharingSettings.sharedNow(): Map<SharedItem, Boolean> =
        SharedItem.entries.associateWith { shared(it).value }

    @Test
    fun `nothing is shared until storage unlocks and the choices are read`() = runTest {
        val settings = settings()
        assertFalse(settings.ready.value)
        assertTrue(settings.sharedNow().values.none { it })
        unlocked.value = true
        runCurrent()
        assertTrue(settings.ready.value)
        // Defaults: the presence-like items are on, everything that tells the partner about the person's day is off.
        assertTrue(settings.shared(SharedItem.Presence).value)
        assertFalse(settings.shared(SharedItem.LocalTime).value)
        assertFalse(settings.shared(SharedItem.SleepWindow).value)
        assertFalse(settings.shared(SharedItem.EarlyTexts).value)
        unlocked.value = false
        runCurrent()
        assertFalse(settings.ready.value)
        assertTrue(settings.sharedNow().values.none { it })
    }

    @Test
    fun `pause all turns every item off at once and keeps each choice`() = runTest {
        unlocked.value = true
        val settings = settings()
        settings.set(SharedItem.LocalTime, true)
        settings.set(SharedItem.SleepWindow, true)
        assertTrue(settings.shared(SharedItem.LocalTime).value)
        assertEquals(Outcome.Success(Unit), settings.setPaused(true))
        assertTrue(settings.paused.value)
        assertTrue("every item, presence included", settings.sharedNow().values.none { it })
        assertTrue(settings.choice(SharedItem.LocalTime).value)
        assertTrue(settings.choice(SharedItem.Presence).value)
        // A choice made while paused is kept and still shares nothing.
        settings.set(SharedItem.TypingAndRead, false)
        assertFalse(settings.shared(SharedItem.Presence).value)
        settings.setPaused(false)
        assertTrue(settings.shared(SharedItem.LocalTime).value)
        assertTrue(settings.shared(SharedItem.SleepWindow).value)
        assertTrue(settings.shared(SharedItem.Presence).value)
        assertFalse(settings.shared(SharedItem.TypingAndRead).value)
    }

    @Test
    fun `the pause survives a restart`() = runTest {
        unlocked.value = true
        settings().apply {
            set(SharedItem.LocalTime, true)
            setPaused(true)
        }
        val again = settings()
        assertTrue(again.ready.value)
        assertTrue(again.paused.value)
        assertFalse(again.shared(SharedItem.LocalTime).value)
        assertTrue(again.choice(SharedItem.LocalTime).value)
    }

    @Test
    fun `a storage failure fails closed and never reads as ready`() = runTest {
        rows.rows["share.localTime"] = "on"
        rows.failReads = true
        unlocked.value = true
        val settings = settings()
        assertFalse(settings.ready.value)
        assertTrue(settings.sharedNow().values.none { it })
    }
}
