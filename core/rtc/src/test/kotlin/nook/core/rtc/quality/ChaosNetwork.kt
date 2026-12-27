package nook.core.rtc.quality

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * The network chaos matrix of TESTING_STRATEGY.md section 3, the conditions that shape media, as a link model for the
 * adaptation controller (ADR-123). The emulator scenario in tools/e2e throttles a real call; this is its offline
 * counterpart, deterministic per seed, used by the oscillation property test and the metric harness.
 */
enum class ChaosProfile(val label: String) {
    Normal("normal"),
    Delay150("150 ms delay, 30 ms jitter"),
    Loss5("5 percent loss"),
    Loss10("10 percent loss"),
    Cap1("1 Mbps cap"),
    Cap3("3 Mbps cap"),
    AsymmetricUplink("asymmetric uplink (0.4 Mbps up)"),
    Outage20("20 s outage, then recovery"),
    Handover("Wi-Fi to mobile handover"),
    ;

    /** The link in second [second] of a run. */
    fun link(second: Int): Link = when (this) {
        Normal -> Link(capacityBps = FAST)
        Delay150 -> Link(capacityBps = FAST, rttMs = DELAY_RTT, jitterMs = DELAY_JITTER)
        Loss5 -> Link(capacityBps = FAST, randomLoss = 0.05)
        Loss10 -> Link(capacityBps = FAST, randomLoss = 0.10)
        Cap1 -> Link(capacityBps = 1_000_000.0)
        Cap3 -> Link(capacityBps = 3_000_000.0)
        AsymmetricUplink -> Link(capacityBps = 400_000.0)
        Outage20 -> Link(capacityBps = FAST, outage = second in OUTAGE_START until OUTAGE_START + OUTAGE_SECONDS)
        Handover -> when {
            second < HANDOVER_AT -> Link(capacityBps = FAST)
            second < HANDOVER_AT + HANDOVER_GAP -> Link(MOBILE, outage = true, network = NetworkKind.Cellular)
            else -> Link(MOBILE, rttMs = MOBILE_RTT, jitterMs = MOBILE_JITTER, network = NetworkKind.Cellular)
        }
    }

    /** The last second at which the profile itself changes the link (its scripted events are over after it). */
    val lastEvent: Int
        get() = when (this) {
            Outage20 -> OUTAGE_START + OUTAGE_SECONDS
            Handover -> HANDOVER_AT + HANDOVER_GAP
            else -> 0
        }

    companion object {
        const val FAST = 20_000_000.0
        const val MOBILE = 3_000_000.0
        const val DELAY_RTT = 300
        const val DELAY_JITTER = 30
        const val MOBILE_RTT = 70
        const val MOBILE_JITTER = 15
        const val OUTAGE_START = 120
        const val OUTAGE_SECONDS = 20
        const val HANDOVER_AT = 180
        const val HANDOVER_GAP = 3
    }
}

/** One second of the link: uplink capacity, base round trip and its jitter, random loss, outage, network kind. */
data class Link(
    val capacityBps: Double,
    val rttMs: Int = 40,
    val jitterMs: Int = 5,
    val randomLoss: Double = 0.0,
    val outage: Boolean = false,
    val network: NetworkKind = NetworkKind.Wifi,
)

/** One second of a run: what the controller saw and what it decided. */
data class ChaosSecond(val second: Int, val sample: QualitySample?, val target: QualityTarget, val trueLoss: Double)

/**
 * Drives an [AdaptationController] through a [ChaosProfile] for [seconds], one stats sample a second, with a simple
 * model of libwebrtc's sender (ADR-123). The model, which is an assumption, not a measurement:
 * - the sender sends the audio profile's bitrate plus video up to the target's encoder limit, never more than the
 *   estimate (audio is constant bitrate and always sent);
 * - sending above capacity queues (round trip up to +400 ms) and loses the excess in part;
 * - the estimate follows Google congestion control in outline: on overuse it drops to 85 percent of the capacity,
 *   on loss over 10 percent it shrinks by half the loss, otherwise it grows 8 percent a second, but never beyond 1.5
 *   times what is sent plus 10 kbps (it cannot prove what is not tried, ADR-063 item 1); it starts at the target's
 *   start estimate or 300 kbps, and decays during an outage;
 * - measured loss has the sampling noise of one second of packets; one sample in [SKIP_ONE_IN] is missing;
 * - an outage reports unknown loss and round trip.
 *
 * Deterministic for [seed]. O(seconds) time; O(seconds) memory for the trace.
 */
class ChaosRun(
    private val profile: ChaosProfile,
    seed: Int,
    private val conditions: QualityConditions = QualityConditions(network = NetworkKind.Wifi),
) {
    private val random = Random(seed)

    fun run(seconds: Int): List<ChaosSecond> {
        val controller = AdaptationController(conditions)
        var target = controller.target()
        var estimate = target.startEstimateBps?.toDouble() ?: DEFAULT_START_BPS
        var network = conditions.network
        val trace = ArrayList<ChaosSecond>(seconds)
        for (second in 1..seconds) {
            val link = profile.link(second)
            if (link.network != network) {
                network = link.network
                target = controller.update(controller.conditions.copy(network = network))
            }
            val wanted = target.audioBps + if (target.videoStep == VideoStep.Paused) 0 else target.videoMaxBps
            val sent = max(target.audioBps.toDouble(), min(wanted.toDouble(), estimate))
            val step = if (link.outage) outage(second, sent, estimate) else connected(second, link, sent, estimate)
            estimate = step.second
            val sample = step.first.takeUnless { random.nextInt(SKIP_ONE_IN) == 0 }
            if (sample != null) target = controller.onSample(sample)
            trace += ChaosSecond(second, sample, target, if (link.outage) 1.0 else step.third)
        }
        return trace
    }

    private fun outage(second: Int, sent: Double, estimate: Double): Triple<QualitySample, Double, Double> {
        val sample = QualitySample(
            atMillis = second * MILLIS,
            availableOutgoingBps = estimate.toInt(),
            sentBps = sent.toInt(),
        )
        return Triple(sample, max(FLOOR_BPS, estimate * OUTAGE_DECAY), 1.0)
    }

    private fun connected(
        second: Int,
        link: Link,
        sent: Double,
        estimate: Double,
    ): Triple<QualitySample, Double, Double> {
        val overload = max(0.0, sent - link.capacityBps) / sent
        val trueLoss = 1 - (1 - link.randomLoss) * (1 - overload * OVERLOAD_LOSS_SHARE)
        val packets = max(MIN_PACKETS, sent / PACKET_BITS)
        val noise = random.nextGaussian() * sqrt(trueLoss * (1 - trueLoss) / packets)
        val measured = (trueLoss + noise).coerceIn(0.0, 1.0)
        val queue = min(MAX_QUEUE_MS, overload * QUEUE_MS_PER_OVERLOAD)
        val rtt = (link.rttMs + random.nextGaussian() * link.jitterMs + queue).coerceAtLeast(1.0)
        val next = when {
            overload > 0 -> min(estimate, link.capacityBps * BACKOFF)
            measured > HIGH_LOSS -> estimate * (1 - measured / 2)
            measured < LOW_LOSS -> min(estimate * GROWTH, max(estimate, sent * APP_LIMIT + APP_SLACK))
            else -> estimate
        }.coerceAtLeast(FLOOR_BPS)
        val sample = QualitySample(
            atMillis = second * MILLIS,
            roundTripMs = rtt.toInt(),
            availableOutgoingBps = (estimate * random.nextDouble(1 - ESTIMATE_NOISE, 1 + ESTIMATE_NOISE)).toInt(),
            outgoingLoss = measured,
            incomingLoss = measured,
            sentBps = sent.toInt(),
        )
        return Triple(sample, next, trueLoss)
    }

    private fun Random.nextGaussian(): Double {
        // Box-Muller from two uniforms in (0, 1].
        val u = 1.0 - nextDouble()
        val v = nextDouble()
        return sqrt(-2.0 * kotlin.math.ln(u)) * kotlin.math.cos(2 * kotlin.math.PI * v)
    }

    companion object {
        const val SKIP_ONE_IN = 200
        private const val MILLIS = 1_000L
        private const val DEFAULT_START_BPS = 300_000.0
        private const val FLOOR_BPS = 30_000.0
        private const val OUTAGE_DECAY = 0.6
        private const val OVERLOAD_LOSS_SHARE = 0.5
        private const val MIN_PACKETS = 20.0
        private const val PACKET_BITS = 9_600.0
        private const val MAX_QUEUE_MS = 400.0
        private const val QUEUE_MS_PER_OVERLOAD = 1_000.0
        private const val BACKOFF = 0.85
        private const val HIGH_LOSS = 0.10
        private const val LOW_LOSS = 0.02
        private const val GROWTH = 1.08
        private const val APP_LIMIT = 1.5
        private const val APP_SLACK = 10_000.0
        private const val ESTIMATE_NOISE = 0.03
    }
}

/** Switches in a trace: each change of the video rung or the audio bitrate, with its second and direction. */
object Switches {
    data class Change(val second: Int, val up: Boolean)

    fun video(trace: List<ChaosSecond>): List<Change> = changes(trace) { it.target.videoStep.ordinal * -1 }

    fun audio(trace: List<ChaosSecond>): List<Change> = changes(trace) { it.target.audioBps }

    /** Changes whose direction differs from the change before them (an up after a down, or a down after an up). */
    fun flips(changes: List<Change>): List<Change> =
        changes.zipWithNext().filter { (a, b) -> a.up != b.up }.map { it.second }

    /** The most [changes] inside any window of [windowSeconds]. O(n) with two pointers. */
    fun mostInWindow(changes: List<Change>, windowSeconds: Int): Int {
        var most = 0
        var start = 0
        for (end in changes.indices) {
            while (changes[end].second - changes[start].second >= windowSeconds) start++
            most = max(most, end - start + 1)
        }
        return most
    }

    private fun changes(trace: List<ChaosSecond>, level: (ChaosSecond) -> Int): List<Change> {
        val out = ArrayList<Change>()
        for (i in 1 until trace.size) {
            val before = level(trace[i - 1])
            val now = level(trace[i])
            if (now != before) out += Change(trace[i].second, up = now > before)
        }
        return out
    }
}
