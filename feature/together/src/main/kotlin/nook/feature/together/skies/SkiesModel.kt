package nook.feature.together.skies

import nook.core.protocol.skies.SkyShare
import nook.core.protocol.skies.SleepWindow
import java.time.DateTimeException
import java.time.Instant
import java.time.ZoneId

/** One half of the Two Skies hero: a zone's wall clock at the current minute. */
class SkyHalf(val zone: ZoneId, val now: Instant) {
    private val local = now.atZone(zone)

    /** Minutes since local midnight, for the sky's colour. */
    val minuteOfDay: Int = local.hour * MINUTES_PER_HOUR + local.minute

    /** Epoch milliseconds, for formatting in this half's zone. */
    val epochMillis: Long = now.toEpochMilli()

    /** The local date, so the screen can say "tomorrow" when the partner is already a day ahead. */
    val epochDay: Long = local.toLocalDate().toEpochDay()

    private companion object {
        const val MINUTES_PER_HOUR = 60
    }
}

/** What the overlap finder can say now. */
sealed interface GoodTime {
    /** This person has not set their usual sleep hours. */
    data object NeedMine : GoodTime

    /** The partner shares no zone or no sleep hours: no guess is made. */
    data object NeedPartner : GoodTime

    /** No window of at least [OverlapFinder.MIN_WINDOW] in the next day. */
    data object None : GoodTime

    /** Both are usually awake now, until [until]. */
    data class Now(val until: Instant) : GoodTime

    /** The next window when both are usually awake. */
    data class Later(val start: Instant, val end: Instant) : GoodTime
}

/** Everything the Two Skies card shows; built by [SkiesModel.build] from plain inputs, so it is tested on the JVM. */
data class SkiesUi(
    val mine: SkyHalf,
    /** Null when the partner does not share their zone (or it is unknown on this phone). */
    val partner: SkyHalf?,
    /** The partner's offset from this phone's, in minutes, positive when they are ahead; null without their zone. */
    val differenceMinutes: Int?,
    val goodTime: GoodTime,
    val mySleep: SleepWindow?,
    /** This person shares their local time now (their choice, and sharing not paused). */
    val sharingMine: Boolean,
    val paused: Boolean,
) {
    override fun toString(): String = "SkiesUi(redacted)"
}

/** Pure assembly of [SkiesUi]. O(1). */
object SkiesModel {
    fun build(
        now: Instant,
        myZone: ZoneId,
        mySleep: SleepWindow?,
        partner: SkyShare?,
        sharingMine: Boolean,
        paused: Boolean,
    ): SkiesUi {
        val partnerZone = partner?.zone?.let(::zoneOrNull)
        val partnerSleep = partner?.sleep?.takeIf { partnerZone != null }
        val goodTime = when {
            mySleep == null -> GoodTime.NeedMine
            partnerZone == null || partnerSleep == null -> GoodTime.NeedPartner
            else -> goodTime(now, Sleeper(myZone, mySleep), Sleeper(partnerZone, partnerSleep))
        }
        return SkiesUi(
            mine = SkyHalf(myZone, now),
            partner = partnerZone?.let { SkyHalf(it, now) },
            differenceMinutes = partnerZone?.let { differenceMinutes(now, myZone, it) },
            goodTime = goodTime,
            mySleep = mySleep,
            sharingMine = sharingMine,
            paused = paused,
        )
    }

    /** The partner's UTC offset minus this phone's at [now], in minutes (-26 h to +26 h). */
    fun differenceMinutes(now: Instant, mine: ZoneId, theirs: ZoneId): Int {
        val seconds = theirs.rules.getOffset(now).totalSeconds - mine.rules.getOffset(now).totalSeconds
        return seconds / SECONDS_PER_MINUTE
    }

    private fun goodTime(now: Instant, me: Sleeper, partner: Sleeper): GoodTime {
        val first = OverlapFinder.overlap(now, me, partner).firstOrNull() ?: return GoodTime.None
        return if (first.start <= now) GoodTime.Now(first.end) else GoodTime.Later(first.start, first.end)
    }

    /** A zone this phone's time zone database knows, else null: an unknown zone shows as not shared. */
    fun zoneOrNull(id: String): ZoneId? = try {
        ZoneId.of(id)
    } catch (_: DateTimeException) {
        // ZoneRulesException (an unknown region) is a DateTimeException too.
        null
    }

    private const val SECONDS_PER_MINUTE = 60
}
