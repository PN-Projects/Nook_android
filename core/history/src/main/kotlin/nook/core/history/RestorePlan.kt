package nook.core.history

import nook.core.protocol.history.RestoreCodec
import nook.core.protocol.history.RestoreScope

/**
 * How a restore's scope (HISTORY_AND_RESTORE.md section 3 step 5, ADR-103) is kept in the setting table, next to the
 * cursor, so a resumed restore keeps it: `media,stickers,collections,from,to` with 1 or 0 and empty bounds when unset.
 * Total: anything else reads as null. [stored] gives the scope a round uses: Everything only when nothing was ever
 * stored, and the narrowest scope (Chat only) when a stored value does not read (security review M3: fail closed).
 */
object RestoreScopes {
    /** The scope a round gives: Everything when none was chosen, Chat only when the stored one cannot be read. */
    fun stored(text: String?): RestoreScope = if (text == null) RestoreScope.EVERYTHING else decode(text) ?: NARROWEST

    /** What a stored scope that cannot be read gives: text messages only, no files, stickers or collections. */
    val NARROWEST: RestoreScope = RestoreScope.CHAT_ONLY

    fun encode(scope: RestoreScope): String = listOf(
        flag(scope.media),
        flag(scope.stickers),
        flag(scope.collections),
        scope.from?.toString().orEmpty(),
        scope.to?.toString().orEmpty(),
    ).joinToString(",")

    fun decode(text: String?): RestoreScope? {
        val parts = text?.takeIf { it.length <= MAX_TEXT }?.split(",")?.takeIf { it.size == FIELDS } ?: return null
        val flags = parts.take(FLAGS).map { it.toFlag() ?: return null }
        val from = parts[FROM].toBound() ?: return null
        val to = parts[TO].toBound() ?: return null
        val range = listOfNotNull(from.value, to.value)
        if (range.any { it !in 0..RestoreCodec.MAX_TIME } || range.size == 2 && range[0] > range[1]) return null
        return RestoreScope(flags[0], flags[1], flags[2], from.value, to.value)
    }

    private class Bound(val value: Long?)

    private fun String.toBound(): Bound? = if (isEmpty()) Bound(null) else toLongOrNull()?.let(::Bound)

    private fun String.toFlag(): Boolean? = when (this) {
        "1" -> true
        "0" -> false
        else -> null
    }

    private fun flag(value: Boolean) = if (value) "1" else "0"

    private const val FIELDS = 5
    private const val FLAGS = 3
    private const val FROM = 3
    private const val TO = 4
    private const val MAX_TEXT = 64
}

/**
 * The optional security delay (FR-HIST-6, ADR-103): how long the source waits between the approval (the identity
 * swap) and the transfer's start, chosen in Settings. None is the default; the longest is a day.
 */
enum class RestoreDelay(val hours: Int) {
    None(0),
    OneHour(1),
    FourHours(4),
    OneDay(24),
    ;

    val millis: Long get() = hours * MILLIS_PER_HOUR

    companion object {
        private const val MILLIS_PER_HOUR = 3_600_000L

        /**
         * The stored choice; nothing stored is None, the default. A stored value that does not read is the longest
         * delay (fail closed: a damaged setting never shortens the wait).
         */
        fun of(text: String?): RestoreDelay {
            if (text == null) return None
            return entries.firstOrNull { it.name == text } ?: OneDay
        }
    }
}

/** A shorter security delay chosen in Settings that counts from about [at] (epoch milliseconds), ADR-103 amendment. */
data class RestoreDelayChange(val to: RestoreDelay, val at: Long)

/**
 * Real time waited towards [need] (ADR-103 amendment, security review M4), kept as `need,waited,boot,wall` in
 * milliseconds. Each look adds the smaller of what the boot clock (which keeps counting in deep sleep) and the wall
 * clock moved since the last look, so neither moving the wall clock forward nor a reboot shortens a wait: after a
 * reboot only the time since boot counts, and a wall clock moved back counts nothing. Never counts more than the real
 * time that passed. O(1).
 */
class RestoreWait private constructor(
    val need: Long,
    val waited: Long,
    private val boot: Long,
    private val wall: Long,
) {
    val done: Boolean get() = waited >= need

    /** What is left, never negative. */
    val remaining: Long get() = (need - waited).coerceAtLeast(0)

    /** This wait after looking again at [bootNow] (boot clock) and [wallNow] (epoch milliseconds). */
    fun advance(bootNow: Long, wallNow: Long): RestoreWait {
        // A boot clock that went back means a reboot: only the time since that boot is known to have passed.
        val booted = if (bootNow >= boot) bootNow - boot else bootNow.coerceAtLeast(0)
        val walked = (wallNow - wall).coerceAtLeast(0)
        val counted = (waited + minOf(booted, walked)).coerceAtMost(need)
        return RestoreWait(need, counted, bootNow, wallNow)
    }

    fun encode(): String = listOf(need, waited, boot, wall).joinToString(",")

    companion object {
        /** A wait of [need] starting now. */
        fun start(need: Long, bootNow: Long, wallNow: Long) = RestoreWait(need.coerceAtLeast(0), 0, bootNow, wallNow)

        /** Total: null for anything [encode] did not write. */
        fun decode(text: String?): RestoreWait? {
            val parts = text?.takeIf { it.length <= MAX_TEXT }?.split(",")?.takeIf { it.size == FIELDS } ?: return null
            val values = parts.map { it.toLongOrNull() ?: return null }
            val need = values[NEED]
            val waited = values[WAITED]
            if (need < 0 || waited !in 0..need) return null
            return RestoreWait(need, waited, values[BOOT], values[WALL])
        }

        private const val FIELDS = 4
        private const val NEED = 0
        private const val WAITED = 1
        private const val BOOT = 2
        private const val WALL = 3
        private const val MAX_TEXT = 96
    }
}
