package nook.core.ratchet

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.protocol.mailbox.MailboxCodec
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer

/**
 * The mailbox ratchet state as stored in a mailbox key tier (ADR-067). Big-endian, version 1:
 *
 * - send: count (u8, at most 2), each generation (i64), keys, seeds, day chain;
 * - receive: count (u8, at most 2), each generation (i64), keys, seeds, day count (u8, at most 3), day chains,
 *   skipped count (u16, at most [MailboxRatchet.MAX_SKIPPED]), each day (u32), index (u32), expires at (i64),
 *   key (32);
 * - keys: topic key (32), tag key (32), sign key (32: the Ed25519 seed when sending, the public key when receiving);
 * - seeds: floor (u32), node count (u8, at most [DaySeeds.MAX_NODES]), each depth (u8, at most 32), prefix (u32),
 *   key (32);
 * - day chain: day (u32), chain key (32), next index (u32).
 *
 * Total: a truncated, oversized or inconsistent blob is STORAGE_CORRUPT, never a crash; nothing is allocated from an
 * unchecked count, and every key read from a corrupt blob is zeroed. The returned array holds keys: the caller zeroes
 * it after sealing it into the tier.
 */
object MailboxStateCodec {
    private const val VERSION = 1
    private const val KEY = 32
    private const val U32_MASK = 0xFFFF_FFFFL
    private const val U16_MASK = 0xFFFF
    private const val U8_MASK = 0xFF
    private const val GENERATION = 8
    private const val KEYS = 3 * KEY
    private const val NODE = 1 + 4 + KEY
    private const val SEEDS = 4 + 1 + DaySeeds.MAX_NODES * NODE
    private const val CHAIN = 4 + KEY + 4
    private const val SKIP = 4 + 4 + 8 + KEY
    private const val MAX_DAY_CHAINS = MailboxRatchet.MAX_DAY_CHAINS
    private const val SEND = GENERATION + KEYS + SEEDS + CHAIN
    private const val RECEIVE = GENERATION + KEYS + SEEDS + 1 + MAX_DAY_CHAINS * CHAIN + 2 +
        MailboxRatchet.MAX_SKIPPED * SKIP

    /** An upper bound on the encoded size (about 44 KiB), for the store's own size check. */
    const val MAX_SIZE = 1 + 1 + MailboxRatchet.MAX_GENERATIONS * SEND + 1 + MailboxRatchet.MAX_GENERATIONS * RECEIVE

    fun encode(state: MailboxState): ByteArray {
        val buffer = ByteBuffer.allocate(MAX_SIZE)
        buffer.put(VERSION.toByte())
        buffer.put(state.send.size.toByte())
        for (send in state.send) {
            buffer.putLong(send.generation).keys(send.keys)
            buffer.seeds(send.seeds)
            buffer.chain(send.day)
        }
        buffer.put(state.receive.size.toByte())
        for (chain in state.receive) {
            buffer.putLong(chain.generation).keys(chain.keys)
            buffer.seeds(chain.seeds)
            buffer.put(chain.days.size.toByte())
            chain.days.forEach { day -> buffer.chain(day) }
            buffer.putShort(chain.skipped.size.toShort())
            for ((index, key) in chain.skipped) {
                buffer.putInt(index.day.toInt()).putInt(index.index.toInt()).putLong(key.expiresAt).put(key.key)
            }
        }
        val out = buffer.array().copyOf(buffer.position())
        buffer.array().fill(0)
        return out
    }

    fun decode(bytes: ByteArray): Outcome<MailboxState> {
        if (bytes.size > MAX_SIZE) return failure(ErrorCode.STORAGE_CORRUPT)
        val decoder = Decoder(ByteBuffer.wrap(bytes))
        return try {
            Outcome.Success(decoder.state())
        } catch (_: BufferUnderflowException) {
            decoder.wipe()
        } catch (_: IllegalStateException) {
            decoder.wipe()
        } catch (_: IllegalArgumentException) {
            decoder.wipe()
        }
    }

    private fun ByteBuffer.keys(keys: DirectionKeys): ByteBuffer = put(keys.topicKey).put(keys.tagKey).put(keys.signKey)

    private fun ByteBuffer.seeds(seeds: DaySeeds) {
        putInt(seeds.floor.toInt())
        put(seeds.nodes.size.toByte())
        seeds.nodes.forEach { node -> put(node.depth.toByte()).putInt(node.prefix.toInt()).put(node.key) }
    }

    private fun ByteBuffer.chain(day: DayChain) {
        putInt(day.day.toInt()).put(day.chain).putInt(day.next.toInt())
    }

    /** Reads one blob; every key it allocated is zeroed if the blob turns out corrupt. */
    private class Decoder(private val buffer: ByteBuffer) {
        private val keys = ArrayList<ByteArray>()

        fun state(): MailboxState {
            check(buffer.get().toInt() == VERSION)
            val sending = buffer.get().toInt() and U8_MASK
            check(sending <= MailboxRatchet.MAX_GENERATIONS)
            val send = MutableList(sending) { sendChain() }
            val receiving = buffer.get().toInt() and U8_MASK
            check(receiving <= MailboxRatchet.MAX_GENERATIONS)
            val receive = MutableList(receiving) { receiveChain() }
            check(!buffer.hasRemaining())
            check(send.map { chain -> chain.generation }.distinct().size == send.size)
            check(receive.map { chain -> chain.generation }.distinct().size == receive.size)
            return MailboxState(send, receive)
        }

        fun wipe(): Outcome<MailboxState> {
            keys.forEach { key -> key.fill(0) }
            return failure(ErrorCode.STORAGE_CORRUPT)
        }

        private fun sendChain(): SendChain {
            val generation = buffer.long
            val directionKeys = DirectionKeys(key(), key(), key())
            val seeds = seeds()
            return SendChain(generation, seeds, chain(), directionKeys)
        }

        private fun receiveChain(): ReceiveChain {
            val generation = buffer.long
            val directionKeys = DirectionKeys(key(), key(), key())
            val seeds = seeds()
            val dayCount = buffer.get().toInt() and U8_MASK
            check(dayCount <= MAX_DAY_CHAINS)
            val days = MutableList(dayCount) { chain() }
            check(days.map { day -> day.day }.distinct().size == days.size)
            val skippedCount = buffer.short.toInt() and U16_MASK
            check(skippedCount <= MailboxRatchet.MAX_SKIPPED)
            val skipped = LinkedHashMap<SkipIndex, SkippedKey>()
            repeat(skippedCount) {
                val index = SkipIndex(buffer.int.toLong() and U32_MASK, buffer.int.toLong() and U32_MASK)
                val expiresAt = buffer.long
                check(skipped.put(index, SkippedKey(key(), expiresAt)) == null)
            }
            return ReceiveChain(generation, seeds, days, skipped, directionKeys)
        }

        private fun seeds(): DaySeeds {
            val floor = buffer.int.toLong() and U32_MASK
            val count = buffer.get().toInt() and U8_MASK
            check(count <= DaySeeds.MAX_NODES)
            val nodes = List(count) {
                val depth = buffer.get().toInt() and U8_MASK
                // Depth 0 is the direction root: seeding always splits it, so a stored root is corrupt.
                check(depth in 1..DaySeeds.DAY_BITS)
                val prefix = buffer.int.toLong() and U32_MASK
                check(depth == DaySeeds.DAY_BITS || prefix < (1L shl depth))
                DaySeeds.Node(depth, prefix, key())
            }
            return DaySeeds.restore(floor, nodes)
        }

        private fun chain(): DayChain {
            val day = buffer.int.toLong() and U32_MASK
            val chain = key()
            val next = buffer.int.toLong() and U32_MASK
            check(next <= MailboxCodec.MAX_INDEX + 1)
            return DayChain(day, chain, next)
        }

        private fun key(): ByteArray = ByteArray(KEY).also { key ->
            keys += key
            buffer.get(key)
        }
    }
}
