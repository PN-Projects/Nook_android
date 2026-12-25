package nook.core.signaling.mailbox

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import nook.core.common.platform.NookClock
import nook.core.common.ratelimit.TokenBucket
import nook.core.common.result.Outcome
import nook.core.protocol.mailbox.MailboxCodec
import nook.core.protocol.mailbox.MailboxMessage
import nook.core.protocol.mailbox.SmallChatCodec
import nook.core.protocol.mailbox.SmallText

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
 * - never two attempts within [MIN_GAP_MILLIS], counted from when each Waiting starts and each SmallChat text was
 *   sent, whatever it became: a link that forms and drops again, a send that the link cut short after it reached a
 *   broker, or a failing broker never brings two frames closer (protocol review M3, round-2 L3; security review L3,
 *   L5). A message stored inside that gap gets no alert of its own; the one before it already told the partner
 *   something waits.
 *
 * **Short texts (ADR-086).** To a partner whose last session also announced SMALL_CHAT, and only while this person
 * allows it ([textsAllowed], checked again before every part), a plain short text goes as SmallChat instead,
 * carrying the message itself:
 * - in order, one at a time, each part stamped as it goes;
 * - at most [TEXT_BURST] at once and then [TEXT_PER_MINUTE] a minute, at most [TEXT_QUEUE] waiting, and at most
 *   [TEXT_PARTS_PER_DAY] parts a UTC day, so the mailbox chain's skip budget stays for invitations (protocol review
 *   M4);
 * - [withdraw] takes back a text edited or deleted before it went (a part already published cannot be), and
 *   [withdrawAll] everything when sharing is turned off or storage locks;
 * - a text that does not qualify, does not fit or fails falls back to the Waiting policy; one that was sent counts as
 *   the spell's alert, and one sent after something earlier in the spell did not go early says so
 *   ([SmallText.earlierWaiting]).
 *
 * The message still goes under the chat ratchet at the next session: the early copy never replaces delivery.
 *
 * O(1) time and memory per call: one pending job, two times and a few flags (times since boot, so a clock change
 * neither skips nor bunches alerts), plus the bounded text queue. Kept in memory only: a restarted process may alert
 * once at once, and its day count starts again. A Waiting that fails (no seeded mailbox, no broker) is not retried:
 * the next stored message tries again after the gap, and the partner sees the message when the two phones next meet
 * anyway. A Waiting never carries content, a count or what kind of message it was.
 */
@Suppress("TooManyFunctions") // Alerts, the text queue and its withdrawals share one lock.
class PartnerAlerts(
    private val send: suspend (MailboxMessage) -> Outcome<Unit>,
    private val clock: NookClock,
    private val scope: CoroutineScope,
    /** Whether this person lets short texts go to a closed Nook now (ADR-086, its own switch, off by default). */
    private val textsAllowed: () -> Boolean = { false },
    /** Whether this person shares "Tell your partner when you write" now (rule 11): checked before every alert. */
    private val alertsAllowed: () -> Boolean = { true },
) {
    private class Queued(val text: SmallText, val spell: Long)

    private var pending: Job? = null
    private var lastAttempt: Long? = null
    private var lastSent: Long? = null
    private var alertedThisSpell = false

    /** Something written in this spell did not go early: the next text that does says so. */
    private var missedThisSpell = false

    /** Null until known: no alert goes to a partner of unknown state. */
    private var partnerListens: Boolean? = null
    private var partnerTexts = false

    private val texts = ArrayDeque<Queued>()
    private var textJob: Job? = null
    private var inFlight: ByteArray? = null
    private var inFlightSpell = -1L
    private var spell = 0L
    private var partsDay = -1L
    private var partsToday = 0
    private val textRate = TokenBucket(TEXT_PER_MINUTE / SECONDS_PER_MINUTE, TEXT_BURST, clock.monotonicNanos())

    /**
     * A message was stored while the phones had no chat link. [text]: the message itself, when it is plain text the
     * sender did not protect (no capture protection, no timer), so it may go as SmallChat (ADR-086).
     */
    @Synchronized
    fun queued(text: SmallText? = null) {
        if (partnerListens != true || !alerting()) return
        if (text != null && tookText(text)) return
        missedThisSpell = true
        if (pending?.isActive == true) return
        val now = clock.bootElapsedMillis()
        if (lastAttempt?.let { now - it < MIN_GAP_MILLIS } == true) return
        if (alertedThisSpell && lastSent?.let { now - it < REPEAT_MILLIS } == true) return
        lastAttempt = now
        val launched = scope.launch(start = CoroutineStart.LAZY) {
            // Checked again as it goes: the switch may have turned off since (security review round 2, L1).
            if (!alerting()) return@launch
            if (attempt(MailboxMessage.Waiting(clock.nowEpochMillis())) is Outcome.Success) sent(coroutineContext[Job])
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
        missedThisSpell = false
        // What is still queued arrives over the link now; the parts of the text already on its way finish.
        texts.clear()
        spell++
    }

    /**
     * A session told whether the partner's Companion Link is on now ([on]) and whether it keeps short messages
     * ([texts], ADR-086; never without [on]).
     */
    @Synchronized
    fun listening(on: Boolean, texts: Boolean = false) {
        partnerListens = on
        partnerTexts = on && texts
        // A partner that no longer keeps texts gets none of those still waiting (protocol review round 2, L3).
        // No fallback here: a session is forming, and the messages go over it (security review round 3, Low-3).
        if (!partnerTexts) withdrawAll(fallback = false)
    }

    /** Storage locked: what the partner said is read again after the next unlock, and no text goes meanwhile. */
    @Synchronized
    fun forget() {
        partnerListens = null
        partnerTexts = false
        withdrawAll()
    }

    /** What the encrypted database remembers from an earlier session; never overrides what a session told since. */
    @Synchronized
    fun remembered(on: Boolean, texts: Boolean = false) {
        if (partnerListens == null) {
            partnerListens = on
            partnerTexts = on && texts
        }
    }

    /**
     * The person edited or deleted the message [id] (ADR-086, protocol review M3): its text is no longer sent early,
     * and the remaining parts of one on its way stop. The message still waits in the outbox (an edit) or its deletion
     * does, so the partner is told as for any message that does not go early (round 2, M3).
     */
    @Synchronized
    fun withdraw(id: ByteArray) {
        // Only what belongs to this spell apart is told again; a text of a spell that ended went over the link
        // (protocol review round 3, L-A).
        var withdrawn = texts.removeAll { it.text.id.contentEquals(id) && it.spell == spell }
        texts.removeAll { it.text.id.contentEquals(id) }
        if (inFlight?.contentEquals(id) == true) {
            withdrawn = withdrawn || inFlightSpell == spell
            stopSending()
        }
        if (withdrawn) {
            // Marked before the next text is taken, so it carries bit 1 (round 3, L-C).
            missedThisSpell = true
            queued()
        }
        if (texts.isNotEmpty() && textJob?.isActive != true) startTexts()
    }

    /**
     * Short texts are no longer allowed (sharing turned off, storage locked, the partner no longer keeps them): nothing
     * more of them goes. What they were for still waits, so the Waiting policy applies, if alerts are still allowed.
     */
    @Synchronized
    fun withdrawAll(fallback: Boolean = true) {
        val had = texts.any { it.spell == spell } || (textJob?.isActive == true && inFlightSpell == spell)
        texts.clear()
        stopSending()
        if (had && fallback) queued()
    }

    private fun stopSending() {
        textJob?.cancel()
        textJob = null
        inFlight = null
    }

    /** Queues [text] as SmallChat when the partner keeps texts, the person allows it, it fits and the bounds allow. */
    private fun tookText(text: SmallText): Boolean {
        if (!partnerTexts || texts.size >= TEXT_QUEUE || !allowed()) return false
        val size = SmallChatCodec.payloadSize(text) ?: return false
        val parts = (size + PART_ROUND) / PART_SIZE
        if (!roomToday(parts)) return false
        if (!textRate.tryAcquire(clock.monotonicNanos())) return false
        partsToday += parts
        texts.addLast(Queued(text, spell))
        if (textJob?.isActive != true) startTexts()
        return true
    }

    private fun startTexts() {
        val launched = scope.launch(start = CoroutineStart.LAZY) { sendTexts(coroutineContext[Job]) }
        textJob = launched
        launched.start()
    }

    /** Whether [parts] more parts fit today's budget (UTC day); counted by the caller once queued. */
    private fun roomToday(parts: Int): Boolean {
        val day = Math.floorDiv(clock.nowEpochMillis(), MILLIS_PER_DAY)
        if (day != partsDay) {
            partsDay = day
            partsToday = 0
        }
        return partsToday + parts <= TEXT_PARTS_PER_DAY
    }

    /**
     * One text at a time, in order; the job ends (under the lock) when the queue is empty. A job that was stopped
     * ([withdraw], [withdrawAll]) takes nothing more, even before its cancellation reaches a suspension point.
     */
    private suspend fun sendTexts(me: Job?) {
        while (true) {
            val next = synchronized(this) {
                if (textJob !== me) return
                texts.removeFirstOrNull().also { queued ->
                    inFlight = queued?.text?.id
                    inFlightSpell = queued?.spell ?: -1L
                    if (queued == null) textJob = null
                }
            } ?: return
            // Bit 1 says what is true as it goes: something earlier in this spell did not go early (round 2, M4).
            val missed = synchronized(this) { missedThisSpell }
            val stamped = if (missed) next.text.withEarlierWaiting() else next.text
            val sent = sendText(stamped)
            synchronized(this) {
                if (textJob !== me) {
                    // Withdrawn while on its way: nothing more of it and no fallback; a whole text that went still
                    // counts for the gap (round 2, L3).
                    if (sent) recordSent(next.spell)
                    return
                }
                inFlight = null
                if (sent) {
                    recordSent(next.spell)
                } else if (next.spell == spell) {
                    // Not delivered early: the partner is still told something waits (one lock: protocol review L3).
                    queued()
                }
            }
        }
    }

    private fun recordSent(ofSpell: Long) {
        val now = clock.bootElapsedMillis()
        lastAttempt = now
        lastSent = now
        if (ofSpell == spell) alertedThisSpell = true
    }

    /** Each part stamped as it goes; stops at the first failure or when texts are no longer allowed. */
    private suspend fun sendText(text: SmallText): Boolean {
        val chunks = SmallChatCodec.chunks(text) ?: return false
        return try {
            chunks.indices.all { part ->
                allowed() && MailboxMessage.SmallChat(clock.nowEpochMillis(), text.id, part, chunks.size, chunks[part])
                    .let { message -> attempt(message).also { message.wipe() } } is Outcome.Success
            }
        } finally {
            chunks.forEach { it.fill(0) }
        }
    }

    /** A setting that cannot be read counts as not allowed. */
    private fun allowed(): Boolean = runCatching(textsAllowed).getOrDefault(false)

    private fun alerting(): Boolean = runCatching(alertsAllowed).getOrDefault(false)

    /** A send that throws counts as failed: the next stored message tries again. */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun attempt(message: MailboxMessage): Outcome<Unit>? = try {
        send(message)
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

        /** SmallChat texts at once (ADR-086). */
        const val TEXT_BURST = 8

        /** SmallChat texts a minute after the burst. */
        const val TEXT_PER_MINUTE = 6

        /** SmallChat texts waiting to be sent. */
        const val TEXT_QUEUE = 8

        /**
         * SmallChat parts a UTC day. Each part takes one index of each held generation's day chain, so a receiver that
         * missed a whole day of texts still crosses that gap well inside ADR-067's fast-forward bound of 1,024, with
         * room for invitations.
         */
        const val TEXT_PARTS_PER_DAY = 120

        private const val PART_SIZE = MailboxCodec.MAX_CHUNK
        private const val PART_ROUND = PART_SIZE - 1
        private const val MILLIS_PER_DAY = 86_400_000L
        private const val SECONDS_PER_MINUTE = 60.0
    }
}

/**
 * Shows the neutral "New message" notification for a [MailboxMessage.Waiting] (ADR-083) or a SmallChat message
 * (ADR-086). Bound by the chat feature, which owns that notification and the person's choice to hide it; the
 * Companion Link only calls it.
 */
fun interface WaitingNotice {
    fun show()
}
