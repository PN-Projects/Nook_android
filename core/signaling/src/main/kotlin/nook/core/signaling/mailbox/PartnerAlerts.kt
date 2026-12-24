package nook.core.signaling.mailbox

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import nook.core.common.platform.NookClock
import nook.core.common.result.Outcome
import nook.core.protocol.mailbox.MailboxMessage

/**
 * Tells the partner's closed Nook that something new waits (ADR-083): one content-free [MailboxMessage.Waiting] per
 * spell apart, so the partner's Companion Link can show its neutral "New message" notification.
 *
 * A spell apart starts when this phone stores a message while the two phones have no chat link, and ends when the
 * link forms ([together]). The policy:
 * - only to a partner whose last session announced its Companion Link on ([listening]; security review M3): with the
 *   link off nobody would receive it, and a broker would learn timing for nothing;
 * - the first stored message of a spell alerts at once, while the person is in Nook and the device is unlocked, which
 *   the sending key needs (protocol review H2); real time, with no coalescing delay;
 * - within a spell, the next alert waits at least [REPEAT_MILLIS] after the last one, however many messages follow
 *   (a burst, a photo and its caption, a long conversation with a closed Nook: one alert per [REPEAT_MILLIS]);
 * - never two attempts within [MIN_GAP_MILLIS], counted from when each send starts, whatever it became: a link that
 *   forms and drops again, a send that the link cut short after it reached a broker, or a failing broker never brings
 *   two frames closer (protocol review M3, round-2 L3; security review L3, L5). A message stored inside that gap gets
 *   no alert of its own; the one before it already told the partner something waits.
 *
 * O(1) time and memory per call: one pending job, two times and two flags (times since boot, so a clock change
 * neither skips nor bunches alerts). Kept in memory only: a restarted process may alert once at once. A send that
 * fails (no seeded mailbox, no broker) is not retried: the next stored message tries again after the gap, and the
 * partner sees the message when the two phones next meet anyway. Never carries content, a count or what kind of
 * message it was.
 */
class PartnerAlerts(
    private val send: suspend (MailboxMessage) -> Outcome<Unit>,
    private val clock: NookClock,
    private val scope: CoroutineScope,
) {
    private var pending: Job? = null
    private var lastAttempt: Long? = null
    private var lastSent: Long? = null
    private var alertedThisSpell = false

    /** Null until known: no alert goes to a partner of unknown state. */
    private var partnerListens: Boolean? = null

    /** A message was stored while the phones had no chat link. */
    @Synchronized
    fun queued() {
        if (partnerListens != true || pending?.isActive == true) return
        val now = clock.bootElapsedMillis()
        if (lastAttempt?.let { now - it < MIN_GAP_MILLIS } == true) return
        if (alertedThisSpell && lastSent?.let { now - it < REPEAT_MILLIS } == true) return
        lastAttempt = now
        val launched = scope.launch(start = CoroutineStart.LAZY) {
            if (attempt() is Outcome.Success) sent(coroutineContext[Job])
        }
        pending = launched
        launched.start()
    }

    /** The chat link formed: the partner sees new messages directly, and the next spell apart may alert again. */
    @Synchronized
    fun together() {
        pending?.cancel()
        pending = null
        alertedThisSpell = false
    }

    /** A session told whether the partner's Companion Link is on now. */
    @Synchronized
    fun listening(on: Boolean) {
        partnerListens = on
    }

    /** Storage locked: what the partner said is read again from the encrypted database after the next unlock. */
    @Synchronized
    fun forget() {
        partnerListens = null
    }

    /** What the encrypted database remembers from an earlier session; never overrides what a session told since. */
    @Synchronized
    fun remembered(on: Boolean) {
        if (partnerListens == null) partnerListens = on
    }

    /** A send that throws counts as failed: the next stored message tries again. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun attempt(): Outcome<Unit>? = try {
        send(MailboxMessage.Waiting(clock.nowEpochMillis()))
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    /** Only the alert of the current spell counts: one that [together] already let go never delays the next spell. */
    @Synchronized
    private fun sent(job: Job?) {
        lastSent = clock.bootElapsedMillis()
        // An alert of a spell that already ended counts for the gap, never for the next spell's repeat interval.
        if (job != null && job === pending) alertedThisSpell = true
    }

    companion object {
        /** At most one alert this often within one spell apart. */
        const val REPEAT_MILLIS = 10L * 60 * 1000

        /** Never two alerts closer than this, whatever the link did in between. */
        const val MIN_GAP_MILLIS = 60_000L
    }
}

/**
 * Shows the neutral "New message" notification for a [MailboxMessage.Waiting] (ADR-083). Bound by the chat feature,
 * which owns that notification and the person's choice to hide it; the Companion Link only calls it.
 */
fun interface WaitingNotice {
    fun show()
}
