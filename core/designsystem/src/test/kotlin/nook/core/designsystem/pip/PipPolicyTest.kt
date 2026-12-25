package nook.core.designsystem.pip

import io.kotest.property.Arb
import io.kotest.property.PropTestConfig
import io.kotest.property.arbitrary.int
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** ADR-097: when picture in picture may start, its ratio, its source rectangle and its actions. */
class PipPolicyTest {
    /** Everything allowed, a film and the partner's video both on screen. */
    private val open = PipInputs(
        supported = true,
        unlocked = true,
        locksOnLeave = false,
        discreet = false,
        protectedContent = false,
        privateCall = false,
        covered = false,
        sleepCall = false,
        dialogOpen = false,
        callActive = true,
        partnerVideo = true,
        filmRunning = true,
    )

    @Test
    fun everyForbiddenStateIsRefusedWithItsReason() {
        val table: List<Pair<PipInputs, PipRefusal>> = listOf(
            open.copy(supported = false) to PipRefusal.Unsupported,
            open.copy(unlocked = false) to PipRefusal.Locked,
            open.copy(locksOnLeave = true) to PipRefusal.LockOnLeave,
            open.copy(discreet = true) to PipRefusal.Discreet,
            open.copy(protectedContent = true) to PipRefusal.ProtectedContent,
            open.copy(privateCall = true) to PipRefusal.PrivateCall,
            open.copy(covered = true) to PipRefusal.Covered,
            open.copy(sleepCall = true) to PipRefusal.SleepCall,
            open.copy(dialogOpen = true) to PipRefusal.DialogOpen,
            open.copy(partnerVideo = false, filmRunning = false) to PipRefusal.NothingToShow,
        )
        assertEquals("one row per refusal", PipRefusal.entries.size, table.size)
        for ((inputs, reason) in table) {
            assertEquals(inputs.toString(), PipDecision.Refused(reason), PipPolicy.decide(inputs))
            assertFalse(inputs.toString(), PipPolicy.canEnterPip(inputs))
        }
    }

    @Test
    fun aFilmWinsOverTheCallAndTheCallNeedsThePartnersVideo() {
        assertEquals(PipDecision.Allowed(PipMode.Watch), PipPolicy.decide(open))
        assertEquals(PipDecision.Allowed(PipMode.Watch), PipPolicy.decide(open.copy(partnerVideo = false)))
        assertEquals(PipDecision.Allowed(PipMode.Call), PipPolicy.decide(open.copy(filmRunning = false)))
    }

    @Test
    fun anOpenWindowStaysWhileACallOrFilmRunsAndEveryGuardHolds() {
        // The partner turns the camera off: the window stays, showing the call.
        val cameraOff = open.copy(partnerVideo = false, filmRunning = false)
        assertTrue(PipPolicy.keepsWindow(cameraOff))
        assertEquals(PipMode.Call, PipPolicy.modeInWindow(cameraOff))
        assertEquals(PipMode.Watch, PipPolicy.modeInWindow(open))
        // Both over: the window closes.
        assertFalse(PipPolicy.keepsWindow(cameraOff.copy(callActive = false)))
        // Every guard closes it, whatever runs.
        val guards = listOf(
            open.copy(supported = false),
            open.copy(unlocked = false),
            open.copy(locksOnLeave = true),
            open.copy(discreet = true),
            open.copy(protectedContent = true),
            open.copy(privateCall = true),
            open.copy(covered = true),
            open.copy(sleepCall = true),
            open.copy(dialogOpen = true),
        )
        guards.forEach { assertFalse(it.toString(), PipPolicy.keepsWindow(it)) }
    }

    @Test
    fun discreetModeRefusesOnEveryAndroidVersionWithItsOwnReason() {
        // ADR-097 amendment L4: below Android 13 discreet mode also holds a protection handle; the reason is still
        // discreet mode, and on Android 13 and later (no handle) it refuses all the same.
        val below13 = open.copy(discreet = true, protectedContent = true)
        assertEquals(PipDecision.Refused(PipRefusal.Discreet), PipPolicy.decide(below13))
        val from13 = open.copy(discreet = true, protectedContent = false)
        assertEquals(PipDecision.Refused(PipRefusal.Discreet), PipPolicy.decide(from13))
        assertFalse(PipPolicy.keepsWindow(from13))
    }

    @Test
    fun anOpenDialogWindowRefusesAndClosesTheWindow() {
        // ADR-097 amendment M1: a dialog is a window the picture-in-picture blanking never reaches.
        val dialog = open.copy(dialogOpen = true)
        assertEquals(PipDecision.Refused(PipRefusal.DialogOpen), PipPolicy.decide(dialog))
        assertFalse("a film alone does not keep it", PipPolicy.keepsWindow(dialog.copy(callActive = false)))
        assertFalse("a call alone does not keep it", PipPolicy.keepsWindow(dialog.copy(filmRunning = false)))
        assertTrue("closed again: the window may stay", PipPolicy.keepsWindow(dialog.copy(dialogOpen = false)))
    }

    @Test
    fun aPrivateCallRefusesEvenAFilm() {
        // ADR-096 and ADR-097: a Private call never shows in a small window, whatever else runs.
        val inputs = open.copy(privateCall = true, protectedContent = false)
        assertEquals(PipDecision.Refused(PipRefusal.PrivateCall), PipPolicy.decide(inputs))
    }

    @Test
    fun anyRefusalWinsOverAnythingToShow() = runTest {
        // Property: allowed only when every guard passes and something is on screen.
        checkAll(PropTestConfig(seed = 97), Arb.int(0, (1 shl 12) - 1)) { bits ->
            fun bit(i: Int) = bits and (1 shl i) != 0
            val inputs = PipInputs(
                supported = bit(0),
                unlocked = bit(1),
                locksOnLeave = bit(2),
                protectedContent = bit(3),
                privateCall = bit(4),
                covered = bit(5),
                sleepCall = bit(6),
                partnerVideo = bit(7),
                filmRunning = bit(8),
                callActive = bit(9),
                discreet = bit(10),
                dialogOpen = bit(11),
            )
            val guardsPass = inputs.supported && inputs.unlocked && !inputs.locksOnLeave &&
                !inputs.discreet && !inputs.protectedContent && !inputs.privateCall && !inputs.covered &&
                !inputs.sleepCall && !inputs.dialogOpen
            val expected = guardsPass && (inputs.partnerVideo || inputs.filmRunning)
            assertEquals(inputs.toString(), expected, PipPolicy.canEnterPip(inputs))
            // A window that may open may also stay, once a call or film runs; a guard that fails closes it.
            if (!guardsPass) assertFalse(PipPolicy.keepsWindow(inputs))
        }
    }

    @Test
    fun actionsPerMode() {
        assertEquals(listOf(PipAction.Mute, PipAction.HangUp), PipPolicy.actions(PipMode.Call, true, playing = false))
        assertEquals(listOf(PipAction.Unmute, PipAction.HangUp), PipPolicy.actions(PipMode.Call, false, true))
        assertEquals(listOf(PipAction.Pause), PipPolicy.actions(PipMode.Watch, microphoneOn = true, playing = true))
        assertEquals(listOf(PipAction.Play), PipPolicy.actions(PipMode.Watch, microphoneOn = false, playing = false))
        for (mode in PipMode.entries) {
            for (mic in listOf(true, false)) {
                for (playing in listOf(true, false)) {
                    val actions = PipPolicy.actions(mode, mic, playing)
                    assertTrue(actions.size <= PipPolicy.MAX_ACTIONS)
                    assertEquals("no duplicates", actions.size, actions.toSet().size)
                }
            }
        }
        // A film never offers call actions, a call never offers film actions.
        val callOnly = setOf(PipAction.Mute, PipAction.Unmute, PipAction.HangUp)
        assertTrue(PipPolicy.actions(PipMode.Watch, true, true).none { it in callOnly })
        assertTrue(PipPolicy.actions(PipMode.Call, true, true).all { it in callOnly })
    }

    @Test
    fun actionCodesAreStableAndParsingIsTotal() {
        assertEquals(listOf(1, 2, 3, 4, 5), PipAction.entries.map { it.code })
        for (action in PipAction.entries) assertEquals(action, PipAction.ofCode(action.code))
        for (code in listOf(Int.MIN_VALUE, -1, 0, 6, 255, Int.MAX_VALUE)) assertNull(PipAction.ofCode(code))
    }

    @Test
    fun aspectKeepsAllowedRatiosAndClampsTheRest() {
        assertEquals(PipAspect(16, 9), PipPolicy.aspect(1920, 1080, PipPolicy.FILM_FALLBACK))
        assertEquals(PipAspect(9, 16), PipPolicy.aspect(720, 1280, PipPolicy.CALL_FALLBACK))
        // Exactly at the bounds is kept as given.
        assertEquals(PipAspect(239, 100), PipPolicy.aspect(239, 100, PipPolicy.FILM_FALLBACK))
        assertEquals(PipAspect(100, 239), PipPolicy.aspect(100, 239, PipPolicy.FILM_FALLBACK))
        // Wider than 2.39:1 (a 2.76:1 film, a 32:9 strip) and taller than 1:2.39.
        assertEquals(PipPolicy.MAX_ASPECT, PipPolicy.aspect(2760, 1000, PipPolicy.FILM_FALLBACK))
        assertEquals(PipPolicy.MAX_ASPECT, PipPolicy.aspect(3200, 900, PipPolicy.FILM_FALLBACK))
        assertEquals(PipPolicy.MAX_ASPECT, PipPolicy.aspect(Int.MAX_VALUE, 1, PipPolicy.FILM_FALLBACK))
        assertEquals(PipPolicy.MIN_ASPECT, PipPolicy.aspect(100, 240, PipPolicy.FILM_FALLBACK))
        assertEquals(PipPolicy.MIN_ASPECT, PipPolicy.aspect(1, Int.MAX_VALUE, PipPolicy.FILM_FALLBACK))
    }

    @Test
    fun equalRatiosAreEqualValues() {
        // Security review (Low): the partner's resolution adapting along 16:9 must not resend the parameters.
        val steps = listOf(640 to 360, 960 to 540, 1280 to 720, 1920 to 1080).map { (w, h) ->
            PipPolicy.aspect(w, h, PipPolicy.CALL_FALLBACK)
        }
        assertEquals(setOf(PipAspect(16, 9)), steps.toSet())
        assertEquals(PipAspect(4, 3), PipPolicy.aspect(1440, 1080, PipPolicy.FILM_FALLBACK))
        assertEquals(PipAspect(1921, 1080), PipPolicy.aspect(1921, 1080, PipPolicy.FILM_FALLBACK))
        assertEquals(PipAspect(1, 1), PipPolicy.aspect(Int.MAX_VALUE, Int.MAX_VALUE, PipPolicy.FILM_FALLBACK))
    }

    @Test
    fun anUnknownPictureUsesTheFallback() {
        assertEquals(PipPolicy.FILM_FALLBACK, PipPolicy.aspect(0, 0, PipPolicy.FILM_FALLBACK))
        assertEquals(PipPolicy.CALL_FALLBACK, PipPolicy.aspect(-1, 720, PipPolicy.CALL_FALLBACK))
        assertEquals(PipPolicy.CALL_FALLBACK, PipPolicy.aspect(720, 0, PipPolicy.CALL_FALLBACK))
        // A fallback outside the range is clamped too.
        assertEquals(PipPolicy.MAX_ASPECT, PipPolicy.aspect(0, 0, PipAspect(5, 1)))
    }

    @Test
    fun aspectIsAlwaysInRange() = runTest {
        checkAll(PropTestConfig(seed = 2390), Arb.int(-10, Int.MAX_VALUE), Arb.int(-10, Int.MAX_VALUE)) { w, h ->
            val aspect = PipPolicy.aspect(w, h, PipPolicy.FILM_FALLBACK)
            assertTrue(aspect.width > 0 && aspect.height > 0)
            // MIN <= aspect <= MAX, by cross-multiplication.
            assertTrue(aspect.width.toLong() * 239 >= aspect.height.toLong() * 100)
            assertTrue(aspect.width.toLong() * 100 <= aspect.height.toLong() * 239)
            // In lowest terms, and the same ratio as the picture whenever the picture is in range.
            assertEquals(1, gcd(aspect.width, aspect.height))
            val positive = w > 0 && h > 0
            val inRange = w.toLong() * 239 >= h.toLong() * 100 && w.toLong() * 100 <= h.toLong() * 239
            if (positive && inRange) assertEquals(w.toLong() * aspect.height, h.toLong() * aspect.width)
        }
    }

    @Test
    fun sourceRectIsTheCentredFit() {
        // A 16:9 film in a 1080 x 2400 portrait window: full width, centred vertically.
        assertEquals(PipRect(0, 896, 1080, 1503), PipPolicy.sourceRect(1080, 2400, PipAspect(16, 9)))
        // A 9:16 partner in a 2400 x 1080 landscape window: full height, centred horizontally.
        assertEquals(PipRect(896, 0, 1503, 1080), PipPolicy.sourceRect(2400, 1080, PipAspect(9, 16)))
        // The same ratio as the window fills it.
        assertEquals(PipRect(0, 0, 1080, 1920), PipPolicy.sourceRect(1080, 1920, PipAspect(9, 16)))
        assertNull(PipPolicy.sourceRect(0, 1920, PipAspect(9, 16)))
        assertNull(PipPolicy.sourceRect(1080, -1, PipAspect(9, 16)))
        assertNull(PipPolicy.sourceRect(1080, 1920, PipAspect(0, 16)))
    }

    @Test
    fun sourceRectAlwaysFitsInsideTheWindow() = runTest {
        checkAll(
            PropTestConfig(seed = 1080),
            Arb.int(1, 10_000),
            Arb.int(1, 10_000),
            Arb.int(1, 4_000),
            Arb.int(1, 4_000),
        ) { w, h, aw, ah ->
            val rect = PipPolicy.sourceRect(w, h, PipAspect(aw, ah)) ?: return@checkAll
            assertTrue(rect.left >= 0 && rect.top >= 0 && rect.right <= w && rect.bottom <= h)
            assertTrue(rect.right > rect.left && rect.bottom > rect.top)
            // Touches two opposite edges (the largest fit), within a pixel of rounding.
            assertTrue(rect.right - rect.left >= w - 1 || rect.bottom - rect.top >= h - 1)
        }
    }

    private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
}
