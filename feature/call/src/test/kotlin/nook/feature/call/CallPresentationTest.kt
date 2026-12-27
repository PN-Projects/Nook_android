package nook.feature.call

import nook.core.common.error.ErrorCode
import nook.core.rtc.CallEnd
import nook.core.rtc.CallView
import nook.core.rtc.PeerState
import nook.core.rtc.TurnServer
import nook.core.rtc.TurnUri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the room and call screens say for each session outcome, and the connection settings' invariants. */
class CallPresentationTest {
    @Test
    fun theMeetingPointCardShowsOnlyWhereACallCouldBePlaced() {
        val idle = CallView()
        assertTrue(showsMeetingPoint(enabled = true, unreachable = true, notice = null, view = idle))
        assertTrue(showsMeetingPoint(enabled = true, unreachable = false, notice = CallNotice.Unreachable, view = idle))
        // Review round 2, L-4: locked, or no partner who may call, shows no card whose button would do nothing.
        assertFalse(showsMeetingPoint(enabled = false, unreachable = true, notice = CallNotice.Unreachable, idle))
        assertFalse(showsMeetingPoint(enabled = true, unreachable = false, notice = null, view = idle))
        assertFalse(showsMeetingPoint(true, true, null, CallView(state = PeerState.Signaling)))
        assertFalse(showsMeetingPoint(true, true, null, CallView(incomingCall = true)))
    }

    @Test
    fun anActiveCallShowsNoNoticeAndCountsAsInCall() {
        for (state in PeerState.entries.filter { it != PeerState.Idle && it != PeerState.Failed }) {
            val view = CallView(state = state, lastEnd = CallEnd.PartnerDeclined, securityAlert = true)
            assertNull("$state", CallNotice.of(view))
            assertEquals("$state", CallPresence.InCall, view.presence())
        }
    }

    @Test
    fun aRingingCallIsIncomingAndAnIdleOneIsNothing() {
        assertEquals(CallPresence.Incoming, CallView(incomingCall = true).presence())
        assertEquals(CallPresence.None, CallView().presence())
        assertNull(CallNotice.of(CallView()))
    }

    @Test
    fun aSecurityFailureAlwaysWinsOverOtherReasons() {
        val view = CallView(
            state = PeerState.Failed,
            error = ErrorCode.CRYPTO_FINGERPRINT_MISMATCH,
            lastEnd = CallEnd.Failed,
            securityAlert = true,
        )
        assertEquals(CallNotice.Security, CallNotice.of(view))
        val media = view.copy(error = ErrorCode.CRYPTO_MEDIA_PROTECTION_FAILED)
        assertEquals(CallNotice.MediaSecurity, CallNotice.of(media))
    }

    @Test
    fun aVersionMismatchIsNeverShownAsASecurityProblem() {
        val failed = CallView(state = PeerState.Failed, error = ErrorCode.PEER_INCOMPATIBLE_VERSION)
        assertEquals(CallNotice.Incompatible, CallNotice.of(failed))
        assertEquals(CallNotice.Incompatible, CallNotice.of(CallView(lastEnd = CallEnd.Incompatible)))
    }

    @Test
    fun failuresMapToCalmSpecificNotices() {
        val cases = mapOf(
            ErrorCode.PEER_UNVERIFIED to CallNotice.Unverified,
            ErrorCode.PEER_ICE_TIMEOUT to CallNotice.NoPath,
            ErrorCode.SIGNALING_WAIT_TIMEOUT to CallNotice.Unreachable,
            ErrorCode.SIGNALING_ALL_BROKERS_DOWN to CallNotice.Unreachable,
            ErrorCode.SIGNALING_RATE_LIMITED to CallNotice.Unreachable,
            ErrorCode.PEER_CONNECTION_FAILED to CallNotice.Generic,
            null to CallNotice.Generic,
        )
        for ((error, notice) in cases) {
            assertEquals("$error", notice, CallNotice.of(CallView(state = PeerState.Failed, error = error)))
        }
    }

    @Test
    fun endingsMapToWhatThePartnerDidAndYourOwnHangUpSaysNothing() {
        val cases = mapOf(
            CallEnd.NoAnswer to CallNotice.NoAnswer,
            CallEnd.PartnerDeclined to CallNotice.Declined,
            CallEnd.PartnerBusy to CallNotice.Busy,
            CallEnd.PartnerHungUp to CallNotice.Ended,
            CallEnd.Failed to CallNotice.Generic,
            CallEnd.TimeLimit to CallNotice.TimeLimit,
            CallEnd.YouHungUp to null,
            CallEnd.None to null,
        )
        for ((end, notice) in cases) assertEquals("$end", notice, CallNotice.of(CallView(lastEnd = end)))
    }

    @Test
    fun relayOnlyCannotExistWithoutATurnServer() {
        assertThrows(IllegalArgumentException::class.java) { ConnectionSettings(turn = null, relayOnly = true) }
        val uri = requireNotNull(TurnUri.parse("turns:relay.test:5349"))
        assertTrue(ConnectionSettings(TurnServer(uri, "user", "pass"), relayOnly = true).relayOnly)
    }

    @Test
    fun settingsNeverPrintTheTurnCredentialsOrHost() {
        val uri = requireNotNull(TurnUri.parse("turns:relay.test:5349"))
        val text = ConnectionSettings(TurnServer(uri, "someone", "hunter2"), relayOnly = false).toString()
        assertFalse(text, "someone" in text || "hunter2" in text || "relay.test" in text)
    }
}
