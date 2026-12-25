package nook.core.games

import nook.core.crypto.DomainLabel
import nook.core.crypto.primitive.Sha256

/**
 * One entry of a game's move log as stored (ADR-099): [key] is the move's unique identifier (its shared item
 * identifier, 16 bytes), [slot] the author's slot, [basis] how many accepted moves the author had seen, [parent] the
 * state hash the author saw at that point, and the module [payload].
 */
class LoggedMove(key: ByteArray, val slot: Int, val basis: Int, parent: ByteArray, payload: ByteArray) {
    private val keyBytes = key.copyOf()
    private val parentBytes = parent.copyOf()
    private val payloadBytes = payload.copyOf()

    val key: ByteArray get() = keyBytes.copyOf()
    val parent: ByteArray get() = parentBytes.copyOf()
    val payload: ByteArray get() = payloadBytes.copyOf()

    internal fun keyEquals(other: LoggedMove): Boolean = keyBytes.contentEquals(other.keyBytes)

    internal fun parentMatches(hash: ByteArray): Boolean = parentBytes.contentEquals(hash)

    internal fun rawPayload(): ByteArray = payloadBytes

    internal fun compareTo(other: LoggedMove): Int {
        if (basis != other.basis) return basis.compareTo(other.basis)
        val byKey = compareUnsigned(keyBytes, other.keyBytes)
        if (byKey != 0) return byKey
        // Two entries under one key (never from the shared engine, which keeps one value per item): a total order on
        // the rest keeps replay deterministic whatever order they came in.
        if (slot != other.slot) return slot.compareTo(other.slot)
        val byParent = compareUnsigned(parentBytes, other.parentBytes)
        return if (byParent != 0) byParent else compareUnsigned(payloadBytes, other.payloadBytes)
    }

    override fun toString(): String = "LoggedMove($slot, $basis, redacted)"
}

/** A move replay did not apply, and why. */
class Rejection(key: ByteArray, val slot: Int, val error: MoveError) {
    private val keyBytes = key.copyOf()

    val key: ByteArray get() = keyBytes.copyOf()

    override fun toString(): String = "Rejection($slot, $error)"
}

/**
 * The result of replaying a log: the [state], its [hash], the keys of the accepted moves in order, and the refused
 * ones. [waiting] counts moves that refer to moves this phone has not received yet ([MoveError.FromFuture]); they are
 * applied by a later replay once the missing moves arrive, which is how a phone that missed a move catches up.
 */
class Replayed(
    val state: GameState,
    hash: ByteArray,
    val accepted: List<ByteArray>,
    val rejected: List<Rejection>,
) {
    private val hashBytes = hash.copyOf()

    val hash: ByteArray get() = hashBytes.copyOf()

    /** Accepted moves so far: the basis of the next move this phone writes. */
    val count: Int get() = accepted.size

    val waiting: Int get() = rejected.count { it.error == MoveError.FromFuture }

    /** True when some move was refused for a reason other than waiting: shown as "something did not add up". */
    val troubled: Boolean get() = rejected.any { it.error != MoveError.FromFuture }

    override fun toString(): String = "Replayed($count, ${rejected.size})"
}

/**
 * Deterministic replay of a game's move log (FUN_ACTIVITIES.md section 1, FR-FUN-1, ADR-099). Both phones hold the
 * same set of moves once the shared engine has synced, in whatever order and with whatever duplicates they arrived,
 * and replay sorts them canonically: by basis, then by key (unsigned bytes), duplicates of a key dropped. Each move is
 * then checked in order:
 * 1. its basis may not exceed the accepted count ([MoveError.FromFuture]: it waits for moves not yet here);
 * 2. its parent must equal the state hash after `basis` accepted moves ([MoveError.Diverged]), so a move made on a
 *    different history, or one whose earlier moves were changed, is refused by both phones alike;
 * 3. the accepted count must be below the module's bound ([MoveError.TooMany]);
 * 4. the module's reducer decides.
 *
 * The state hash is `SHA-256(u32 len(L) || L || kind || game || canonical state)` with L = `nook/v1/game/state`.
 * Because every move names the hash it saw, two phones whose states differed would refuse each other's next move and
 * the game shows that something did not add up; once the missing move arrives, replay from the start repairs it.
 *
 * Cost: O(m log m) to sort m ≤ [MAX_LOG] entries plus, per entry, one reducer step and at most one SHA-256 over the
 * canonical state (small and bounded by each module). Space O(m).
 */
object GameReplay {
    /** Log entries considered at most per game (after sorting): more is refused deterministically. */
    const val MAX_LOG = 128

    /** Bytes of a state hash. */
    const val HASH_SIZE = Sha256.SIZE

    /** The hash of [state] in the game [setup] of [module]. */
    fun hash(module: GameModule, setup: GameSetup, state: GameState): ByteArray {
        val context = ByteArray(1 + GameSetup.GAME_SIZE)
        context[0] = module.kind.toByte()
        setup.game.copyInto(context, 1)
        return Sha256.digest(DomainLabel.GameState.associatedData(context), state.canonical())
    }

    /** The first state and its hash, or null when the setup is invalid for [module]. */
    fun start(module: GameModule, setup: GameSetup): Replayed? {
        if (!setup.wellFormed) return null
        val state = module.initial(setup) ?: return null
        return Replayed(state, hash(module, setup, state), emptyList(), emptyList())
    }

    /** Replays [log] from the start; null when the setup is invalid. Total for any log. */
    fun replay(module: GameModule, setup: GameSetup, log: Collection<LoggedMove>): Replayed? {
        val start = start(module, setup) ?: return null
        val ordered = canonicalOrder(log)
        var state = start.state
        val hashes = ArrayList<ByteArray>(ordered.size + 1).apply { add(start.hash) }
        val accepted = ArrayList<ByteArray>()
        val rejected = ArrayList<Rejection>()
        for (entry in ordered) {
            val error = precheck(module, entry, accepted.size, hashes)
            if (error != null) {
                rejected += Rejection(entry.key, entry.slot, error)
                continue
            }
            val step = module.reduce(state, GameMove(entry.slot, entry.basis, accepted.size, entry.rawPayload()))
            when (step) {
                is Step.Rejected -> rejected += Rejection(entry.key, entry.slot, step.error)
                is Step.Applied -> {
                    state = step.state
                    accepted += entry.key
                    hashes += hash(module, setup, state)
                }
            }
        }
        return Replayed(state, hashes.last(), accepted, rejected)
    }

    /** Sorted by (basis, key, rest), one entry per key, at most [MAX_LOG]. O(m log m). */
    fun canonicalOrder(log: Collection<LoggedMove>): List<LoggedMove> {
        val sorted = log.sortedWith { a, b -> a.compareTo(b) }
        val unique = ArrayList<LoggedMove>(minOf(sorted.size, MAX_LOG))
        val seen = HashSet<String>()
        for (entry in sorted) {
            if (unique.size == MAX_LOG) break
            if (seen.add(entry.key.toHexKey())) unique += entry
        }
        return unique
    }

    private fun precheck(
        module: GameModule,
        entry: LoggedMove,
        count: Int,
        hashes: List<ByteArray>,
    ): MoveError? = when {
        entry.slot !in GameSetup.SLOTS || entry.basis < 0 || entry.rawPayload().size > module.maxPayload ->
            MoveError.Malformed
        entry.basis > count -> MoveError.FromFuture
        !entry.parentMatches(hashes[entry.basis]) -> MoveError.Diverged
        count >= module.maxMoves -> MoveError.TooMany
        else -> null
    }

    private fun ByteArray.toHexKey(): String = joinToString("") { "%02x".format(it) }
}

/** Unsigned lexicographic order of two byte arrays (shorter first on a common prefix). O(min length). */
internal fun compareUnsigned(a: ByteArray, b: ByteArray): Int {
    for (i in 0 until minOf(a.size, b.size)) {
        val diff = (a[i].toInt() and UNSIGNED) - (b[i].toInt() and UNSIGNED)
        if (diff != 0) return diff
    }
    return a.size - b.size
}

private const val UNSIGNED = 0xFF
