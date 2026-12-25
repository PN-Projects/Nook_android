package nook.feature.sealed

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Clock rewind and forward-jump detection for sealed letters (ADR-089, COUPLE_FEATURES.md C1 tamper evidence). */
class ClockGuardTest {
    /** A phone whose wall and elapsed clocks the test moves, one reading at a time through the guard. */
    private class Phone(var wall: Long = START, var elapsed: Long = 1_000L, var boot: Int? = 3) {
        var state: ClockState? = null

        fun read(): ClockVerdict {
            val (verdict, next) = ClockGuard.observe(state, ClockReading(wall, elapsed, boot))
            state = next
            return verdict
        }

        fun pass(millis: Long) {
            wall += millis
            elapsed += millis
        }

        fun reboot(offMillis: Long) {
            wall += offMillis
            elapsed = 500L
            boot = boot?.plus(1)
        }
    }

    @Test
    fun `a clock that runs normally is trusted`() {
        val phone = Phone()
        assertEquals(ClockVerdict.Trusted(START), phone.read())
        repeat(10) {
            phone.pass(MINUTE)
            assertEquals(ClockVerdict.Trusted(phone.wall), phone.read())
        }
    }

    @Test
    fun `small corrections either way are within tolerance`() {
        val phone = Phone()
        phone.read()
        phone.pass(HOUR)
        phone.wall -= ClockGuard.TOLERANCE_MILLIS / 2
        assertTrue(phone.read() is ClockVerdict.Trusted)
        phone.wall += ClockGuard.TOLERANCE_MILLIS
        assertTrue(phone.read() is ClockVerdict.Trusted)
    }

    @Test
    fun `a rewound clock holds letters until it is put right`() {
        val phone = Phone()
        phone.read()
        phone.pass(HOUR)
        phone.read()
        phone.wall -= DAY
        val verdict = phone.read()
        assertTrue(verdict is ClockVerdict.Rewound)
        assertEquals(null, verdict.openBy)
        assertEquals(DAY, (verdict as ClockVerdict.Rewound).behindMillis)
        phone.pass(MINUTE)
        assertTrue(phone.read() is ClockVerdict.Rewound)
        // Put right: trusted again at once.
        phone.wall += DAY
        assertEquals(ClockVerdict.Trusted(phone.wall), phone.read())
    }

    @Test
    fun `a rewind is remembered across a reboot and released when time catches up`() {
        val phone = Phone()
        phone.read()
        phone.pass(HOUR)
        phone.read()
        phone.wall -= DAY
        assertTrue(phone.read() is ClockVerdict.Rewound)
        phone.reboot(offMillis = MINUTE)
        assertTrue("the high-water mark survives a reboot", phone.read() is ClockVerdict.Rewound)
        // Setting the clock right after the reboot ends the hold (the anchor after a rewound boot is not trusted).
        phone.wall += DAY
        assertTrue(phone.read() is ClockVerdict.Trusted)
    }

    @Test
    fun `a rewind that lasts a day of real time is accepted`() {
        val phone = Phone()
        phone.read()
        phone.wall -= 30 * DAY
        assertTrue(phone.read() is ClockVerdict.Rewound)
        phone.pass(ClockGuard.RELEASE_AFTER_MILLIS - MINUTE)
        assertTrue(phone.read() is ClockVerdict.Rewound)
        phone.pass(MINUTE)
        assertEquals(ClockVerdict.Trusted(phone.wall), phone.read())
        // The new time is the truth from now on.
        phone.pass(MINUTE)
        assertTrue(phone.read() is ClockVerdict.Trusted)
    }

    @Test
    fun `a clock moved forward in one boot opens nothing early`() {
        val phone = Phone()
        phone.read()
        phone.pass(HOUR)
        val real = phone.wall
        phone.wall += 3 * DAY
        val verdict = phone.read()
        assertTrue(verdict is ClockVerdict.Ahead)
        assertEquals(real, verdict.openBy)
        phone.pass(MINUTE)
        assertEquals(real + MINUTE, phone.read().openBy)
        // Moving it back to the truth is neither ahead nor a rewind.
        phone.wall -= 3 * DAY
        assertEquals(ClockVerdict.Trusted(real + MINUTE), phone.read())
    }

    @Test
    fun `a clock moved forward stays held past the release time and opens nothing early`() {
        // Security review M1: the 24-hour release applies to rewinds only; a year ahead for a day of real time must
        // not become the truth within the boot.
        val phone = Phone()
        phone.read()
        phone.pass(HOUR)
        val real = phone.wall
        phone.wall += 365 * DAY
        assertTrue(phone.read() is ClockVerdict.Ahead)
        phone.pass(ClockGuard.RELEASE_AFTER_MILLIS + MINUTE)
        val verdict = phone.read()
        assertTrue(verdict is ClockVerdict.Ahead)
        assertEquals(real + ClockGuard.RELEASE_AFTER_MILLIS + MINUTE, verdict.openBy)
        // Days later, still the monotonic estimate.
        phone.pass(3 * DAY)
        assertEquals(real + ClockGuard.RELEASE_AFTER_MILLIS + MINUTE + 3 * DAY, phone.read().openBy)
        // Putting it right ends the hold at once.
        phone.wall -= 365 * DAY
        assertEquals(ClockVerdict.Trusted(phone.wall), phone.read())
    }

    @Test
    fun `creeping forward under the tolerance gains nothing in one boot`() {
        val phone = Phone()
        phone.read()
        repeat(100) {
            phone.pass(MINUTE)
            phone.wall += ClockGuard.TOLERANCE_MILLIS - 1
            phone.read()
        }
        val real = START + 100 * MINUTE
        val openBy = phone.read().openBy!!
        assertTrue("open by $openBy, real $real", openBy <= real + ClockGuard.TOLERANCE_MILLIS)
    }

    @Test
    fun `a clock moved forward before a reboot is trusted (documented limitation)`() {
        val phone = Phone()
        phone.read()
        phone.wall += 3 * DAY
        phone.reboot(offMillis = 0)
        assertEquals(ClockVerdict.Trusted(phone.wall), phone.read())
    }

    @Test
    fun `without a boot count a reboot is seen when elapsed time went back`() {
        val phone = Phone(boot = null)
        phone.read()
        phone.pass(HOUR)
        phone.read()
        phone.wall -= DAY
        assertTrue(phone.read() is ClockVerdict.Rewound)
        phone.reboot(offMillis = MINUTE)
        assertTrue(phone.read() is ClockVerdict.Rewound)
    }

    @Test
    fun `the state survives its text form`() {
        val phone = Phone()
        phone.read()
        phone.wall -= DAY
        phone.read()
        val state = phone.state!!
        assertEquals(state, LocalStateCodec.decodeClock(LocalStateCodec.encodeClock(state)))
        val unknownBoot = state.copy(anchorBoot = null, heldSinceElapsed = null, anchorTrusted = false)
        assertEquals(unknownBoot, LocalStateCodec.decodeClock(LocalStateCodec.encodeClock(unknownBoot)))
    }

    private companion object {
        const val START = 1_767_225_600_000L
        const val MINUTE = 60_000L
        const val HOUR = 60 * MINUTE
        const val DAY = 24 * HOUR
    }
}
