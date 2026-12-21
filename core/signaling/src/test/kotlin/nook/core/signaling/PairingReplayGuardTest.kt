package nook.core.signaling

import nook.core.signaling.PairingReplayGuard.Verdict
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The pairing replay guard (ADR-047 item 5): exact duplicates are refused, entries age out by the local clock, and
 * nothing a frame carries can raise the floor.
 */
class PairingReplayGuardTest {
    private val now = 1_767_225_600_000L
    private val base = now * 1024
    private val tag = ByteArray(16) { 7 }

    @Test
    fun `exact duplicates are refused, out of order counters are not`() {
        val guard = PairingReplayGuard(capacity = 4)
        assertEquals(Verdict.Accepted, guard.check(base + 10, tag, now))
        assertEquals(Verdict.Accepted, guard.check(base + 5, tag, now))
        assertEquals(Verdict.Accepted, guard.check(base + 7, tag, now))
        assertEquals(Verdict.Replayed, guard.check(base + 10, tag, now))
        assertEquals(Verdict.Replayed, guard.check(base + 5, tag, now))
    }

    @Test
    fun `more than capacity high counters never lift a floor, and a full guard says so`() {
        // Re-review H1: capacity + 1 forged far-future counters used to lift the floor above honest traffic.
        val guard = PairingReplayGuard(capacity = 4)
        repeat(4) { assertEquals(Verdict.Accepted, guard.check(Long.MAX_VALUE - it, tag, now)) }
        assertEquals("full is reported, not evicted", Verdict.Full, guard.check(Long.MAX_VALUE - 4, tag, now))
        // Far-future counters never reach the guard in practice: PairingCipher refuses a counter that disagrees with
        // its timestamp first. A full guard reports Full: the cipher then lets the caller accept only frames the
        // handshake secret authenticates, and count the rest as security events.
        assertEquals(Verdict.Full, guard.check(base + 1, tag, now))
    }

    @Test
    fun `entries age out by the local clock and stale counters stay refused`() {
        val horizon = PairingReplayGuard.DEFAULT_HORIZON_MILLIS
        val guard = PairingReplayGuard(capacity = 2)
        assertEquals(Verdict.Accepted, guard.check(base + 1, tag, now))
        assertEquals(Verdict.Accepted, guard.check(base + 2, tag, now))
        assertEquals(Verdict.Full, guard.check(base + 3, tag, now))
        val later = now + horizon + 1
        assertEquals("aged-out counters cannot be replayed", Verdict.Replayed, guard.check(base + 1, tag, later))
        assertEquals(Verdict.Accepted, guard.check(later * 1024, tag, later))
        assertEquals(Verdict.Accepted, guard.check(later * 1024 + 1, tag, later))
    }

    @Test
    fun `a different frame with a used counter is fresh and only the same frame is a replay`() {
        // Re-review 4 H-A: a forged frame that wins the race with an honest frame's counter must not use it up.
        val guard = PairingReplayGuard(capacity = 4)
        val forgedTag = ByteArray(16) { 1 }
        val honestTag = ByteArray(16) { 2 }
        assertEquals(Verdict.Accepted, guard.check(base + 9, forgedTag, now))
        assertEquals(Verdict.Accepted, guard.check(base + 9, honestTag, now))
        assertEquals(Verdict.Replayed, guard.check(base + 9, honestTag, now))
        assertEquals(Verdict.Replayed, guard.check(base + 9, forgedTag, now))
    }

    @Test
    fun `the floor saturates instead of overflowing`() {
        val guard = PairingReplayGuard()
        assertEquals(0L, guard.floorFor(0))
        assertEquals(Long.MAX_VALUE / 1024 * 1024, guard.floorFor(Long.MAX_VALUE))
    }
}
