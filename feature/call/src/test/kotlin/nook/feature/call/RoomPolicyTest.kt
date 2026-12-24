package nook.feature.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-061: when the room listens and when a call is ended, over every combination of the four inputs. */
class RoomPolicyTest {
    private val flags = listOf(false, true)

    @Test
    fun aLockedPhoneNeverListensAndEndsAnyCall() {
        for (verified in flags) for (foreground in flags) for (active in flags) {
            val wanted = RoomPolicy.wanted(unlocked = false, verified, foreground, active)
            assertFalse(wanted.listen)
            assertEquals(active, wanted.endCall)
        }
    }

    @Test
    fun anUnverifiedPartnerIsNeverListenedForAndEndsAnyCall() {
        for (unlocked in flags) for (foreground in flags) for (active in flags) {
            val wanted = RoomPolicy.wanted(unlocked, verified = false, foreground, active)
            assertFalse(wanted.listen)
            assertEquals(active, wanted.endCall)
        }
    }

    @Test
    fun listeningForAnotherIdentityIsTornDown() {
        // ADR-072 amendment item 15: a restore swaps the Verified identity; nothing built for the old one stays.
        assertTrue(RoomPolicy.mustRebuild(listening = true, listeningFor = "old", partner = "new"))
        assertTrue(RoomPolicy.mustRebuild(listening = true, listeningFor = "old", partner = null))
        assertFalse(RoomPolicy.mustRebuild(listening = true, listeningFor = "same", partner = "same"))
        assertFalse(RoomPolicy.mustRebuild(listening = false, listeningFor = "old", partner = "new"))
    }

    @Test
    fun anUnlockedVerifiedPhoneListensInTheForegroundOrDuringACall() {
        assertTrue(RoomPolicy.wanted(unlocked = true, verified = true, foreground = true, callActive = false).listen)
        assertTrue(RoomPolicy.wanted(unlocked = true, verified = true, foreground = false, callActive = true).listen)
        assertFalse(RoomPolicy.wanted(unlocked = true, verified = true, foreground = false, callActive = false).listen)
        for (foreground in flags) for (active in flags) {
            assertFalse(RoomPolicy.wanted(unlocked = true, verified = true, foreground, active).endCall)
        }
    }

    /** ADR-084, security review H-N1: a delivery hold keeps storage open behind the lock screen, never a call. */
    @Test
    fun aCallEndsWhenContentStopsShowingEvenWithStorageOpen() {
        val held = RoomPolicy.wanted(
            unlocked = true,
            verified = true,
            foreground = true,
            callActive = true,
            shown = false
        )
        assertTrue(held.endCall)
        assertTrue("delivery keeps listening", held.listen)
        assertFalse(
            RoomPolicy.wanted(
                unlocked = true,
                verified = true,
                foreground = true,
                callActive = false,
                shown = false
            ).endCall,
        )
    }
}
