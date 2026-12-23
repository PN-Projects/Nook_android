package nook.core.ratchet

import nook.core.common.error.ErrorCode
import nook.core.common.platform.SecureRandomSource
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.primitive.Ed25519
import nook.core.crypto.primitive.Hkdf
import nook.core.crypto.primitive.XChaCha20Poly1305
import nook.core.protocol.mailbox.MailboxCodec
import nook.core.protocol.mailbox.MailboxFrame
import nook.core.protocol.mailbox.MailboxHeader
import java.io.Closeable
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * Seeds for the UTC days from [floor] on, minus punctured days (ADR-067): a binary tree over the 32-bit day number
 * whose root is a direction's seed. A node covers the days sharing its [Node.depth]-bit prefix; a child is derived
 * from its parent and one bit. Moving the floor forward, or puncturing one day, replaces the covering node with the
 * subtrees beside the path to that day, so the forgotten days can no longer be derived from what is kept (forward
 * secrecy per day). At most [MAX_NODES] nodes; deriving a day costs at most 32 hashes. Anchor-free: both phones
 * derive the same seed for a day whatever day each reseeded on.
 */
internal class DaySeeds private constructor(var floor: Long, val nodes: MutableList<Node>) : Closeable {
    /** Covers the days whose top [depth] bits equal [prefix]. */
    class Node(val depth: Int, val prefix: Long, val key: ByteArray) {
        fun covers(day: Long): Boolean = depth == 0 || day ushr (DAY_BITS - depth) == prefix

        fun lastDay(): Long = if (depth == 0) MailboxCodec.MAX_DAY else ((prefix + 1) shl (DAY_BITS - depth)) - 1

        fun copy(): Node = Node(depth, prefix, key.copyOf())
    }

    fun copy(): DaySeeds = DaySeeds(floor, nodes.mapTo(ArrayList()) { node -> node.copy() })

    /** The seed of [day], or null below the floor, for a punctured day or on a derivation failure. O(32). */
    fun seedOf(day: Long): ByteArray? {
        if (day < floor || day > MailboxCodec.MAX_DAY) return null
        val node = nodes.firstOrNull { node -> node.covers(day) } ?: return null
        var key = node.key.copyOf()
        for (depth in node.depth until DAY_BITS) {
            val next = child(key, bitOf(day, depth))
            key.fill(0)
            key = next ?: return null
        }
        return key
    }

    /** Forgets every day before [day]. O(32 + nodes). False on a failure, and the seeds are then unchanged. */
    fun advanceTo(day: Long): Boolean {
        if (day <= floor) return true
        if (day > MailboxCodec.MAX_DAY) return false
        val index = nodes.indexOfFirst { node -> node.covers(day) }
        // A punctured day has no covering node: only the nodes before it go.
        val replacement = if (index < 0) emptyList() else split(nodes[index], day, keepDay = true) ?: return false
        val kept = nodes.filterIndexed { i, node -> i != index && node.lastDay() >= day }
        if (kept.size + replacement.size > MAX_NODES) return false.also { replacement.forEach(::zero) }
        nodes.filterIndexed { i, node -> i == index || node.lastDay() < day }.forEach(::zero)
        nodes.clear()
        nodes += kept
        nodes += replacement
        floor = day
        return true
    }

    /** Forgets [day] alone (its chain has been started). O(32). False on a failure, and the seeds are unchanged. */
    fun puncture(day: Long): Boolean {
        if (day < floor || day > MailboxCodec.MAX_DAY) return true
        val index = nodes.indexOfFirst { node -> node.covers(day) }
        if (index < 0) return true
        val replacement = split(nodes[index], day, keepDay = false) ?: return false
        if (nodes.size - 1 + replacement.size > MAX_NODES) return false.also { replacement.forEach(::zero) }
        zero(nodes.removeAt(index))
        nodes += replacement
        return true
    }

    override fun close() {
        nodes.forEach(::zero)
        nodes.clear()
    }

    /**
     * The subtrees of [node] beside the path to [day]: later ones always, earlier ones only when puncturing (and only
     * those reaching the floor), plus [day]'s own leaf when [keepDay]. Null on a derivation failure.
     */
    private fun split(node: Node, day: Long, keepDay: Boolean): List<Node>? {
        val out = ArrayList<Node>()
        var key = node.key.copyOf()
        for (depth in node.depth until DAY_BITS) {
            val bit = bitOf(day, depth)
            val sibling = Node(depth + 1, (day ushr (DAY_BITS - 1 - depth)) xor 1L, EMPTY)
            if (bit == 0 || !keepDay && sibling.lastDay() >= floor) {
                val siblingKey = child(key, 1 - bit) ?: return null.also { fail(out, key) }
                out += Node(sibling.depth, sibling.prefix, siblingKey)
            }
            val next = child(key, bit) ?: return null.also { fail(out, key) }
            key.fill(0)
            key = next
        }
        if (keepDay) out += Node(DAY_BITS, day, key) else key.fill(0)
        return out
    }

    private fun fail(nodes: List<Node>, key: ByteArray) {
        nodes.forEach(::zero)
        key.fill(0)
    }

    companion object {
        const val DAY_BITS = 32

        /** The tree minus at most three punctured days in the receiving window (ADR-067): 33 + 3 × 32. */
        const val MAX_NODES = 4 * DAY_BITS + 1

        private val EMPTY = ByteArray(0)

        /**
         * The whole tree under [root] (copied). The floor starts before day 0, so the first [advanceTo] always splits
         * the root, even on day 0: the root of the tree is the direction root, which also derives the direction's
         * topic, tag and signing keys, so it is never kept (security review round 3, L-2).
         */
        fun root(root: ByteArray): DaySeeds = DaySeeds(-1, mutableListOf(Node(0, 0, root.copyOf())))

        fun restore(floor: Long, nodes: List<Node>): DaySeeds = DaySeeds(floor, nodes.toMutableList())

        private fun bitOf(day: Long, depth: Int): Int = ((day ushr (DAY_BITS - 1 - depth)) and 1L).toInt()

        private fun zero(node: Node) = node.key.fill(0)

        private fun child(key: ByteArray, bit: Int): ByteArray? =
            derive(key, DomainLabel.MailboxNextDay.associatedData(byteArrayOf(bit.toByte())))
    }
}

/** One day's chain: the key for message [next] and everything after it. */
internal class DayChain(val day: Long, val chain: ByteArray, var next: Long) {
    fun copy(): DayChain = DayChain(day, chain.copyOf(), next)
}

/** A message key kept for an index that was skipped, until [expiresAt] (epoch milliseconds). */
internal class SkippedKey(val key: ByteArray, val expiresAt: Long)

internal data class SkipIndex(val day: Long, val index: Long)

/**
 * The secrets of one direction of one generation besides its day seeds: the [topicKey] its mailbox topics come from,
 * the [tagKey] its frame tags come from, and [signKey]: the Ed25519 signing seed on the sending side, only its public
 * key on the receiving side, so the receiving tier can check frames but never make them (ADR-067). All derive from
 * the direction's root, so they change with every session.
 */
internal class DirectionKeys(val topicKey: ByteArray, val tagKey: ByteArray, val signKey: ByteArray) {
    fun close() {
        topicKey.fill(0)
        tagKey.fill(0)
        signKey.fill(0)
    }
}

/** The sending direction of one generation. */
internal class SendChain(val generation: Long, var seeds: DaySeeds, var day: DayChain, val keys: DirectionKeys) {
    fun close() {
        seeds.close()
        day.chain.fill(0)
        keys.close()
    }
}

/** The receiving direction of one generation: its day chains (at most two after a commit) and skipped keys. */
internal class ReceiveChain(
    val generation: Long,
    var seeds: DaySeeds,
    val days: MutableList<DayChain>,
    val skipped: LinkedHashMap<SkipIndex, SkippedKey>,
    val keys: DirectionKeys,
) {
    fun close() {
        seeds.close()
        days.forEach { day -> day.chain.fill(0) }
        days.clear()
        skipped.values.forEach { key -> key.key.fill(0) }
        skipped.clear()
        keys.close()
    }
}

/**
 * Mailbox ratchet state (ADR-067): sending chains and receiving chains of the newest two generations, newest first.
 * The mailbox engine keeps the two directions apart, each in its own key tier, so one state usually holds only one
 * direction. Not thread-safe: the engine confines it. [close] zeroes every key.
 */
class MailboxState internal constructor(
    internal val send: MutableList<SendChain>,
    internal val receive: MutableList<ReceiveChain>,
) : Closeable {
    /** True once a session seeded the sending direction. */
    val sending: Boolean get() = send.isNotEmpty()

    /** True once a session seeded the receiving direction. */
    val receiving: Boolean get() = receive.isNotEmpty()

    /** The receiving generations held, newest first: identifiers, not secrets. */
    val receiveGenerations: List<Long> get() = receive.map { chain -> chain.generation }

    override fun close() {
        send.forEach { chain -> chain.close() }
        send.clear()
        receive.forEach { chain -> chain.close() }
        receive.clear()
    }

    override fun toString(): String = "MailboxState(redacted)"

    companion object {
        fun empty(): MailboxState = MailboxState(ArrayList(), ArrayList())
    }
}

/** A sealed frame and the 20 topic bytes of its generation's mailbox topic for the frame's day. */
class SealedFrame(val frame: MailboxFrame, topic: ByteArray) {
    val topic: ByteArray = topic.copyOf()

    override fun toString(): String = "SealedFrame(redacted)"
}

/**
 * The mailbox symmetric ratchet (SECURITY_AND_THREAT_MODEL.md section 12, ADR-067). Per direction and generation:
 * a day's chain starts from that day's seed ([DaySeeds]), which is then punctured; each message index takes a
 * one-time key and moves the chain on. Messages are XChaCha20-Poly1305 under that key with the frame header as
 * associated data. The header names its generation only through a per-day tag.
 *
 * - **Sending** seals under every held sending generation (at most two), so a partner that missed the newest
 *   session's confirmation still receives under the one before.
 * - **Receiving** computes into temporaries and commits only after the frame authenticated, so a forged or replayed
 *   frame never changes the state. Indices skipped by at most [MAX_SKIP] keep their keys (at most [MAX_SKIPPED] a
 *   generation, for [SKIPPED_TTL_MILLIS]); a larger gap, up to [MAX_FAST_FORWARD], is crossed without keeping keys,
 *   and only when the caller's budget allows. An index already used, or skipped and expired, is a replay.
 * - **Windows:** a day is accepted from the floor up to one day ahead of this phone's clock; [expire] moves every
 *   floor to yesterday by the clock and drops expired skipped keys, whether or not frames arrive.
 *
 * Failure never falls back to another key. Per frame: O(generations + MAX_SKIP) hashes, or O(MAX_FAST_FORWARD)
 * within the budget, plus O(32) on a day's first frame; no state copy except a day's first frame (the seeds).
 */
class MailboxRatchet(private val random: SecureRandomSource) {
    /**
     * Seeds the sending direction of a new [generation] from a confirmed session's [seed]: [initiator] is this
     * phone's role in that session. A generation already held is ignored. Keeps the newest two.
     */
    fun seedSend(state: MailboxState, generation: Long, seed: SecretBytes, initiator: Boolean, nowMillis: Long):
        Outcome<Unit> {
        if (state.send.any { chain -> chain.generation == generation }) return Outcome.Unit
        val today = dayOf(nowMillis)
        val (seeds, keys) = direction(seed, sending = true, initiator) ?: return failure(KEY)
        val started = if (seeds.advanceTo(today)) startDay(seeds, today) else null
        if (started == null) {
            seeds.close()
            keys.close()
            return failure(KEY)
        }
        state.send.add(0, SendChain(generation, started.second, started.first, keys))
        while (state.send.size > MAX_GENERATIONS) state.send.removeAt(state.send.lastIndex).close()
        return Outcome.Unit
    }

    /** Seeds the receiving direction of a new [generation], as [seedSend] does for sending. */
    fun seedReceive(state: MailboxState, generation: Long, seed: SecretBytes, initiator: Boolean, nowMillis: Long):
        Outcome<Unit> {
        if (state.receive.any { chain -> chain.generation == generation }) return Outcome.Unit
        val (seeds, keys) = direction(seed, sending = false, initiator) ?: return failure(KEY)
        if (!seeds.advanceTo(maxOf(0, dayOf(nowMillis) - 1))) {
            seeds.close()
            keys.close()
            return failure(KEY)
        }
        state.receive.add(0, ReceiveChain(generation, seeds, ArrayList(), LinkedHashMap(), keys))
        while (state.receive.size > MAX_GENERATIONS) state.receive.removeAt(state.receive.lastIndex).close()
        return Outcome.Unit
    }

    /**
     * Seals one padded message ([MailboxCodec.PLAINTEXT_SIZE] bytes) under every held sending generation, newest
     * first. CRYPTO_RATCHET_NO_SESSION before a seeding.
     */
    fun seal(state: MailboxState, plaintext: ByteArray, nowMillis: Long): Outcome<List<SealedFrame>> {
        require(plaintext.size == MailboxCodec.PLAINTEXT_SIZE) { "Invariant: padded message" }
        if (state.send.isEmpty()) return failure(ErrorCode.CRYPTO_RATCHET_NO_SESSION)
        val today = dayOf(nowMillis)
        val out = ArrayList<SealedFrame>(state.send.size)
        for (send in state.send) {
            when (val sealed = sealOne(send, plaintext, today)) {
                is Outcome.Failure -> return sealed
                is Outcome.Success -> out += sealed.value
            }
        }
        return Outcome.Success(out)
    }

    private fun sealOne(send: SendChain, plaintext: ByteArray, today: Long): Outcome<SealedFrame> {
        // The clock never moves a chain back: after a step back the sender keeps using its later day.
        if (!moveSendDay(send, today)) return failure(KEY)
        val day = send.day
        if (day.next > MailboxCodec.MAX_INDEX) return failure(ErrorCode.CRYPTO_NONCE_EXHAUSTED)
        val tag = tagOf(send.keys, day.day) ?: return failure(KEY)
        val topic = topicOf(send.keys, day.day) ?: return failure(KEY)
        val header = MailboxHeader(tag, day.day, day.next)
        // The chain moves on before sealing, whether or not sealing works: a key is never used twice.
        val key = nextKey(day) ?: return failure(KEY)
        val sealed = SecretBytes.adopt(key).use { secret ->
            XChaCha20Poly1305.seal(secret, plaintext, associatedData(header), random)
        }
        return try {
            when (sealed) {
                is Outcome.Failure -> sealed
                is Outcome.Success -> {
                    val signed = SecretBytes.copyOf(send.keys.signKey).use { seed ->
                        Ed25519.sign(seed, signedData(header, sealed.value))
                    }
                    when (signed) {
                        is Outcome.Failure -> signed
                        is Outcome.Success ->
                            Outcome.Success(SealedFrame(MailboxFrame(header, sealed.value, signed.value), topic))
                    }
                }
            }
        } finally {
            topic.fill(0)
        }
    }

    /** Moves the sending chain to [today] when it is later than the chain's day; false on a derivation failure. */
    private fun moveSendDay(send: SendChain, today: Long): Boolean {
        if (today <= send.day.day) return true
        val seeds = send.seeds.copy()
        val started = if (seeds.advanceTo(today)) startDay(seeds, today) else null
        if (started == null) return false.also { seeds.close() }
        send.seeds.close()
        send.day.chain.fill(0)
        send.seeds = started.second
        send.day = started.first
        return true
    }

    /**
     * Opens [frame] and returns its padded plaintext, committing the receiving state only on success. The frame's
     * tag names the generation. A gap above [MAX_SKIP] is crossed only if [mayFastForward] allows it (the engine's
     * budget for that cost). Typed failures: CRYPTO_RATCHET_NO_SESSION (no generation has that tag),
     * CRYPTO_RATCHET_DUPLICATE (a replay), PROTOCOL_INVALID_FIELD (a day or gap outside the window),
     * CRYPTO_AUTHENTICATION_FAILED.
     */
    fun open(
        state: MailboxState,
        frame: MailboxFrame,
        nowMillis: Long,
        mayFastForward: () -> Boolean = { true },
    ): Outcome<ByteArray> {
        expire(state, nowMillis)
        val header = frame.header
        val chain = state.receive.firstOrNull { chain -> tagMatches(chain.keys, header) }
            ?: return failure(ErrorCode.CRYPTO_RATCHET_NO_SESSION)
        if (header.day < chain.seeds.floor || header.day > dayOf(nowMillis) + 1) {
            return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        }
        // The sender's signature before any key work: only the holder of the sending state can make a frame.
        if (Ed25519.verify(chain.keys.signKey, signedData(header, frame.sealed), frame.signature) is Outcome.Failure) {
            return failure(ErrorCode.CRYPTO_AUTHENTICATION_FAILED)
        }
        val index = SkipIndex(header.day, header.index)
        val skipped = chain.skipped[index]
        if (skipped != null) {
            val opened = SecretBytes.copyOf(skipped.key).use { aeadOpen(it, frame) }
            if (opened is Outcome.Success) {
                chain.skipped.remove(index)?.key?.fill(0)
                moveFloor(chain, header.day - 1)
                closeOlder(state, chain)
            }
            return opened
        }
        val trial = when (val found = trialFor(chain, header, mayFastForward)) {
            is Outcome.Failure -> return found
            is Outcome.Success -> found.value
        }
        val opened = SecretBytes.adopt(trial.key).use { aeadOpen(it, frame) }
        if (opened is Outcome.Success) commit(chain, trial, nowMillis) else trial.discard()
        if (opened is Outcome.Success) closeOlder(state, chain)
        return opened
    }

    /**
     * A frame authenticated under the newest receiving generation: the sender holds it and seals every message under
     * it from now on, so an older generation can only carry copies of messages already read here, or messages sent
     * before the session that seeded the newest one (stale). It is closed, so stolen state cannot read the copy of an
     * opened message that a broker withheld (security review round 3, M-A).
     */
    private fun closeOlder(state: MailboxState, chain: ReceiveChain) {
        if (state.receive.firstOrNull() !== chain) return
        while (state.receive.size > 1) state.receive.removeAt(state.receive.lastIndex).close()
    }

    /**
     * Moves every receiving floor to yesterday by this phone's clock and drops expired skipped keys, so old days stop
     * being readable even when no frame arrives (forward secrecy by time). True when anything changed.
     */
    fun expire(state: MailboxState, nowMillis: Long): Boolean {
        val yesterday = maxOf(0, dayOf(nowMillis) - 1)
        var changed = false
        for (chain in state.receive) {
            changed = moveFloor(chain, yesterday) or changed
            changed = chain.skipped.entries.removeIf { (_, key) ->
                (key.expiresAt <= nowMillis).also { expired -> if (expired) key.key.fill(0) }
            } or changed
        }
        return changed
    }

    /**
     * The 20 topic bytes of every receiving generation's mailbox topic on [day], newest generation first; a
     * derivation failure skips that generation.
     */
    fun receiveTopics(state: MailboxState, day: Long): List<ByteArray> =
        state.receive.mapNotNull { chain -> topicOf(chain.keys, day) }

    /**
     * The topics [seal] would publish on now, one per held sending generation (the later of the chain's day and
     * today), without changing anything: lets a sender start connecting while it seals.
     */
    fun sendTopics(state: MailboxState, nowMillis: Long): List<ByteArray> {
        val today = dayOf(nowMillis)
        return state.send.mapNotNull { chain -> topicOf(chain.keys, maxOf(chain.day.day, today)) }
    }

    /** Everything one frame would change, held apart until it authenticates. */
    private class Trial(
        val day: DayChain,
        val existing: DayChain?,
        val seeds: DaySeeds?,
        val skipped: List<Pair<SkipIndex, ByteArray>>,
        val key: ByteArray,
    ) {
        /** Zeroes everything the trial derived; [day] is always the trial's own (a copy or a new chain). */
        fun discard() {
            day.chain.fill(0)
            seeds?.close()
            skipped.forEach { (_, key) -> key.fill(0) }
        }
    }

    private fun trialFor(chain: ReceiveChain, header: MailboxHeader, mayFastForward: () -> Boolean): Outcome<Trial> {
        val existing = chain.days.firstOrNull { day -> day.day == header.day }
        if (existing != null && header.index < existing.next) return failure(ErrorCode.CRYPTO_RATCHET_DUPLICATE)
        val gap = header.index - (existing?.next ?: 0)
        if (gap > MAX_FAST_FORWARD || gap > MAX_SKIP && !mayFastForward()) {
            return failure(ErrorCode.PROTOCOL_INVALID_FIELD)
        }
        // A day's first frame starts its chain from the seed and punctures the seed, on a copy until committed.
        val seeds = if (existing == null) chain.seeds.copy() else null
        val day = existing?.copy() ?: seeds?.let { startDay(it, header.day)?.first }
        if (day == null) return failure(KEY).also { seeds?.close() }
        val skipped = ArrayList<Pair<SkipIndex, ByteArray>>()
        val key = advance(day, header.index, skipped)
        if (key == null) {
            Trial(day, null, seeds, skipped, ByteArray(0)).discard()
            return failure(KEY)
        }
        // From here the trial's own copy of an existing chain is what moves; the original changes only on commit.
        return Outcome.Success(Trial(day, existing, seeds, skipped, key))
    }

    /** Moves [day] to just past [index]; keeps the keys of the last [MAX_SKIP] indices crossed. The key of [index]. */
    private fun advance(day: DayChain, index: Long, skipped: MutableList<Pair<SkipIndex, ByteArray>>): ByteArray? {
        while (day.next < index) {
            if (index - day.next > MAX_SKIP) {
                if (!step(day)) return null
            } else {
                val position = SkipIndex(day.day, day.next)
                skipped += position to (nextKey(day) ?: return null)
            }
        }
        return nextKey(day)
    }

    private fun commit(chain: ReceiveChain, trial: Trial, nowMillis: Long) {
        val existing = trial.existing
        if (existing != null) {
            trial.day.chain.copyInto(existing.chain)
            trial.day.chain.fill(0)
            existing.next = trial.day.next
        } else {
            chain.days += trial.day
            chain.seeds.close()
            chain.seeds = checkNotNull(trial.seeds)
        }
        val expiresAt = nowMillis + SKIPPED_TTL_MILLIS
        trial.skipped.forEach { (index, key) -> chain.skipped[index] = SkippedKey(key, expiresAt) }
        while (chain.skipped.size > MAX_SKIPPED) chain.skipped.remove(chain.skipped.keys.first())?.key?.fill(0)
        // A frame for a day shows the sender reached it: anything before the day before can go.
        moveFloor(chain, trial.day.day - 1)
        // The window allows at most three days; enforced here too, so a slip never makes the stored state corrupt.
        while (chain.days.size > MAX_DAY_CHAINS) {
            chain.days.minBy { day -> day.day }.also { oldest -> oldest.chain.fill(0) }.let(chain.days::remove)
        }
    }

    /** Moves [chain]'s floor to [day] when later: older day chains and skipped keys go. True when it moved. */
    private fun moveFloor(chain: ReceiveChain, day: Long): Boolean {
        if (day <= chain.seeds.floor) return false
        // On a derivation failure no seed is kept at all: old days must never stay derivable (fail closed).
        if (!chain.seeds.advanceTo(day)) chain.seeds.close()
        chain.days.filter { old -> old.day < day }.forEach { old -> old.chain.fill(0) }
        chain.days.removeAll { old -> old.day < day }
        chain.skipped.entries.removeIf { (index, key) -> (index.day < day).also { old -> if (old) key.key.fill(0) } }
        return true
    }

    private fun aeadOpen(key: SecretBytes, frame: MailboxFrame): Outcome<ByteArray> =
        XChaCha20Poly1305.open(key, frame.sealed, associatedData(frame.header))

    /** The key of [day]'s next index, moving the chain past it; null (nothing kept) on a derivation failure. */
    private fun nextKey(day: DayChain): ByteArray? {
        val key = derive(day.chain, MESSAGE_KEY) ?: return null
        if (step(day)) return key
        key.fill(0)
        return null
    }

    private fun step(day: DayChain): Boolean {
        val next = derive(day.chain, NEXT_CHAIN) ?: return false
        next.copyInto(day.chain)
        next.fill(0)
        day.next++
        return true
    }

    private fun associatedData(header: MailboxHeader): ByteArray = DomainLabel.MailboxFrame.associatedData(
        header.encode(),
    )

    companion object {
        /** Skipped indices whose keys are kept, from the frame back. */
        const val MAX_SKIP = 64L

        /** The largest gap crossed at all (without keeping keys beyond [MAX_SKIP]); bounds a frame's cost. */
        const val MAX_FAST_FORWARD = 1024L

        /** Skipped keys kept per generation. */
        const val MAX_SKIPPED = 256

        /** Longer than the freshness window plus margin: a reordered frame still opens, a late one is refused. */
        const val SKIPPED_TTL_MILLIS = 5L * 60 * 1000

        /** Generations kept per direction: the newest session's and the one before. */
        const val MAX_GENERATIONS = 2

        /** Bytes of a mailbox topic derivation, the size core:signaling turns into a topic. */
        const val TOPIC_BYTES = 20

        /** Day chains a receiving generation holds: yesterday, today and tomorrow at most. */
        const val MAX_DAY_CHAINS = 3

        private const val MILLIS_PER_DAY = 24L * 60 * 60 * 1000
        private val KEY = ErrorCode.CRYPTO_KEY_UNAVAILABLE
        private val MESSAGE_KEY = DomainLabel.MailboxMessageKey.associatedData()
        private val NEXT_CHAIN = DomainLabel.MailboxNextChain.associatedData()

        fun dayOf(nowMillis: Long): Long = Math.floorDiv(nowMillis, MILLIS_PER_DAY).coerceIn(0, MailboxCodec.MAX_DAY)

        /**
         * One direction of [seed]: its day seeds and its topic and tag keys. Sending is this phone's role's
         * direction; receiving is the partner's. Null on a failure.
         */
        private fun direction(seed: SecretBytes, sending: Boolean, initiator: Boolean): Pair<DaySeeds, DirectionKeys>? {
            val label = if (sending == initiator) {
                DomainLabel.MailboxDirectionInitiator
            } else {
                DomainLabel.MailboxDirectionResponder
            }
            val root = seed.readIfOpen { bytes -> derive(bytes, label.associatedData()) } ?: return null
            try {
                val topicKey = derive(root, DomainLabel.MailboxTopicKey.associatedData()) ?: return null
                val tagKey = derive(root, DomainLabel.MailboxTagKey.associatedData())
                val signSeed = derive(root, DomainLabel.MailboxSignKey.associatedData())
                // The receiver keeps only the partner's public key: its tier can verify frames, never sign them.
                val signKey = if (sending || signSeed == null) {
                    signSeed
                } else {
                    publicKeyOf(signSeed).also { signSeed.fill(0) }
                }
                if (tagKey == null || signKey == null) {
                    listOfNotNull(topicKey, tagKey, signSeed).forEach { key -> key.fill(0) }
                    return null
                }
                return DaySeeds.root(root) to DirectionKeys(topicKey, tagKey, signKey)
            } finally {
                root.fill(0)
            }
        }

        private fun publicKeyOf(seed: ByteArray): ByteArray? = SecretBytes.copyOf(seed).use { secret ->
            (Ed25519.publicKeyFromSeed(secret) as? Outcome.Success)?.value
        }

        /** What a frame's signature covers: the label, the header and the sealed message. */
        private fun signedData(header: MailboxHeader, sealed: ByteArray): ByteArray =
            DomainLabel.MailboxSignature.associatedData(header.encode() + sealed)

        /** Starts [day]'s chain from [seeds] and punctures the day there. Null on a failure ([seeds] unchanged). */
        private fun startDay(seeds: DaySeeds, day: Long): Pair<DayChain, DaySeeds>? {
            val seed = seeds.seedOf(day) ?: return null
            val chain = derive(seed, DomainLabel.MailboxChain.associatedData()).also { seed.fill(0) } ?: return null
            if (!seeds.puncture(day)) return null.also { chain.fill(0) }
            return DayChain(day, chain, 0) to seeds
        }

        /** The day as a big-endian u32, as on the wire. */
        private fun dayBytes(day: Long): ByteArray = ByteBuffer.allocate(Int.SIZE_BYTES).putInt(day.toInt()).array()

        internal fun tagOf(keys: DirectionKeys, day: Long): ByteArray? =
            derive(keys.tagKey, DomainLabel.MailboxTag.associatedData(dayBytes(day)))?.let { full ->
                full.copyOf(MailboxCodec.TAG_SIZE).also { full.fill(0) }
            }

        internal fun topicOf(keys: DirectionKeys, day: Long): ByteArray? =
            derive(keys.topicKey, DomainLabel.TopicMailbox.associatedData(dayBytes(day)))?.let { full ->
                full.copyOf(TOPIC_BYTES).also { full.fill(0) }
            }

        private fun tagMatches(keys: DirectionKeys, header: MailboxHeader): Boolean =
            tagOf(keys, header.day)?.let { tag -> MessageDigest.isEqual(tag, header.tag) } == true
    }
}

/** HKDF-SHA-256 (empty salt) of [key] with [info], 32 bytes; null on failure. */
internal fun derive(key: ByteArray, info: ByteArray): ByteArray? = SecretBytes.copyOf(key).use { ikm ->
    when (val out = Hkdf.sha256(ikm, ByteArray(0), info, KEY_SIZE)) {
        is Outcome.Failure -> null
        is Outcome.Success -> out.value.use { secret -> secret.read { it.copyOf() } }
    }
}

private const val KEY_SIZE = 32
