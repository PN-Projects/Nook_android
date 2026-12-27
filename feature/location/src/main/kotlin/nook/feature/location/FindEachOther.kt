package nook.feature.location

import nook.core.location.GeoMath
import nook.core.location.GeoPoint
import nook.core.protocol.location.LocationId

/**
 * Where Find each other stands on this phone (ADR-117, FR-LOC-8). Memory only: it lasts minutes, needs both phones
 * connected, and never resumes after a process death.
 */
sealed interface FindStage {
    val find: LocationId

    /** This phone asked ([LocationEngine.inviteFind]): nothing is shared until the partner agrees too. */
    data class Asking(override val find: LocationId, val sentAtMillis: Long) : FindStage

    /** The partner asked; this person has not answered. Nothing is shared until they agree. */
    data class Asked(override val find: LocationId, val durationMillis: Long, val receivedAtMillis: Long) : FindStage

    /**
     * Both agreed: each phone runs its own Find share (Exact, high rate, at most [ShareLimits.FIND_MILLIS]).
     * [partnerShare] is the partner's Find share once known (from its answer or its first update); only that share's
     * Find updates are taken.
     */
    data class Active(override val find: LocationId, val partnerShare: LocationId?) : FindStage
}

/** How the distance moved since the last reading, for the warmer or colder haptic. */
enum class FindTrend { Warmer, Colder, Steady }

/** What the Find each other screen shows. No coordinate: distance and direction only. */
data class FindView(
    val stage: Stage,
    /** Wall clock, for display: when the own Find share ends. */
    val endsAtMillis: Long? = null,
    val distanceMeters: Double? = null,
    /** Straight-line direction to the partner, degrees clockwise from north. */
    val bearingDegrees: Double? = null,
    val trend: FindTrend = FindTrend.Steady,
    /** Increments with every new distance reading, so the screen plays one haptic per reading. */
    val reading: Int = 0,
) {
    enum class Stage { Asking, Asked, Active, Declined }
}

/**
 * The rules of Find each other (ADR-117), pure so each is a unit test:
 *
 * - **Consent from both.** It starts only when this phone asked and the partner agreed ([Asking] then an accepted
 *   answer), or the partner asked and this person agreed ([Asked] then [LocationEngine.answerFind]). An update in Find
 *   mode from any other share, or with no agreement, is refused ([acceptsUpdate]).
 * - **Short.** An unanswered invitation lapses after [ShareLimits.FIND_INVITE_LIFETIME_MILLIS]; the shares themselves
 *   end at [ShareLimits.FIND_MILLIS].
 *
 * O(1) state. Not thread-safe: owned by the engine, which calls it under its lock.
 */
internal class FindRules {
    var stage: FindStage? = null
        private set

    fun asking(find: LocationId, nowMillis: Long) {
        stage = FindStage.Asking(find, nowMillis)
    }

    /** The partner asked; false when something already runs (the engine then declines). */
    fun asked(find: LocationId, durationMillis: Long, nowMillis: Long): Boolean {
        if (stage != null) return false
        stage = FindStage.Asked(find, durationMillis, nowMillis)
        return true
    }

    /** The partner's answer to this phone's own invitation [find]; false when it answers nothing this phone asked. */
    fun answered(find: LocationId, accepted: Boolean, partnerShare: LocationId?): Boolean {
        val asking = stage as? FindStage.Asking ?: return false
        if (asking.find != find) return false
        stage = if (accepted) FindStage.Active(find, partnerShare) else null
        return true
    }

    /** This person agreed to the partner's invitation [find]. */
    fun agreed(find: LocationId): Boolean {
        val asked = stage as? FindStage.Asked ?: return false
        if (asked.find != find) return false
        stage = FindStage.Active(find, partnerShare = null)
        return true
    }

    /**
     * Whether a Find update for [share] may be taken: only while active, and only from the partner's own Find share
     * (learned from the first one if the answer did not name it).
     */
    fun acceptsUpdate(share: LocationId): Boolean {
        val active = stage as? FindStage.Active ?: return false
        if (active.partnerShare == null) {
            stage = active.copy(partnerShare = share)
            return true
        }
        return active.partnerShare == share
    }

    /** The partner's Find share, once known. */
    val partnerShare: LocationId? get() = (stage as? FindStage.Active)?.partnerShare

    val active: Boolean get() = stage is FindStage.Active

    /** Drops an invitation either way that waited longer than its lifetime. True when one lapsed. */
    fun lapse(nowMillis: Long): Boolean {
        val waited = when (val current = stage) {
            is FindStage.Asking -> nowMillis - current.sentAtMillis
            is FindStage.Asked -> nowMillis - current.receivedAtMillis
            else -> return false
        }
        if (waited <= ShareLimits.FIND_INVITE_LIFETIME_MILLIS) return false
        stage = null
        return true
    }

    /** Ends it, whatever the stage. The previous stage, or null. */
    fun end(): FindStage? = stage.also { stage = null }
}

/**
 * The distance reading for the Find screen: distance and bearing from [me] to [partner], and whether it moved by at
 * least [TREND_METERS] since [previous] (warmer when closer). O(1).
 */
internal object FindGuide {
    /** Smaller moves than this are within the fixes' own noise: Steady, no haptic. */
    const val TREND_METERS = 5.0

    fun trend(previous: Double?, current: Double): FindTrend = when {
        previous == null -> FindTrend.Steady
        current <= previous - TREND_METERS -> FindTrend.Warmer
        current >= previous + TREND_METERS -> FindTrend.Colder
        else -> FindTrend.Steady
    }

    fun distance(me: GeoPoint, partner: GeoPoint): Double = GeoMath.distanceMeters(me, partner)

    fun bearing(me: GeoPoint, partner: GeoPoint): Double = GeoMath.bearingDegrees(me, partner)
}
