package nook.core.history

import nook.core.protocol.history.RestoreScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * The security delay's real-time wait and the stored scope's fallbacks (ADR-103 amendment, security review M3, M4):
 * a wait never counts more than the real time that passed, and a damaged value never widens or shortens anything.
 */
class RestoreWaitTest {
    @Test
    fun `a wall clock moved forward counts only what the boot clock saw`() {
        val wait = RestoreWait.start(HOUR, bootNow = 1_000, wallNow = WALL)
        val moved = wait.advance(bootNow = 1_000 + MINUTE, wallNow = WALL + 10 * HOUR)
        assertEquals(MINUTE, moved.waited)
        assertFalse(moved.done)
    }

    @Test
    fun `a wall clock moved back counts nothing until it moves again`() {
        val wait = RestoreWait.start(HOUR, bootNow = 0, wallNow = WALL)
        val back = wait.advance(bootNow = 10 * MINUTE, wallNow = WALL - HOUR)
        assertEquals(0, back.waited)
        assertEquals(5 * MINUTE, back.advance(15 * MINUTE, WALL - HOUR + 5 * MINUTE).waited)
    }

    @Test
    fun `a reboot counts only the time since that boot`() {
        val wait = RestoreWait.start(HOUR, bootNow = 50 * MINUTE, wallNow = WALL)
        val before = wait.advance(bootNow = 55 * MINUTE, wallNow = WALL + 5 * MINUTE)
        // The phone restarts; three minutes after boot it looks again, an hour of wall time later.
        val after = before.advance(bootNow = 3 * MINUTE, wallNow = WALL + HOUR)
        assertEquals(8 * MINUTE, after.waited)
    }

    @Test
    fun `waiting never counts more than real time, whatever the clocks do`() {
        val random = Random(7)
        repeat(RUNS) {
            var real = 0L
            var boot = random.nextLong(0, HOUR)
            var wall = WALL
            var wait = RestoreWait.start(DAY, boot, wall)
            repeat(STEPS) {
                val step = random.nextLong(0, 2 * HOUR)
                real += step
                if (random.nextInt(8) == 0) boot = random.nextLong(0, step + 1) else boot += step
                wall += step + if (random.nextInt(4) == 0) random.nextLong(-DAY, DAY) else 0
                wait = wait.advance(boot, wall)
                assertTrue(wait.waited <= minOf(real, DAY))
            }
            assertEquals(wait.waited, RestoreWait.decode(wait.encode())?.waited)
        }
    }

    @Test
    fun `waits that were not written by encode do not read`() {
        for (text in listOf(null, "", "1,2,3", "5,6,0,0", "-1,0,0,0", "1,x,0,0", "9".repeat(200))) {
            assertNull(text, RestoreWait.decode(text))
        }
    }

    @Test
    fun `no stored scope is Everything, a damaged one the narrowest`() {
        assertEquals(RestoreScope.EVERYTHING, RestoreScopes.stored(null))
        assertEquals(RestoreScope.CHAT_ONLY, RestoreScopes.stored("1,1,1,,x"))
        assertEquals(RestoreScope.CHAT_ONLY, RestoreScopes.stored("garbage"))
        val chosen = RestoreScope(media = false, stickers = true, collections = false, from = 5, to = 9)
        assertEquals(chosen, RestoreScopes.stored(RestoreScopes.encode(chosen)))
    }

    @Test
    fun `a damaged delay setting is the longest, none stored is no delay`() {
        assertEquals(RestoreDelay.None, RestoreDelay.of(null))
        assertEquals(RestoreDelay.OneDay, RestoreDelay.of("Forever"))
        assertEquals(RestoreDelay.FourHours, RestoreDelay.of(RestoreDelay.FourHours.name))
    }

    private companion object {
        const val WALL = 1_767_225_600_000L
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
        const val RUNS = 200
        const val STEPS = 50
    }
}
