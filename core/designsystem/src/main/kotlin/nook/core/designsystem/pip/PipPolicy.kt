package nook.core.designsystem.pip

import androidx.compose.runtime.compositionLocalOf

/**
 * True while the activity is in picture-in-picture (ADR-097): screens then draw only the partner's video or the film,
 * with no chrome. Provided by the activity; false everywhere else.
 */
val LocalPictureInPicture = compositionLocalOf { false }

/** What a picture-in-picture window carries (ADR-097 item 1). */
enum class PipMode { Call, Watch }

/** Why picture-in-picture is refused, in the order [PipPolicy.decide] checks (ADR-097 item 1). */
enum class PipRefusal {
    /** Below API 26, or the phone has no picture-in-picture. */
    Unsupported,

    /** The app lock is not open. */
    Locked,

    /** Leaving Nook would lock it at once (lock delay Immediately): the lock would engage. */
    LockOnLeave,

    /**
     * Discreet mode is on (FR-SEC-5, ADR-098; ADR-097 amendment L4): on every Android version, not only where the mode
     * holds a protection handle (Android 12 and below), since a floating window over another app is not discreet.
     */
    Discreet,

    /** View-once, sender-protected media, Intimacy Mode, Private call or a secret screen is open (ADR-059). */
    ProtectedContent,

    /** A Private call (ADR-096). */
    PrivateCall,

    /** Cover is on (FR-CALL-4). */
    Covered,

    /** A Sleep call (ADR-096): voice only, its own dark screen. */
    SleepCall,

    /**
     * A dialog or popup window is open ([DialogWindows.open], ADR-097 amendment M1): it is a window of its own, which
     * the picture-in-picture blanking cannot reach.
     */
    DialogOpen,

    /** Neither a film nor the partner's video to show. */
    NothingToShow,
}

/** Everything the decision reads, as plain values so the policy stays pure and table-testable. */
data class PipInputs(
    val supported: Boolean,
    val unlocked: Boolean,
    /** The app lock would engage the moment Nook leaves the screen. */
    val locksOnLeave: Boolean,
    /** Discreet mode is on ([nook.core.designsystem.secure.DiscreetMode.on]). */
    val discreet: Boolean,
    /** Any [nook.core.designsystem.secure.ScreenCapture.protect] handle is open. */
    val protectedContent: Boolean,
    val privateCall: Boolean,
    val covered: Boolean,
    val sleepCall: Boolean,
    /** A dialog or popup window is open ([DialogWindows.open]). */
    val dialogOpen: Boolean,
    /** A call is running, in any state. */
    val callActive: Boolean,
    /** A call is connected and the partner's camera is on. */
    val partnerVideo: Boolean,
    /** A Watch Together film is open in the player (Countdown, Playing, Paused or Waiting). */
    val filmRunning: Boolean,
)

sealed interface PipDecision {
    data class Allowed(val mode: PipMode) : PipDecision

    data class Refused(val reason: PipRefusal) : PipDecision
}

/** The remote actions a picture-in-picture window offers (ADR-097 item 3). [code] is the stable wire of the intent. */
enum class PipAction(val code: Int) {
    Mute(1),
    Unmute(2),
    HangUp(3),
    Play(4),
    Pause(5),
    ;

    companion object {
        /** Total: an unknown code is null, never an exception. */
        fun ofCode(code: Int): PipAction? = entries.firstOrNull { it.code == code }
    }
}

/** A width-to-height ratio; both parts positive. */
data class PipAspect(val width: Int, val height: Int)

/** A rectangle in window pixels. */
data class PipRect(val left: Int, val top: Int, val right: Int, val bottom: Int)

/**
 * Picture-in-picture policy (ADR-097). Pure; every function is O(1) in time and space.
 */
object PipPolicy {
    /** Android's narrowest allowed ratio, 1:2.39, as integers. */
    val MIN_ASPECT = PipAspect(100, 239)

    /** Android's widest allowed ratio, 2.39:1. */
    val MAX_ASPECT = PipAspect(239, 100)

    /** A film's ratio until its picture is known. */
    val FILM_FALLBACK = PipAspect(16, 9)

    /** A phone camera held upright, until the partner's first frame arrives. */
    val CALL_FALLBACK = PipAspect(9, 16)

    /** At most this many actions are offered; Android shows at least three. */
    const val MAX_ACTIONS = 2

    /** Fail closed: every refusal is checked before anything is allowed, in the order of [PipRefusal]. */
    fun decide(inputs: PipInputs): PipDecision = refusal(inputs)?.let { PipDecision.Refused(it) }
        ?: when {
            inputs.filmRunning -> PipDecision.Allowed(PipMode.Watch)
            inputs.partnerVideo -> PipDecision.Allowed(PipMode.Call)
            else -> PipDecision.Refused(PipRefusal.NothingToShow)
        }

    fun canEnterPip(inputs: PipInputs): Boolean = decide(inputs) is PipDecision.Allowed

    /**
     * Whether a window already open may stay (ADR-097 item 4): every guard of [decide] still holds and a call or a
     * film still runs. The partner turning the camera off keeps the window (it shows the partner's placeholder); the
     * lock, discreet mode, protected content, a Private or Sleep call, Cover, an open dialog or popup window, or the
     * end of both call and film close it.
     */
    fun keepsWindow(inputs: PipInputs): Boolean =
        refusal(inputs) == null && (inputs.filmRunning || inputs.callActive)

    /** What an open window carries: the film when one runs, the call otherwise. */
    fun modeInWindow(inputs: PipInputs): PipMode = if (inputs.filmRunning) PipMode.Watch else PipMode.Call

    private fun refusal(inputs: PipInputs): PipRefusal? = with(inputs) {
        when {
            !supported -> PipRefusal.Unsupported
            !unlocked -> PipRefusal.Locked
            locksOnLeave -> PipRefusal.LockOnLeave
            discreet -> PipRefusal.Discreet
            protectedContent -> PipRefusal.ProtectedContent
            privateCall -> PipRefusal.PrivateCall
            covered -> PipRefusal.Covered
            sleepCall -> PipRefusal.SleepCall
            dialogOpen -> PipRefusal.DialogOpen
            else -> null
        }
    }

    /** The actions for [mode]: a call mutes (or unmutes) and hangs up; a film plays or pauses. */
    fun actions(mode: PipMode, microphoneOn: Boolean, playing: Boolean): List<PipAction> = when (mode) {
        PipMode.Call -> listOf(if (microphoneOn) PipAction.Mute else PipAction.Unmute, PipAction.HangUp)
        PipMode.Watch -> listOf(if (playing) PipAction.Pause else PipAction.Play)
    }

    /**
     * The window's ratio for a picture of [width] by [height], clamped to [MIN_ASPECT]..[MAX_ASPECT] by integer
     * cross-multiplication (no rounding at the bounds), in lowest terms. A size that is not positive gives
     * [fallback], itself clamped. Lowest terms make equal ratios equal values: the partner's resolution steps (640x360,
     * 960x540, 1280x720) give one 16:9, so the host never sends the same parameters to the system again (security
     * review, ENGINEERING_STANDARDS 3). O(log min(width, height)).
     */
    fun aspect(width: Int, height: Int, fallback: PipAspect): PipAspect {
        val picture = if (width > 0 && height > 0) PipAspect(width, height) else fallback
        val clamped = when {
            wider(picture, MAX_ASPECT) -> MAX_ASPECT
            wider(MIN_ASPECT, picture) -> MIN_ASPECT
            else -> picture
        }
        return lowest(clamped)
    }

    /** [aspect] in lowest terms; a part that is not positive is left as it is (only a broken fallback has one). */
    private fun lowest(aspect: PipAspect): PipAspect {
        if (aspect.width <= 0 || aspect.height <= 0) return aspect
        val divisor = gcd(aspect.width, aspect.height)
        return if (divisor == 1) aspect else PipAspect(aspect.width / divisor, aspect.height / divisor)
    }

    /** Euclid's greatest common divisor of two positive integers. */
    private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

    /**
     * The largest rectangle of [aspect] centred in a window of [windowWidth] by [windowHeight] pixels: where the
     * picture is drawn, for `sourceRectHint`. Null for an empty window or a ratio that is not positive.
     */
    fun sourceRect(windowWidth: Int, windowHeight: Int, aspect: PipAspect): PipRect? {
        if (minOf(windowWidth, windowHeight, aspect.width, aspect.height) <= 0) return null
        // Fit by width first; if that is too tall, fit by height.
        val byWidth = windowWidth.toLong() * aspect.height / aspect.width
        val (width, height) = if (byWidth <= windowHeight) {
            windowWidth.toLong() to byWidth
        } else {
            windowHeight.toLong() * aspect.width / aspect.height to windowHeight.toLong()
        }
        if (width <= 0 || height <= 0) return null
        val left = ((windowWidth - width) / 2).toInt()
        val top = ((windowHeight - height) / 2).toInt()
        return PipRect(left, top, left + width.toInt(), top + height.toInt())
    }

    /** Whether [a] is strictly wider than [b]. Long products: no overflow for any two Int ratios. */
    private fun wider(a: PipAspect, b: PipAspect): Boolean =
        a.width.toLong() * b.height > b.width.toLong() * a.height
}
