package nook.feature.call.extras

import nook.core.common.collections.BoundedRecentSet
import nook.core.protocol.overlay.CallExtrasMessage
import nook.core.protocol.overlay.SnapshotReply

/**
 * Where "Take a photo together" stands on this phone (ADR-119). Never stored; gone with the call. Every stage but
 * [Idle] names the session ([epoch]) its request belongs to: a request never crosses into another session.
 */
sealed interface SnapshotStage {
    data object Idle : SnapshotStage

    /** This phone asked [request] at [sinceNanos]; the partner has [SnapshotMachine.ANSWER_NANOS] to answer. */
    data class Asking(val request: Long, val sinceNanos: Long, val epoch: Int) : SnapshotStage

    /** The partner asked [request]; this phone shows a fresh dialog until the person answers or it lapses. */
    data class Asked(val request: Long, val sinceNanos: Long, val epoch: Int) : SnapshotStage

    /** Both said yes to [request]: a short countdown, then each phone takes its own still. */
    data class Countdown(val request: Long, val endsAtNanos: Long, val epoch: Int) : SnapshotStage

    /** The still of [request] is being taken now: exactly once. */
    data class Capturing(val request: Long, val epoch: Int) : SnapshotStage
}

/** A calm sentence the call screen shows once (ADR-119). */
enum class SnapshotNotice {
    /** The partner said Not now, or let the question lapse. */
    Declined,

    /** No answer within the time. */
    NoAnswer,

    /** The partner's phone cannot take part now (covered, private, camera off, busy). */
    PartnerUnavailable,

    /** The partner withdrew the question, or stopped the countdown. */
    Cancelled,

    /** This phone cannot take part now: a Private or Sleep call, covered, the camera off, or no partner to ask. */
    NotNow,

    /** The still went into the conversation, protected, and is in the vault. */
    Saved,

    /** The still could not be taken or kept; nothing was saved. */
    Failed,
}

/** What a transition asks the caller to do, after leaving the machine's lock. */
sealed interface SnapshotEffect {
    data class Send(val message: CallExtrasMessage) : SnapshotEffect

    /** Take this phone's own still for [request] now. Emitted only from [SnapshotStage.Countdown]. */
    data class Capture(val request: Long) : SnapshotEffect

    data class Notify(val notice: SnapshotNotice) : SnapshotEffect
}

/**
 * The consented snapshot (ADR-119, COUPLE_FEATURES.md H1) as a pure state machine. Not thread-safe: its owner
 * serialises calls. O(1) per event; memory O(1) (the recent-request set holds [RECENT_REQUESTS] ids).
 *
 * The invariant ROADMAP M9D asks for, "a consented snapshot never occurs without a fresh acceptance":
 * [SnapshotEffect.Capture] is emitted only when a [SnapshotStage.Countdown] ends, and a countdown starts only
 * - on the asking phone, from an Accept that names this phone's current request and arrives within its
 *   [ANSWER_NANOS] window, or
 * - on the asked phone, from the person's own Accept in the dialog of exactly that request, within the same window.
 *
 * Every request is fresh: a new random id per ask, never accepted twice, and a repeat of a recent id is ignored, so a
 * duplicated or replayed Ask never reopens a dialog that was answered. There is no standing permission: once a
 * request ends, by a capture or otherwise, the next needs a new ask and a new Accept. Anything that makes the phone
 * unfit ([restrict]: a Private or Sleep call, covered, the camera off, the call or overlay gone) ends the request at
 * once, before or during the countdown, and a still that arrives afterwards is discarded ([captured] returns false).
 * A request belongs to one session: its owner calls [enter] with the current session before every event, and a
 * request of another session ends there, so an answer in a new session never matches an old request (security
 * review L2). The person's Accept counts only [ARM_NANOS] or more after the question appeared, so a tap meant for
 * something else on the call screen never becomes the acceptance (security review L1).
 */
class SnapshotMachine {
    var stage: SnapshotStage = SnapshotStage.Idle
        private set

    /** The session of the events now coming in, as last given to [enter]. */
    private var epoch: Int = 0

    private val recent = BoundedRecentSet<Long>(RECENT_REQUESTS)

    /**
     * The session of the next events is [epoch]. When it differs from the current request's, that request ends here at
     * once with nothing sent (its session is gone, and the partner's phone ends its own the same way). O(1).
     */
    fun enter(epoch: Int): List<SnapshotEffect> {
        this.epoch = epoch
        val current = stage
        return if (current == SnapshotStage.Idle || current.epoch() == epoch) {
            emptyList()
        } else {
            idle(SnapshotNotice.NotNow)
        }
    }

    private fun SnapshotStage.epoch(): Int? = when (this) {
        SnapshotStage.Idle -> null
        is SnapshotStage.Asking -> epoch
        is SnapshotStage.Asked -> epoch
        is SnapshotStage.Countdown -> epoch
        is SnapshotStage.Capturing -> epoch
    }

    /** The person tapped "Take a photo together" with a fresh random [request]. */
    fun ask(request: Long, allowed: Boolean, nowNanos: Long): List<SnapshotEffect> = when {
        !allowed -> listOf(SnapshotEffect.Notify(SnapshotNotice.NotNow))
        stage != SnapshotStage.Idle || request in recent -> emptyList()
        else -> {
            recent.add(request)
            stage = SnapshotStage.Asking(request, nowNanos, epoch)
            listOf(SnapshotEffect.Send(CallExtrasMessage.SnapshotAsk(request)))
        }
    }

    /** The partner's Ask. Shown only when idle and allowed; otherwise answered Unavailable without a dialog. */
    fun partnerAsked(request: Long, allowed: Boolean, nowNanos: Long): List<SnapshotEffect> {
        val current = stage
        return when {
            // A repeat of the question already on screen, or of one already answered: nothing new.
            current is SnapshotStage.Asked && current.request == request -> emptyList()
            request in recent -> emptyList()
            !allowed || current != SnapshotStage.Idle -> {
                recent.add(request)
                listOf(answer(request, SnapshotReply.Unavailable))
            }
            else -> {
                recent.add(request)
                stage = SnapshotStage.Asked(request, nowNanos, epoch)
                emptyList()
            }
        }
    }

    /**
     * The person tapped Accept in the dialog of [request]: the only way this phone ever agrees. A tap sooner than
     * [ARM_NANOS] after the question appeared is ignored (the dialog stays): it was meant for something else.
     */
    fun accept(request: Long, allowed: Boolean, nowNanos: Long): List<SnapshotEffect> {
        val current = stage as? SnapshotStage.Asked ?: return emptyList()
        if (current.request != request) return emptyList()
        if (allowed && nowNanos - current.sinceNanos < ARM_NANOS) return emptyList()
        if (!allowed || nowNanos - current.sinceNanos > ANSWER_NANOS) {
            stage = SnapshotStage.Idle
            return listOf(
                answer(request, SnapshotReply.Unavailable),
                SnapshotEffect.Notify(SnapshotNotice.NotNow),
            )
        }
        stage = SnapshotStage.Countdown(request, nowNanos + COUNTDOWN_NANOS, current.epoch)
        return listOf(answer(request, SnapshotReply.Accept))
    }

    /** The person tapped Not now (or closed the dialog) for [request]. */
    fun decline(request: Long): List<SnapshotEffect> {
        val current = stage as? SnapshotStage.Asked ?: return emptyList()
        if (current.request != request) return emptyList()
        stage = SnapshotStage.Idle
        return listOf(answer(request, SnapshotReply.Decline))
    }

    /** The partner's answer: it counts only for this phone's current request, within its window. */
    fun partnerAnswered(request: Long, reply: SnapshotReply, allowed: Boolean, nowNanos: Long): List<SnapshotEffect> {
        val current = stage as? SnapshotStage.Asking ?: return emptyList()
        if (current.request != request || nowNanos - current.sinceNanos > ANSWER_NANOS) return emptyList()
        return when (reply) {
            SnapshotReply.Accept -> if (allowed) {
                stage = SnapshotStage.Countdown(request, nowNanos + COUNTDOWN_NANOS, current.epoch)
                emptyList()
            } else {
                stage = SnapshotStage.Idle
                listOf(cancel(request), SnapshotEffect.Notify(SnapshotNotice.NotNow))
            }
            SnapshotReply.Decline -> idle(SnapshotNotice.Declined)
            SnapshotReply.Unavailable -> idle(SnapshotNotice.PartnerUnavailable)
        }
    }

    /** The partner withdrew [request]: its dialog closes, or its countdown stops before any still. */
    fun partnerCancelled(request: Long): List<SnapshotEffect> = when (val current = stage) {
        is SnapshotStage.Asked -> if (current.request == request) idle(SnapshotNotice.Cancelled) else emptyList()
        is SnapshotStage.Countdown -> if (current.request == request) idle(SnapshotNotice.Cancelled) else emptyList()
        is SnapshotStage.Asking -> if (current.request == request) idle(SnapshotNotice.Cancelled) else emptyList()
        SnapshotStage.Idle, is SnapshotStage.Capturing -> emptyList()
    }

    /** The person withdrew their own question, or stopped a countdown. */
    fun cancel(): List<SnapshotEffect> = when (val current = stage) {
        is SnapshotStage.Asking -> {
            stage = SnapshotStage.Idle
            listOf(cancel(current.request))
        }
        is SnapshotStage.Countdown -> {
            stage = SnapshotStage.Idle
            listOf(cancel(current.request))
        }
        is SnapshotStage.Asked -> decline(current.request)
        SnapshotStage.Idle, is SnapshotStage.Capturing -> emptyList()
    }

    /**
     * The phone stopped being fit for a snapshot (or the call or overlay ended): whatever was under way ends now.
     * A countdown never reaches its capture; a capture in flight is discarded when it returns.
     */
    fun restrict(): List<SnapshotEffect> = when (val current = stage) {
        SnapshotStage.Idle -> emptyList()
        is SnapshotStage.Asking -> {
            stage = SnapshotStage.Idle
            listOf(cancel(current.request), SnapshotEffect.Notify(SnapshotNotice.NotNow))
        }
        is SnapshotStage.Asked -> {
            stage = SnapshotStage.Idle
            listOf(answer(current.request, SnapshotReply.Unavailable))
        }
        is SnapshotStage.Countdown -> {
            stage = SnapshotStage.Idle
            listOf(cancel(current.request), SnapshotEffect.Notify(SnapshotNotice.NotNow))
        }
        is SnapshotStage.Capturing -> {
            stage = SnapshotStage.Idle
            listOf(SnapshotEffect.Notify(SnapshotNotice.NotNow))
        }
    }

    /** Time passes: windows lapse and a finished countdown captures, if the phone is still fit. */
    fun tick(allowed: Boolean, nowNanos: Long): List<SnapshotEffect> = when (val current = stage) {
        is SnapshotStage.Asking -> if (nowNanos - current.sinceNanos > ANSWER_NANOS) {
            stage = SnapshotStage.Idle
            listOf(cancel(current.request), SnapshotEffect.Notify(SnapshotNotice.NoAnswer))
        } else {
            emptyList()
        }
        is SnapshotStage.Asked -> if (nowNanos - current.sinceNanos > ANSWER_NANOS) {
            stage = SnapshotStage.Idle
            listOf(answer(current.request, SnapshotReply.Decline))
        } else {
            emptyList()
        }
        is SnapshotStage.Countdown -> when {
            !allowed -> restrict()
            nowNanos >= current.endsAtNanos -> {
                stage = SnapshotStage.Capturing(current.request, current.epoch)
                listOf(SnapshotEffect.Capture(current.request))
            }
            else -> emptyList()
        }
        SnapshotStage.Idle, is SnapshotStage.Capturing -> emptyList()
    }

    /**
     * The still of [request] came back ([ok] when one was taken). True only when it may be kept: this exact capture
     * is still the one under way and the phone is still fit. Either way the request is over.
     */
    fun captured(request: Long, ok: Boolean, allowed: Boolean): Boolean {
        val current = stage as? SnapshotStage.Capturing ?: return false
        if (current.request != request) return false
        stage = SnapshotStage.Idle
        return ok && allowed
    }

    private fun idle(notice: SnapshotNotice): List<SnapshotEffect> {
        stage = SnapshotStage.Idle
        return listOf(SnapshotEffect.Notify(notice))
    }

    private fun answer(request: Long, reply: SnapshotReply) =
        SnapshotEffect.Send(CallExtrasMessage.SnapshotAnswer(request, reply))

    private fun cancel(request: Long) = SnapshotEffect.Send(CallExtrasMessage.SnapshotCancel(request))

    companion object {
        /** PROTOCOL.md section 9.3: an ask is answered within 30 seconds or it lapses on both phones. */
        const val ANSWER_MILLIS = 30_000L
        const val COUNTDOWN_MILLIS = 3_000L

        /** The dialog's Accept counts only this long after the question appeared (security review L1). */
        const val ARM_MILLIS = 600L
        const val ARM_NANOS = ARM_MILLIS * 1_000_000L
        const val RECENT_REQUESTS = 16
        const val ANSWER_NANOS = ANSWER_MILLIS * 1_000_000L
        const val COUNTDOWN_NANOS = COUNTDOWN_MILLIS * 1_000_000L
    }
}
