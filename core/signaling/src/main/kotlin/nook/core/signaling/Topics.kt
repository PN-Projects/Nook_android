package nook.core.signaling

import nook.core.common.collections.LruCache
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import nook.core.common.result.failure
import nook.core.common.result.map
import nook.core.crypto.DomainLabel
import nook.core.crypto.SecretBytes
import nook.core.crypto.identity.IdentityFingerprint
import nook.core.crypto.primitive.Hkdf
import nook.core.protocol.text.Base32
import java.io.Closeable

/**
 * An opaque rendezvous topic (PROTOCOL.md section 2.7): 32 lowercase base32 characters, no separators, wildcards or
 * names. toString is redacted because a topic links traffic for a day.
 */
class Topic private constructor(val value: String) {
    override fun equals(other: Any?): Boolean = other is Topic && other.value == value

    override fun hashCode(): Int = value.hashCode()

    override fun toString(): String = "Topic(redacted)"

    companion object {
        const val LENGTH = 32
        internal const val DERIVED_BYTES = 20

        /** Null for anything that is not a topic this app could have derived (for example from a broker). */
        fun parse(value: String): Topic? = value.takeIf { it.length == LENGTH && Base32.isEncoded(it) }?.let(::Topic)

        internal fun fromDerived(bytes: ByteArray): Topic {
            require(bytes.size == DERIVED_BYTES) { "Invariant: topic derivation size" }
            return Topic(Base32.encode(bytes))
        }
    }
}

/**
 * UTC day epochs (ADR-040). Partners may be in different time zones, so local days are never used.
 *
 * Each day's topics get their own broker connections, so a broker never sees one connection on two days' topics.
 * Outside the [OVERLAP_MILLIS] around midnight a phone listens on today only. In the last [OVERLAP_MILLIS] of a day
 * it also listens on tomorrow, and in the first [OVERLAP_MILLIS] also on yesterday, each on separate connections.
 * That covers partner clock differences up to the overlap (the timestamp window plus learned skew is 3 minutes).
 */
object UtcDays {
    const val MILLIS_PER_DAY = 86_400_000L

    /** Five minutes: the 120-second timestamp window, plus 60 seconds of learned skew, plus margin. */
    const val OVERLAP_MILLIS = 5L * 60 * 1000
    private const val MAX_DAY = 0xFFFF_FFFFL
    private const val BYTE_MASK = 0xFFL

    fun dayOf(epochMillis: Long): Long = Math.floorDiv(epochMillis, MILLIS_PER_DAY)

    /** The days whose inbound topic is listened to at [nowEpochMillis]: today, plus the neighbour near midnight. */
    fun listeningDays(nowEpochMillis: Long): List<Long> {
        val today = dayOf(nowEpochMillis)
        val timeOfDay = Math.floorMod(nowEpochMillis, MILLIS_PER_DAY)
        return when {
            timeOfDay < OVERLAP_MILLIS -> listOf(today - 1, today)
            timeOfDay >= MILLIS_PER_DAY - OVERLAP_MILLIS -> listOf(today, today + 1)
            else -> listOf(today)
        }
    }

    /** Milliseconds until [listeningDays] next changes (always positive). */
    fun millisUntilChange(nowEpochMillis: Long): Long {
        val timeOfDay = Math.floorMod(nowEpochMillis, MILLIS_PER_DAY)
        val next = listOf(OVERLAP_MILLIS, MILLIS_PER_DAY - OVERLAP_MILLIS, MILLIS_PER_DAY + OVERLAP_MILLIS)
            .first { it > timeOfDay }
        return next - timeOfDay
    }

    /** Big-endian u32 for key derivation; days before 1970 or past the u32 range are refused. */
    internal fun encode(day: Long): ByteArray? = if (day in 0..MAX_DAY) {
        ByteArray(Int.SIZE_BYTES) { ((day ushr ((Int.SIZE_BYTES - 1 - it) * Byte.SIZE_BITS)) and BYTE_MASK).toByte() }
    } else {
        null
    }
}

/**
 * Directional room topics for one relationship (PROTOCOL.md section 2.7). Holds a copy of the relationship secret
 * until [close]. Derivations are cached (at most [CACHE_SIZE] entries), so a day's topics cost one HKDF each.
 * Thread-safe.
 */
class RoomTopics(
    relationshipSecret: SecretBytes,
    private val local: IdentityFingerprint,
    private val partner: IdentityFingerprint,
) : Closeable {
    private val secret = relationshipSecret.copy()
    private val cache = LruCache<Pair<Boolean, Long>, Topic>(CACHE_SIZE)

    /** Where this phone publishes on [day]. */
    fun outbound(day: Long): Outcome<Topic> = topic(outbound = true, day)

    /** Where this phone listens on [day]. */
    fun inbound(day: Long): Outcome<Topic> = topic(outbound = false, day)

    @Synchronized
    private fun topic(outbound: Boolean, day: Long): Outcome<Topic> {
        cache[outbound to day]?.let { return Outcome.Success(it) }
        val dayBytes = UtcDays.encode(day) ?: return failure(ErrorCode.SIGNALING_TIMESTAMP_OUT_OF_WINDOW)
        val (sender, recipient) = if (outbound) local to partner else partner to local
        val info = DomainLabel.TopicRoom.associatedData(sender.value + recipient.value + dayBytes)
        return derive(secret, info).map { topic -> topic.also { cache.put(outbound to day, it) } }
    }

    @Synchronized
    override fun close() = secret.close()

    override fun toString(): String = "RoomTopics(redacted)"

    private companion object {
        const val CACHE_SIZE = 8L
    }
}

/** The first-meeting topic, derived from the invitation's pairing secret (PROTOCOL.md section 2.7). */
object PairTopic {
    fun derive(
        pairingSecret: SecretBytes
    ): Outcome<Topic> = derive(pairingSecret, DomainLabel.TopicPair.associatedData())
}

private fun derive(secret: SecretBytes, info: ByteArray): Outcome<Topic> =
    Hkdf.sha256(secret, ByteArray(0), info, Topic.DERIVED_BYTES).map { okm -> okm.use { it.read(Topic::fromDerived) } }
