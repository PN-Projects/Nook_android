package nook.feature.intimacy

import kotlinx.coroutines.flow.first
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.feature.intimacy.wire.ActivityKind
import nook.feature.intimacy.wire.HeatLevel
import nook.feature.intimacy.wire.IntimacyWire
import nook.feature.intimacy.wire.Position
import nook.feature.intimacy.wire.Session
import nook.feature.intimacy.wire.Stance

/**
 * Heat levels and the shared activity with its consent tools (INTIMACY_MODE.md sections 3.2 and 3.3, ADR-109 item 5).
 *
 * The activity is co-edited (its session and card position), but consent is not: each person writes only their own
 * stance (joined, paused, stopped), so a pause can never be overwritten by the partner's concurrent "next card". The
 * activity shows only while both joined and neither paused nor stopped ([SpaceModel.phase]). Pause and Stop are one
 * write each, sent at once over the open session; the partner's screen follows when that write arrives. Every stance
 * write goes through [SpaceCore.writeStance]: its own lock, never queued behind another action or its timeout. A
 * stance names the session's tag ([nook.feature.intimacy.wire.Session.tag]), so a join counts only for the exact
 * session (its level included) this person saw.
 */
internal class SpaceActivities(private val core: SpaceCore) {
    /** This person's heat level; an activity uses the lower of both. */
    suspend fun setHeat(level: HeatLevel): Outcome<Unit> = core.withOpen { u ->
        val saved = core.save(u, u.record.value.copy(heat = level))
        if (saved is Outcome.Failure) return@withOpen saved
        // Not shared yet: the level is kept here and goes with the first stance once both are together.
        if (!core.mineIs(core.keys.view.first(), u.publicKey)) return@withOpen Outcome.Unit
        val shared = core.writeStance { content ->
            val mine = content.myStance
            Stance(level, mine?.session ?: Stance.NONE, mine?.flags ?: 0)
        }
        val notTogether = shared is Outcome.Failure && shared.error.code == ErrorCode.PEER_ILLEGAL_TRANSITION
        if (notTogether) Outcome.Unit else shared
    }

    /**
     * Proposes an activity of [kind] (question cards, our own cards or an Intimacy call, ADR-121) at [level], capped at
     * the agreed level. Nothing shows, and no call starts, until the partner joins: the mutual consent check.
     */
    suspend fun propose(level: HeatLevel, kind: ActivityKind = ActivityKind.QuestionCards): Outcome<Unit> =
        core.withTogether { u, seal, content ->
            val phase = SpaceModel.phase(content.session, content.myStance, content.partnerStance)
            if (phase !is Phase.Idle && phase !is Phase.Ended) {
                return@withTogether failure(ErrorCode.PEER_ILLEGAL_TRANSITION)
            }
            val agreed = HeatLevel.agreed(u.record.value.heat, content.partnerStance?.heat)
            val session = Session(
                core.random.nextBytes(IntimacyWire.ID_SIZE),
                kind,
                if (level.ordinal <= agreed.ordinal) level else agreed,
                core.random.nextBytes(IntimacyWire.SEED_SIZE),
            )
            val sessionBytes = core.sealValue(seal, IntimacyCollections.ACTIVITY, IntimacyCollections.ITEM_SESSION) {
                IntimacyWire.encodeSession(session)
            } ?: return@withTogether failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
            val positionBytes = core.sealValue(seal, IntimacyCollections.ACTIVITY, IntimacyCollections.ITEM_POSITION) {
                IntimacyWire.encodePosition(Position(session.id, 0))
            } ?: return@withTogether failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
            val written = core.engine.change(IntimacyCollections.activity) {
                add(IntimacyCollections.sessionItem, IntimacyCollections.ITEM_SESSION)
                setValue(IntimacyCollections.sessionItem, sessionBytes)
                add(IntimacyCollections.positionItem, IntimacyCollections.ITEM_POSITION)
                setValue(IntimacyCollections.positionItem, positionBytes)
            }
            if (written is Outcome.Failure) return@withTogether written
            val tag = session.tag
            core.writeStance { Stance(u.record.value.heat, tag, Stance.JOINED) }
        }

    suspend fun join(): Outcome<Unit> = stance { phase, _ ->
        if (phase is Phase.Proposed && !phase.byMe) Stance.JOINED else null
    }

    /** "Not now": a gentle decline that ends the proposal for both, with no reason asked. */
    suspend fun decline(): Outcome<Unit> = stance { phase, flags ->
        if (phase is Phase.Proposed) flags or Stance.STOPPED else null
    }

    /** Pause: both screens show the calm pause state; the person who paused is the one who resumes their pause. */
    suspend fun pause(): Outcome<Unit> = stance { phase, flags ->
        if (phase is Phase.Running || phase is Phase.Paused) flags or Stance.PAUSED else null
    }

    suspend fun resume(): Outcome<Unit> = stance { phase, flags ->
        if (phase is Phase.Paused && phase.byMe) flags and Stance.PAUSED.inv() else null
    }

    /** Stop: final for this activity on both phones. */
    suspend fun stop(): Outcome<Unit> = stance { phase, flags ->
        if (phase !is Phase.Idle && phase !is Phase.Ended) flags or Stance.STOPPED else null
    }

    /** The next card, only while running. */
    suspend fun next(): Outcome<Unit> = core.withTogether { _, seal, content ->
        val session = content.session ?: return@withTogether failure(ErrorCode.PEER_ILLEGAL_TRANSITION)
        val running = SpaceModel.phase(session, content.myStance, content.partnerStance) == Phase.Running
        if (!running || !session.kind.showsCards) {
            return@withTogether failure(ErrorCode.PEER_ILLEGAL_TRANSITION)
        }
        val current = content.position?.takeIf { it.session.contentEquals(session.id) }?.index ?: 0
        val bytes = core.sealValue(seal, IntimacyCollections.ACTIVITY, IntimacyCollections.ITEM_POSITION) {
            IntimacyWire.encodePosition(Position(session.id, (current + 1) % (Position.MAX_INDEX + 1)))
        } ?: return@withTogether failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
        core.engine.change(IntimacyCollections.activity) {
            add(IntimacyCollections.positionItem, IntimacyCollections.ITEM_POSITION)
            setValue(IntimacyCollections.positionItem, bytes)
        }
    }

    /**
     * The paused stance sealed now, so the lock can tell the partner after its keys close, for every activity this
     * person is in and has not paused: running, proposed by them (re-review L4: otherwise the partner could join and
     * see it running while the proposer is gone) or paused only by the partner (otherwise the partner could resume
     * it). Null when there is none. O(1): one seal.
     */
    fun pausedOnLeave(u: Unlocked): ByteArray? {
        val content = u.latest.get() ?: return null
        val session = content.session ?: return null
        val inIt = when (val phase = SpaceModel.phase(session, content.myStance, content.partnerStance)) {
            Phase.Running -> true
            is Phase.Proposed -> phase.byMe
            is Phase.Paused -> !phase.byMe
            Phase.Idle, is Phase.Ended -> false
        }
        if (!inIt) return null
        val mine = content.myStance?.takeIf { it.about(session.tag) } ?: return null
        val seal = u.currentSeal() ?: return null
        return core.sealValue(seal, IntimacyCollections.STANCE, IntimacyCollections.ITEM_STANCE) {
            IntimacyWire.encodeStance(Stance(mine.heat, session.tag, mine.flags or Stance.PAUSED))
        }
    }

    /**
     * Changes this person's stance in the current session by [change] (null: not allowed in this phase). Runs on the
     * consent path only ([SpaceCore.writeStance]): never behind another action, never behind the general timeout.
     */
    private suspend fun stance(change: (Phase, Int) -> Int?): Outcome<Unit> {
        val heat = (core.mode.value as? Mode.Open)?.unlocked?.record?.value?.heat
            ?: return failure(ErrorCode.STORAGE_LOCKED)
        return core.writeStance { content ->
            val session = content.session ?: return@writeStance null
            val tag = session.tag
            val phase = SpaceModel.phase(session, content.myStance, content.partnerStance)
            val current = content.myStance?.takeIf { it.about(tag) }?.flags ?: 0
            change(phase, current)?.let { Stance(heat, tag, it) }
        }
    }
}
