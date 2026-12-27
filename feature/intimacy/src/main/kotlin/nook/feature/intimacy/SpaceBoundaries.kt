package nook.feature.intimacy

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import nook.core.common.error.ErrorCode
import nook.core.common.log.LogEvent
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.common.result.getOrNull
import nook.feature.intimacy.crypto.PairSeal
import nook.feature.intimacy.store.Answer
import nook.feature.intimacy.store.LocalRecord
import nook.feature.intimacy.wire.BoundaryShare
import nook.feature.intimacy.wire.IntimacyWire

/**
 * The boundaries map (INTIMACY_MODE.md section 3.3, ADR-109 item 6). Answers stay on this phone; [share] publishes a
 * run of the mutual match ([nook.feature.intimacy.crypto.MutualMatch]), and [run] answers the partner's run whenever
 * both phones share the space and this one is open. Nothing about a single answer is ever written.
 */
internal class SpaceBoundaries(private val core: SpaceCore) {
    /**
     * Records an answer on this phone only; nothing is sent until [share]. Once a map was shared, an edit that changes
     * whether a topic counts (Yes or Maybe versus not) withdraws this phone's shared map, together or not (re-review
     * L2): re-sharing at once would let the partner watch mutual matches appear and vanish as answers are tried. The
     * old mutual set stops showing on both phones and the page offers "Share my map" again; the person shares the
     * edited map by tapping it. An edit that does not change what counts sends nothing.
     */
    suspend fun setAnswer(index: Int, answer: Answer): Outcome<Unit> = core.withOpen { u ->
        if (index !in 0 until LocalRecord.TOPICS) return@withOpen failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        val record = u.record.value
        val answers = record.answers.toMutableList().also { it[index] = answer }
        val run = record.run
        if (run == null || record.answers[index].inSet == answer.inSet) {
            return@withOpen core.save(u, record.copy(answers = answers))
        }
        val saved = core.save(u, record.copy(answers = answers, run = null))
        if (saved is Outcome.Failure) return@withOpen saved
        run.scalar.fill(0)
        core.shares.publish(null)
    }

    /** Shares the map as a new run; the partner's phone answers it automatically. */
    suspend fun share(): Outcome<Unit> = core.withTogether { u, seal, _ ->
        val record = u.record.value
        apply(u, seal, record, BoundaryLedger.start(record, record.answers, Topics.ids, core.random))
    }

    /** Answers the partner's runs as they arrive, while open and together. Runs for the life of the space. */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun run() {
        core.mode.flatMapLatest { m ->
            val u = (m as? Mode.Open)?.unlocked ?: return@flatMapLatest emptyFlow()
            combine(core.keys.view, core.shares.view, u.record) { k, _, _ -> u to k }
        }.collect { (u, k) ->
            val partner = k.partner?.let(IntimacyWire::decodeKey) ?: return@collect
            if (!core.mineIs(k, u.publicKey) || u.record.value.run == null) return@collect
            core.outcome(FAILED, step(u, partner))
        }
    }

    /**
     * Keeps a withdrawn map withdrawn (re-review): while open, a record with no run and a map of this phone still in
     * the shared tables (a withdrawal whose write failed) is withdrawn again, through [SpaceCore.action], with the
     * stance path's back-off ([SpaceCore.FLUSH_TRIES] tries, about two minutes). The next unlock, or the condition
     * clearing and arising again, starts it again. Runs for the life of the space.
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun keepWithdrawn() {
        core.mode.flatMapLatest { m ->
            val u = (m as? Mode.Open)?.unlocked ?: return@flatMapLatest flowOf(null)
            combine(core.shares.view, u.record) { view, record ->
                if (record.run == null && view.mine != null) u else null
            }
        }.distinctUntilChanged().collectLatest { u -> if (u != null) core.outcome(FAILED, withdraw(u)) }
    }

    private suspend fun withdraw(u: Unlocked): Outcome<Unit> {
        var wait = SpaceCore.FLUSH_FIRST_MILLIS
        var last: Outcome<Unit> = Outcome.Unit
        repeat(SpaceCore.FLUSH_TRIES) {
            last = core.action {
                if (u.closed || u.record.value.run != null) Outcome.Unit else core.shares.publish(null)
            }
            if (last is Outcome.Success) return last
            delay(wait)
            wait = minOf(wait * 2, SpaceCore.FLUSH_MAX_MILLIS)
        }
        return last
    }

    private suspend fun step(u: Unlocked, partner: ByteArray): Outcome<Unit> = core.action {
        if (u.closed) return@action Outcome.Unit
        val seal = u.sealFor(partner) ?: return@action failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
        val view = core.shares.view.first()
        val mine = view.mine?.let { open(seal, it, byPartner = false) }
        val theirs = view.partner?.let { open(seal, it, byPartner = true) }
        val record = u.record.value
        val next = BoundaryLedger.step(record, mine, theirs, core.random) ?: return@action Outcome.Unit
        apply(u, seal, record, next)
    }

    private fun open(seal: PairSeal, bytes: ByteArray, byPartner: Boolean): BoundaryShare? = seal
        .open(IntimacyCollections.BOUNDARIES, IntimacyCollections.ITEM_BOUNDARIES, bytes, byPartner)
        .getOrNull()
        ?.let(IntimacyWire::decodeBoundaries)

    private suspend fun apply(
        u: Unlocked,
        seal: PairSeal,
        before: LocalRecord,
        step: BoundaryLedger.Step,
    ): Outcome<Unit> {
        if (step.record !== before) {
            val saved = core.save(u, step.record)
            if (saved is Outcome.Failure) return saved
            // The old run's scalar is no longer needed once the new record is stored.
            if (before.run !== step.record.run) before.run?.scalar?.fill(0)
        }
        val share = step.publish ?: return Outcome.Unit
        val bytes = core.sealValue(seal, IntimacyCollections.BOUNDARIES, IntimacyCollections.ITEM_BOUNDARIES) {
            IntimacyWire.encodeBoundaries(share)
        } ?: return failure(ErrorCode.CRYPTO_KEY_UNAVAILABLE)
        if (u.closed) return failure(ErrorCode.STORAGE_LOCKED)
        return core.shares.publish(bytes)
    }

    private companion object {
        val FAILED = LogEvent.of("intimacy.boundariesFailed")
    }
}
