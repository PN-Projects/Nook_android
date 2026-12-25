package nook.core.storage

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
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

        /** When set, a read of [heldKey] takes its value and then waits here before returning it. */
        var hold: CompletableDeferred<Unit>? = null
        var heldKey: String? = null

        override suspend fun read(key: String): Outcome<String?> {
            if (failReads) return failure(ErrorCode.STORAGE_IO)
            val value = rows[key]
            if (key == heldKey) hold?.await()
            return Outcome.Success(value)
        }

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
    fun `only local time and sleep hours end with the pairing`() {
        assertEquals(listOf("share.localTime", "share.sleepWindow"), SharedItem.PAIRING_SCOPED_KEYS)
    }

    @Test
    fun `a pairing reset turns the old partner's consent off before it runs and keeps the phone's own choices`() =
        runTest {
            unlocked.value = true
            val settings = settings()
            settings.set(SharedItem.LocalTime, true)
            settings.set(SharedItem.SleepWindow, true)
            settings.set(SharedItem.Presence, false)
            var seenDuringReset: Boolean? = null
            val result = settings.resettingPairing {
                seenDuringReset = settings.shared(SharedItem.LocalTime).value ||
                    settings.shared(SharedItem.SleepWindow).value
                // What PairingDao.resetPairingData does to these rows.
                SharedItem.PAIRING_SCOPED_KEYS.forEach { rows.rows.remove(it) }
                Outcome.Success(Unit)
            }
            assertEquals(Outcome.Success(Unit), result)
            assertEquals("off before the rows go", false, seenDuringReset)
            assertTrue(settings.ready.value)
            assertFalse(settings.choice(SharedItem.LocalTime).value)
            assertFalse(settings.choice(SharedItem.SleepWindow).value)
            assertFalse("the phone's own choice stays", settings.choice(SharedItem.Presence).value)
            assertTrue(settings.choice(SharedItem.TypingAndRead).value)
            // A new partner starts from the defaults: nothing about the person's day is shared.
            val next = settings()
            assertFalse(next.shared(SharedItem.LocalTime).value)
            assertFalse(next.shared(SharedItem.SleepWindow).value)
        }

    @Test
    fun `a pairing reset that fails brings the kept choices back`() = runTest {
        unlocked.value = true
        val settings = settings()
        settings.set(SharedItem.LocalTime, true)
        val result = settings.resettingPairing { failure(ErrorCode.STORAGE_IO) }
        assertTrue(result is Outcome.Failure)
        assertTrue(settings.shared(SharedItem.LocalTime).value)
    }

    @Test
    fun `a pause pressed while the choices are being read stays on`() = runTest {
        val settings = settings()
        val gate = CompletableDeferred<Unit>()
        rows.hold = gate
        rows.heldKey = "share.pausedAll"
        // The reload reads the pause row as not paused, then waits.
        unlocked.value = true
        runCurrent()
        val pausing = backgroundScope.launch { settings.setPaused(true) }
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertTrue(pausing.isCompleted)
        assertEquals("on", rows.rows["share.pausedAll"])
        assertTrue("the stale read never undoes the pause", settings.paused.value)
        assertTrue(settings.sharedNow().values.none { it })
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
