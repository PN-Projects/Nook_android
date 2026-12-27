package nook.feature.call.extras

import nook.core.protocol.session.CallMediaState
import nook.core.rtc.CallView
import nook.core.rtc.PeerState
import nook.core.stickers.OverlaySticker
import nook.core.stickers.StickerHash
import nook.feature.call.mode.CallMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-119: hold hands' presence, the sticker stage's bounds and the call's gate, each pure. */
class HoldHandsTest {
    private val ms = 1_000_000L

    @Test
    fun joinedOnlyWhileBothHoldAndEndsAtOnceOnRelease() {
        val hands = HoldHands()
        assertTrue(hands.press(0))
        assertFalse(hands.view(0).joined)
        hands.partner(holding = true, nowNanos = 0)
        assertTrue(hands.view(0).joined)
        assertTrue("a release goes", hands.release())
        assertFalse("and it ends in the same event", hands.view(0).joined)
        assertFalse("a second release sends nothing", hands.release())
    }

    @Test
    fun pingsAreAtMostTwiceASecond() {
        val hands = HoldHands()
        var pings = if (hands.press(0)) 1 else 0
        for (t in 1..3_000) if (hands.pingDue(t * ms)) pings++
        assertEquals("one at the press, then one per 500 ms over 3 s", 7, pings)
        hands.release()
        assertFalse("none while not holding", hands.pingDue(10_000 * ms))
    }

    @Test
    fun aSilentPartnerLapsesWithinTheTimeoutAndAReleaseEndsItAtOnce() {
        val hands = HoldHands()
        hands.press(0)
        hands.partner(true, 0)
        assertTrue(hands.view(HoldHands.PARTNER_TIMEOUT_MILLIS * ms).joined)
        assertFalse(hands.view((HoldHands.PARTNER_TIMEOUT_MILLIS + 1) * ms).joined)
        hands.partner(true, 0)
        hands.partner(false, 1)
        assertFalse(hands.view(2).partner)
        hands.reset()
        assertEquals(HoldView(), hands.view(3))
    }

    @Test
    fun theStickerStageHoldsAtMostFourAndForgetsThemInTime() {
        val stage = StickerStage()
        val sticker = { serial: Long ->
            LiveSticker(
                OverlaySticker(StickerHash(ByteArray(StickerHash.SIZE)), animated = false),
                mine = true,
                position = 50,
                serial = serial,
            )
        }
        repeat(1_000) { stage.add(sticker(it.toLong()), it * ms) }
        assertEquals(StickerStage.MAX_ON_SCREEN, stage.snapshot().size)
        assertEquals("the newest stay", 999L, stage.snapshot().last().sticker.serial)
        assertTrue(stage.prune((999 + StickerStage.LIFETIME_MILLIS) * ms))
        assertTrue(stage.snapshot().isEmpty())
        assertFalse(stage.prune(Long.MAX_VALUE))
    }

    @Test
    fun theGateRefusesSnapshotsInPrivateAndSleepCallsAndWhileCovered() {
        val connected = CallView(
            state = PeerState.Connected,
            connectedAtMillis = 1L,
            local = CallMediaState(microphoneOn = true, cameraOn = true),
        )
        assertTrue(CallExtrasGate.of(connected, CallMode.Standard).copy(screenVisible = true).snapshotAllowed)
        assertTrue(CallExtrasGate.of(connected, null).copy(screenVisible = true).snapshotAllowed)
        assertFalse(
            "security review M1: never while the call screen is out of sight",
            CallExtrasGate.of(connected, CallMode.Standard).snapshotAllowed,
        )
        assertFalse(CallExtrasGate.of(connected, CallMode.Private).snapshotOffered)
        assertFalse(CallExtrasGate.of(connected, CallMode.Sleep).snapshotOffered)
        assertFalse(CallExtrasGate.of(connected.copy(covered = true), CallMode.Standard).snapshotOffered)
        val cameraOff = CallExtrasGate.of(connected.copy(local = CallMediaState(true, false)), CallMode.Standard)
        assertTrue(cameraOff.snapshotOffered)
        assertFalse(cameraOff.snapshotAllowed)
        assertFalse(CallExtrasGate.of(connected.copy(state = PeerState.Connecting), CallMode.Standard).snapshotAllowed)
        val privateCall = CallExtrasGate.of(connected, CallMode.Private)
        assertTrue("stickers and hold stay in a Private call", privateCall.liveAllowed)
        assertFalse("a Sleep call floats nothing", CallExtrasGate.of(connected, CallMode.Sleep).liveAllowed)
    }
}
