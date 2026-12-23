package nook.core.shared

import kotlinx.coroutines.test.runTest
import nook.core.protocol.chat.MessageId
import nook.core.protocol.shared.OpKind
import nook.core.protocol.shared.PositionKeys
import nook.core.storage.db.SharedAuthor
import nook.core.storage.db.SharedOpEntity
import nook.core.testing.MemorySharedStore
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

/**
 * The conflict rules alone (PROTOCOL.md section 12.1): for any causal history of two authors, applying its operations
 * in any interleaving, with repeats, gives one state (order independence and idempotency), and that state does not
 * depend on how much compaction ran on the way.
 */
class MaterializerTest {
    private val collection = collection(TestTypes.LIST).text

    /** A valid history: each author's operations in counter order, with causal contexts and Lamport clocks. */
    private fun history(random: Random): List<SharedOpEntity> {
        val ops = arrayOf(mutableListOf<SharedOpEntity>(), mutableListOf())
        val seen = intArrayOf(0, 0)
        val clocks = longArrayOf(0, 0)
        val items = List(ITEMS) { index ->
            checkNotNull(MessageId.fromBytes(ByteArray(MessageId.SIZE) { if (it == 0) index.toByte() else 0 })).text
        }
        repeat(random.nextInt(LENGTH)) {
            val author = random.nextInt(2)
            val other = 1 - author
            // Sometimes the author first receives more of the other's operations.
            if (random.nextBoolean()) seen[author] = random.nextInt(seen[author], ops[other].size + 1)
            val received = ops[other].take(seen[author]).maxOfOrNull { it.clock } ?: 0
            val clock = maxOf(clocks[author], received) + 1
            clocks[author] = clock
            val kind = OpKind.entries[random.nextInt(OpKind.entries.size)]
            ops[author] += SharedOpEntity(
                collection = collection, author = author, counter = ops[author].size + 1L,
                seen = seen[author].toLong(), clock = clock, kind = kind.id, item = items[random.nextInt(ITEMS)],
                itemType = if (kind == OpKind.Add) TestTypes.ENTRY else 0,
                value = if (kind == OpKind.SetValue) byteArrayOf(random.nextInt(VALUES).toByte()) else null,
                position = if (kind == OpKind.SetPosition) PositionKeys.first { random.nextInt(it) } else null,
            )
        }
        return ops[0] + ops[1]
    }

    /**
     * Applies [ops] in the order given, as phone 0 would (author 0 is "mine"). A repeat is recognised by its counter,
     * as the engine does (counter at or below what was applied), even after compaction deleted the stored row.
     */
    private suspend fun apply(ops: List<SharedOpEntity>, acked: Long): List<String> {
        val store = MemorySharedStore()
        val applied = HashSet<Pair<Int, Long>>()
        store.transaction { tx ->
            val state = CollectionState.empty(collection, TestTypes.LIST, SharedAuthor.MINE).also { it.acked = acked }
            val materializer = Materializer(tx, rank = 0)
            for (op in ops) {
                val stored =
                    SharedOpEntity(
                        op.collection, if (op.author == 0) SharedAuthor.MINE else SharedAuthor.PARTNER,
                        op.counter, op.seen, op.clock, op.kind, op.item, op.itemType, op.value, op.position
                    )
                if (!applied.add(op.author to op.counter)) continue
                check(tx.insertOp(stored))
                state.opCount++
                materializer.apply(state, stored)
            }
        }
        return store.allItems(collection).filter { !it.deleted }.map {
            "${it.item}/${it.type}/${it.value?.toList()}/${it.position}"
        }.sorted()
    }

    /**
     * A random causal interleaving: each author's operations in counter order, and an operation only after the other
     * author's operations it had seen. That is the order every phone applies in (its own when written, the partner's
     * in counter order); with repeats, as a re-sent batch brings.
     */
    private fun interleave(ops: List<SharedOpEntity>, random: Random): List<SharedOpEntity> {
        val out = ArrayList<SharedOpEntity>()
        for (op in causalOrder(ops, random)) {
            out += op
            if (random.nextInt(REPEAT) == 0) out += out[random.nextInt(out.size)]
        }
        return out
    }

    @Test
    fun `any interleaving of a history gives one state, whatever compaction did`() = runTest {
        repeat(HISTORIES) { seed ->
            val random = Random(seed)
            val ops = history(random)
            val expected = apply(ops, acked = 0)
            repeat(ORDERS) {
                assertEquals("seed $seed", expected, apply(interleave(ops, random), acked = 0))
                assertEquals("seed $seed acked", expected, apply(interleave(ops, random), acked = Long.MAX_VALUE))
            }
        }
    }

    private companion object {
        const val HISTORIES = 300
        const val ORDERS = 6
        const val LENGTH = 40
        const val ITEMS = 4
        const val VALUES = 5
        const val REPEAT = 7
    }
}
