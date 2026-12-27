package nook.feature.intimacy

import nook.core.common.platform.SecureRandomSource
import nook.core.crypto.ConstantTime
import nook.feature.intimacy.crypto.MutualMatch
import nook.feature.intimacy.store.Answer
import nook.feature.intimacy.store.BoundaryRun
import nook.feature.intimacy.store.LocalRecord
import nook.feature.intimacy.store.PartnerPin
import nook.feature.intimacy.wire.BoundaryReply
import nook.feature.intimacy.wire.BoundaryShare

/**
 * The boundaries exchange as pure steps (ADR-109 item 6). Nothing is ever written before the person shares their map
 * ([start]); after that this phone answers the partner's current run automatically, and pins it at first sight:
 * - a partner value with the pinned run identifier but other round-1 bytes, or a second, different reply to this
 *   phone's current run, marks the pin void (tampering detected) and this phone stops answering that run;
 * - a new run identifier from the partner (they edited and shared again) replaces the pin;
 * - a partner run with any round-1 value off the curve ([MutualMatch.onCurve]) is pinned void at first sight.
 *
 * Cost: O(n) X25519 operations for n = [MutualMatch.MAX_TOPICS] topics per new run or new partner run; O(n) hashing
 * otherwise.
 */
internal object BoundaryLedger {
    /** A new record and, when the register must change, the value to publish. */
    class Step(val record: LocalRecord, val publish: BoundaryShare?) {
        override fun toString(): String = "Step(redacted)"
    }

    /** Starts a new run over [answers]: a fresh run identifier and scalar, and round 1 for every topic. */
    fun start(record: LocalRecord, answers: List<Answer>, topics: IntArray, random: SecureRandomSource): Step {
        val scalar = random.nextBytes(LocalRecord.KEY_SIZE)
        val runId = random.nextBytes(LocalRecord.ID_SIZE)
        val inSet = BooleanArray(topics.size) { answers[it].inSet }
        val round1 = SpaceModel.secret(scalar).use { MutualMatch.round1(it, topics, inSet, random) }
        val run = BoundaryRun(runId, scalar, round1)
        val next = record.copy(answers = answers, run = run)
        return Step(next, BoundaryShare(runId, round1, replyFor(next, null, random)))
    }

    /**
     * One step after the partner's register or this phone's own changed. Null when nothing changes: no record update
     * and no write.
     */
    fun step(record: LocalRecord, mine: BoundaryShare?, partner: BoundaryShare?, random: SecureRandomSource): Step? {
        val run = record.run ?: return null
        val pin = if (partner == null) record.pin else repin(record.pin, partner, run)
        val next = if (pin === record.pin) record else record.copy(pin = pin)
        val current = mine?.takeIf { it.runId.contentEquals(run.runId) }
        val reply = when {
            partner == null || pin == null || pin.void -> null
            current?.reply?.forRun?.contentEquals(partner.runId) == true -> current.reply
            else -> replyFor(next, partner, random)
        }
        val wanted = BoundaryShare(run.runId, run.round1, reply)
        val publish = if (current != null && same(current, wanted)) null else wanted
        return if (publish == null && next === record) null else Step(next, publish)
    }

    private fun repin(pin: PartnerPin?, partner: BoundaryShare, run: BoundaryRun): PartnerPin {
        val round1Hash = SpaceModel.hashValues(partner.round1)
        if (pin == null || !pin.runId.contentEquals(partner.runId)) {
            // A round-1 value off the curve (on the twist, or not canonical) is never answered: the run is void, fail
            // closed. An honest phone only ever sends points of the curve's prime-order subgroup.
            if (!MutualMatch.allOnCurve(partner.round1)) return PartnerPin(partner.runId, round1Hash, null, null, true)
            return withReply(PartnerPin(partner.runId, round1Hash, null, null, false), partner, run)
        }
        if (pin.void) return pin
        if (!ConstantTime.equals(pin.round1Hash, round1Hash)) {
            return PartnerPin(pin.runId, pin.round1Hash, null, null, true)
        }
        return withReply(pin, partner, run)
    }

    /** Pins the partner's reply to this phone's current run; a different second reply voids the pin. */
    private fun withReply(pin: PartnerPin, partner: BoundaryShare, run: BoundaryRun): PartnerPin {
        val reply = partner.reply?.takeIf { it.forRun.contentEquals(run.runId) } ?: return pin
        val hash = SpaceModel.hashValues(reply.values)
        val known = pin.replyFor?.takeIf { it.contentEquals(run.runId) }
        return when {
            known == null -> PartnerPin(pin.runId, pin.round1Hash, run.runId, hash, false)
            ConstantTime.equals(checkNotNull(pin.replyHash), hash) -> pin
            else -> PartnerPin(pin.runId, pin.round1Hash, pin.replyFor, pin.replyHash, true)
        }
    }

    private fun replyFor(record: LocalRecord, partner: BoundaryShare?, random: SecureRandomSource): BoundaryReply? {
        val run = record.run ?: return null
        if (partner == null) return null
        val values = SpaceModel.secret(run.scalar).use { MutualMatch.round2(it, partner.round1, random) }
        return BoundaryReply(partner.runId, values)
    }

    private fun same(a: BoundaryShare, b: BoundaryShare): Boolean {
        if (!a.runId.contentEquals(b.runId) || !sameValues(a.round1, b.round1)) return false
        val x = a.reply
        val y = b.reply
        if (x == null || y == null) return x == null && y == null
        return x.forRun.contentEquals(y.forRun) && sameValues(x.values, y.values)
    }

    private fun sameValues(a: List<ByteArray>, b: List<ByteArray>): Boolean =
        a.size == b.size && a.indices.all { a[it].contentEquals(b[it]) }
}
