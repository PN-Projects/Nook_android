package nook.feature.location

import kotlinx.coroutines.flow.StateFlow
import nook.core.protocol.location.LocationId
import nook.core.protocol.location.ShareMode
import nook.core.protocol.location.SharePrecision
import nook.core.protocol.location.StopReason

/** This phone's own share as the screens and the notification show it: no coordinate, ever. */
data class OwnView(
    val precision: SharePrecision,
    val startedAtMillis: Long,
    val endsAtMillis: Long,
    /** Battery below 15 percent: updates are slower, and the partner is told (acceptance test 8). */
    val lowBattery: Boolean,
    /** The phone's location setting is off: nothing is sent until it is on again. */
    val locationOff: Boolean,
    /** Updates reach the partner now: a connected session whose partner speaks location, and the indicator shows. */
    val reaching: Boolean,
    /** Whether Extend can add more time (at most seven days from the start, ADR-117). */
    val canExtend: Boolean,
    /**
     * Updates go to the partner's mailbox now (ADR-117): no session, the person's "Keep updating when not connected"
     * on, and the partner's Nook listening. They go out while this phone is unlocked.
     */
    val viaMailbox: Boolean = false,
    /**
     * Wall clock, for display: when the share ends unless the person confirms it (shares longer than a day, ADR-117);
     * null when the share ends before any confirmation is needed.
     */
    val confirmByMillis: Long? = null,
    /** The 12-hour reminder is due: the notification and the banner ask for the confirmation tap now. */
    val confirmDue: Boolean = false,
    /** Live, or Find for Find each other. */
    val mode: ShareMode = ShareMode.Live,
)

/** The partner's share as the Location screen shows it. Memory only. */
sealed interface PartnerView {
    /** Sharing now. [endsAtMillis] is this phone's wall-clock estimate of the end, for display only. */
    data class Sharing(
        val share: PartnerShare,
        val endsAtMillis: Long,
        val silent: Boolean,
        /** Milliseconds since the newest update arrived (the freshness line). */
        val ageMillis: Long,
    ) : PartnerView

    /**
     * The final status after a stop or the end time (LOCATION_SHARING.md section 5): the point and the trail are
     * already wiped. [byMe] when this phone asked to stop seeing it.
     */
    data class Ended(val reason: StopReason, val byMe: Boolean) : PartnerView
}

/** This phone asked for the partner's location. */
enum class AskState { Waiting, Declined }

/** The partner asked for this phone's location, suggesting a duration and precision. Memory only. */
data class IncomingRequest(
    val id: LocationId,
    val durationMillis: Long,
    val precision: SharePrecision,
    val receivedAtMillis: Long,
)

/** Everything the location screens show, as one value. */
data class LocationState(
    val own: OwnView? = null,
    val partner: PartnerView? = null,
    val asking: AskState? = null,
    val incoming: IncomingRequest? = null,
    /** A session is connected and the partner's Nook speaks location (Caps bit 31). */
    val reachable: Boolean = false,
    /** Why this phone ended its own share by itself (the indicator could not be shown); null when nothing to say. */
    val notice: LocationProblem? = null,
    /** A share interrupted by the process ending: offered to resume or stop, never resumed by itself. */
    val interrupted: InterruptedView? = null,
    /** Find each other (ADR-117): asking, asked, running or declined; null when none. */
    val find: FindView? = null,
    /** The partner's last session said its Nook takes location through the mailbox (Caps bits 31 and 33). */
    val partnerMailbox: Boolean = false,
)

/**
 * A share that was running when Nook's process ended (re-review M-B): nothing is read or sent until the person taps
 * Resume; with no answer it ends at [endsAtMillis] (wall clock, for display).
 */
data class InterruptedView(val precision: SharePrecision, val endsAtMillis: Long)

/** Why an action did not happen; each has calm copy on the screen. */
enum class LocationProblem {
    NotPaired,
    Paused,
    NoPermission,
    LocationOff,
    NotConnected,
    AlreadySharing,
    StorageLocked,
    NoFix,
    Busy,

    /** Notifications are off for Nook: a share always shows one, so it does not start (rule 15). */
    Notifications,

    /** Android refused the location service: the share is recorded but nothing is read until it starts. */
    Service,

    /**
     * The share ended because its notification could not be shown (notifications or the location channel turned off
     * for Nook): a share never runs without its indicator (rule 15, security review H2).
     */
    NoIndicator,

    /** The share ended because it was not confirmed within a day (shares longer than a day, ADR-117). */
    NotConfirmed,

    /** Find each other needs this phone's precise location, and the partner's Nook to support it (ADR-117). */
    FindUnavailable,

    /** Find each other ended: one of the two phones stopped it, its time ran out, or the connection dropped. */
    FindEnded,
}

/** What [SharerPresence.verify] found. */
enum class IndicatorCheck {
    /** The notification is on screen: sampling may run. */
    Visible,

    /** The service runs but its notification is gone (swiped away, from Android 14): it is being posted again. */
    Missing,

    /** Notifications or the location channel are off for Nook: no indicator can be shown, so the share must end. */
    Blocked,

    /** The service is not running (not started yet, or refused by Android). */
    NotRunning,
}

/**
 * The persistent notification of a running share (LOCATION_SHARING.md section 4): Android's foreground service of
 * type location. [show] is called only while a Nook screen is visible (the platform's rule for starting it). Sampling
 * runs only while [shown] is true, and [shown] means the notification was verified on screen, not merely that the
 * service started (security review H2): no position is ever read without the indicator (rule 15).
 */
interface SharerPresence {
    val shown: StateFlow<Boolean>

    /** Starts the service if it is not running; false when Android refused. */
    fun show(): Boolean

    /** Whether a notification can be shown at all: notifications on for Nook and the location channel not blocked. */
    fun canShow(): Boolean

    /**
     * Checks now that the notification is on screen and updates [shown]; a notification that was swiped away is
     * posted again. Called on every engine tick and before every update is sent.
     */
    fun verify(): IndicatorCheck
}
