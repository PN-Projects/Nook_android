package nook.feature.call.mode

import nook.core.rtc.quality.AudioProfile
import nook.feature.call.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/** ADR-096: the privacy decisions of each mode, the notification's words and the Opus profile choice. */
class CallModePolicyTest {
    private val flags = listOf(false, true)
    private val states = listOf(CallModeState.Idle) +
        CallMode.entries.map { CallModeState.Armed(it, 0) } +
        CallMode.entries.map { CallModeState.Running(it) }

    @Test
    fun aPrivateCallIsAlwaysSecureWhateverTheScreenshotSetting() {
        for (allowed in flags) for (others in 0..3) {
            assertTrue(CallModePolicy.windowSecure(CallMode.Private, screenshotsAllowed = allowed, others))
        }
    }

    @Test
    fun otherModesFollowThePersonsChoiceAndProtectedContent() {
        for (mode in listOf(null, CallMode.Standard, CallMode.Sleep)) {
            assertFalse(CallModePolicy.windowSecure(mode, screenshotsAllowed = true, otherProtections = 0))
            assertTrue(CallModePolicy.windowSecure(mode, screenshotsAllowed = false, otherProtections = 0))
            assertTrue(CallModePolicy.windowSecure(mode, screenshotsAllowed = true, otherProtections = 1))
        }
    }

    @Test
    fun protectionIsHeldExactlyWhileAPrivateCallRuns() {
        for (state in states) {
            val expected = state is CallModeState.Running && state.mode == CallMode.Private
            assertEquals(state.toString(), expected, CallModePolicy.protectsWindow(state))
            // ADR-119: a Sleep call (audio only) never offers a snapshot either.
            val sleeping = state is CallModeState.Running && state.mode == CallMode.Sleep
            assertEquals(state.toString(), !expected && !sleeping, CallModePolicy.snapshotAllowed(state))
        }
    }

    @Test
    fun reactionsStayInAPrivateCallAndLeaveASleepCall() {
        assertTrue(CallModePolicy.showsReactions(CallModeState.Running(CallMode.Private)))
        assertTrue(CallModePolicy.showsReactions(CallModeState.Running(CallMode.Standard)))
        assertFalse(CallModePolicy.showsReactions(CallModeState.Running(CallMode.Sleep)))
    }

    @Test
    fun theNotificationIsTheSameNeutralTitleInEveryMode() {
        for (mode in CallMode.entries + listOf(null)) {
            assertEquals(R.string.call_notification_title, CallNotification.contentFor(mode).title)
        }
    }

    /** The words themselves, read from the module's resources: no format argument, so no name can be put in. */
    @Test
    fun theNotificationTitleCannotCarryANameOrContent() {
        val title = string("call_notification_title")
        assertEquals("Call in progress", title)
        assertFalse("no format argument", title.contains('%'))
    }

    /** Security review H-1: no mode lets the screen time out, since a timeout locks Nook and ends the call. */
    @Test
    fun everyModeKeepsTheScreenOn() {
        for (mode in CallMode.entries) assertTrue(mode.toString(), CallModePolicy.keepsScreenOn(mode))
    }

    /** CLAUDE.md rule 20 (security review H-1): the Sleep copy never promises the call outlives a lock. */
    @Test
    fun theSleepCopySaysALockEndsTheCall() {
        val hint = string("call_sleep_hint")
        assertFalse(hint.contains("call goes on", ignoreCase = true))
        assertTrue(hint.contains("ends the call"))
        assertFalse(string("call_mode_sleep_note").contains("may turn off"))
    }

    @Test
    fun sleepUsesQuietVoiceOrDataSaverAndOtherModesKeepThePersonsProfile() {
        assertEquals(AudioProfile.QuietVoice, CallAudio.profileFor(CallMode.Sleep, lowData = false))
        assertEquals(AudioProfile.DataSaver, CallAudio.profileFor(CallMode.Sleep, lowData = true))
        for (lowData in flags) {
            assertNull(CallAudio.profileFor(CallMode.Standard, lowData))
            assertNull(CallAudio.profileFor(CallMode.Private, lowData))
        }
    }

    /** CALL_QUALITY.md section 3.2: the sleep profile is mono speech with FEC, never above the standard ceiling. */
    @Test
    fun theSleepProfilesAreMonoSpeechWithFec() {
        for (lowData in flags) {
            val profile = checkNotNull(CallAudio.profileFor(CallMode.Sleep, lowData))
            assertFalse(profile.stereo)
            assertTrue(profile.inBandFec)
            assertTrue(profile.maxBps <= AudioProfile.SpeechStandard.maxBps)
        }
    }

    private fun string(name: String): String {
        val file = File("src/main/res/values/strings.xml")
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(file)
        val nodes = document.getElementsByTagName("string")
        for (index in 0 until nodes.length) {
            val node = nodes.item(index)
            if (node.attributes.getNamedItem("name")?.nodeValue == name) return node.textContent
        }
        error("missing string $name")
    }
}
