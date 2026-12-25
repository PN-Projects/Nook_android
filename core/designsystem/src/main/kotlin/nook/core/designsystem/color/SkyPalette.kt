package nook.core.designsystem.color

/** One sky colour pair: the gradient's top and bottom, packed 0xRRGGBB. */
data class SkyTones(val top: Int, val bottom: Int)

/**
 * The Two Skies palette (COUPLE_UI_AND_ASSETS.md section 1.4, ADR-092): sky colours by the local minute of the day,
 * deterministic and offline (no sunrise data, no network). Four scenes (night, dawn, day, dusk) at fixed hours are
 * blended in Oklab between their stops, so the sky changes a little every minute and the same minute always gives
 * the same sky on every phone.
 *
 * Every tone keeps [INK] (the light text drawn over the sky) at AA contrast for body text, so the time and the line
 * under it stay readable at any hour (checked minute by minute in the tests). O(1) per lookup: at most [STOPS] stops.
 */
object SkyPalette {
    /** The text and the sun or moon over every sky: the same light ink as text over media. */
    const val INK = 0xF4F1EC

    private val NIGHT = SkyTones(top = 0x0B1026, bottom = 0x1E2448)
    private val DAWN = SkyTones(top = 0x2B2D5C, bottom = 0x8A4E5E)
    private val DAY = SkyTones(top = 0x1F5288, bottom = 0x2F6EA3)
    private val DUSK = SkyTones(top = 0x2A2552, bottom = 0x9A5530)

    /** (minute of the day, tones), ascending; the day wraps from the last stop to the first. */
    private val STOPS: List<Pair<Int, SkyTones>> = listOf(
        hour(4, 30) to NIGHT,
        hour(6, 0) to DAWN,
        hour(8, 0) to DAY,
        hour(17, 0) to DAY,
        hour(18, 45) to DUSK,
        hour(20, 30) to NIGHT,
    )

    /** Minutes in a day. */
    const val DAY_MINUTES = 1440

    /** The sky at [minuteOfDay] (taken modulo a day). */
    fun at(minuteOfDay: Int): SkyTones {
        val minute = Math.floorMod(minuteOfDay, DAY_MINUTES)
        val nextIndex = STOPS.indexOfFirst { it.first > minute }.let { if (it < 0) 0 else it }
        val previous = STOPS[Math.floorMod(nextIndex - 1, STOPS.size)]
        val next = STOPS[nextIndex]
        val span = Math.floorMod(next.first - previous.first, DAY_MINUTES)
        val gone = Math.floorMod(minute - previous.first, DAY_MINUTES)
        val t = if (span == 0) 0.0 else gone.toDouble() / span
        return SkyTones(
            top = ColorMath.blend(previous.second.top, next.second.top, t),
            bottom = ColorMath.blend(previous.second.bottom, next.second.bottom, t),
        )
    }

    /** True from 20:30 to 6:00, when the sky shows a moon and a few stars instead of the sun. */
    fun isNight(minuteOfDay: Int): Boolean {
        val minute = Math.floorMod(minuteOfDay, DAY_MINUTES)
        return minute >= NIGHT_FROM || minute < NIGHT_UNTIL
    }

    private fun hour(hours: Int, minutes: Int) = hours * MINUTES_PER_HOUR + minutes

    private const val MINUTES_PER_HOUR = 60
    private const val NIGHT_FROM = 20 * MINUTES_PER_HOUR + 30
    private const val NIGHT_UNTIL = 6 * MINUTES_PER_HOUR
}
