package nook.core.rtc.quality

import nook.core.rtc.PathKind

/** One entry of a native stats report, reduced to plain values so parsing is pure and testable on the JVM. */
data class StatEntry(val type: String, val members: Map<String, Any?>)

/**
 * Turns successive native stats reports into [QualitySample]s. Rates (bits per second, loss fractions, per-frame
 * times) are differences between two reports, so the reader keeps the previous report's counters: O(1) state.
 *
 * Total: any report, including empty, malformed or adversarial values, yields a sample; a value of the wrong type,
 * a negative or non-finite number, or a counter that went backwards becomes null, never an exception or a made-up
 * figure. Addresses, ports and identifiers in the report are never read.
 *
 * Cost: O(n) in the number of entries, which the library bounds (a handful per transceiver).
 */
class StatsReader {
    private var previous: Counters? = null

    /** Forget the previous report, for a new connection: the counters restart. */
    fun reset() {
        previous = null
    }

    fun read(atMillis: Long, report: Map<String, StatEntry>): QualitySample {
        val entries = report.values
        val videoOut = entries.firstOrNull { it.type == "outbound-rtp" && it.kind() == "video" }?.members
        val videoIn = entries.firstOrNull { it.type == "inbound-rtp" && it.kind() == "video" }?.members
        val audioIn = entries.firstOrNull { it.type == "inbound-rtp" && it.kind() == "audio" }?.members
        val audioOut = entries.firstOrNull { it.type == "outbound-rtp" && it.kind() == "audio" }?.members
        val pair = selectedPair(report)
        val counters = Counters(
            atMillis = atMillis,
            bytesSent = entries.sumCounter("outbound-rtp", "bytesSent"),
            bytesReceived = entries.sumCounter("inbound-rtp", "bytesReceived"),
            packetsReceived = entries.sumCounter("inbound-rtp", "packetsReceived"),
            packetsLost = entries.sumCounter("inbound-rtp", "packetsLost"),
            encodeSeconds = videoOut.number("totalEncodeTime"),
            framesEncoded = videoOut.number("framesEncoded"),
            decodeSeconds = videoIn.number("totalDecodeTime"),
            framesDecoded = videoIn.number("framesDecoded"),
            concealed = audioIn.number("concealedSamples"),
            samplesReceived = audioIn.number("totalSamplesReceived"),
            bufferSeconds = audioIn.number("jitterBufferDelay"),
            bufferEmitted = audioIn.number("jitterBufferEmittedCount"),
        )
        val before = previous?.takeIf { atMillis > it.atMillis }
        previous = counters
        val seconds = before?.let { (atMillis - it.atMillis) / MILLIS_PER_SECOND }
        return QualitySample(
            atMillis = atMillis,
            roundTripMs = pair.number("currentRoundTripTime")?.let(::secondsToMs)
                ?: remoteRoundTrip(entries),
            pairResponses = pair.number("responsesReceived")?.toLong(),
            availableOutgoingBps = pair.number("availableOutgoingBitrate")?.toIntBounded(),
            outgoingLoss = outgoingLoss(entries),
            incomingLoss = lossOf(
                lost = delta(before?.packetsLost, counters.packetsLost),
                received = delta(before?.packetsReceived, counters.packetsReceived),
            ),
            jitterMs = audioIn.number("jitter")?.let(::secondsToMs),
            sentBps = rate(delta(before?.bytesSent, counters.bytesSent), seconds),
            receivedBps = rate(delta(before?.bytesReceived, counters.bytesReceived), seconds),
            sentWidth = videoOut.number("frameWidth")?.toIntBounded(),
            sentHeight = videoOut.number("frameHeight")?.toIntBounded(),
            sentFps = videoOut.number("framesPerSecond"),
            receivedWidth = videoIn.number("frameWidth")?.toIntBounded(),
            receivedHeight = videoIn.number("frameHeight")?.toIntBounded(),
            receivedFps = videoIn.number("framesPerSecond"),
            freezeCount = videoIn.number("freezeCount")?.toLong(),
            totalFreezeMs = videoIn.number("totalFreezesDuration")?.let { (it * MILLIS_PER_SECOND).toLong() },
            concealmentRatio = ratio(
                delta(before?.concealed, counters.concealed),
                delta(before?.samplesReceived, counters.samplesReceived),
            ),
            jitterBufferMs = ratio(
                delta(before?.bufferSeconds, counters.bufferSeconds),
                delta(before?.bufferEmitted, counters.bufferEmitted),
            )?.let(::secondsToMs),
            encodeMsPerFrame = ratio(
                delta(before?.encodeSeconds, counters.encodeSeconds),
                delta(before?.framesEncoded, counters.framesEncoded),
            )?.times(MILLIS_PER_SECOND),
            decodeMsPerFrame = ratio(
                delta(before?.decodeSeconds, counters.decodeSeconds),
                delta(before?.framesDecoded, counters.framesDecoded),
            )?.times(MILLIS_PER_SECOND),
            limitation = (videoOut?.get("qualityLimitationReason") as? String)?.takeIf { it in LIMITATIONS },
            hardwareEncoder = videoOut?.get("powerEfficientEncoder") as? Boolean,
            videoCodec = codecOf(report, videoOut ?: videoIn),
            audioCodec = codecOf(report, audioOut ?: audioIn),
            path = pathOf(report, pair),
        )
    }

    private data class Counters(
        val atMillis: Long,
        val bytesSent: Double?,
        val bytesReceived: Double?,
        val packetsReceived: Double?,
        val packetsLost: Double?,
        val encodeSeconds: Double?,
        val framesEncoded: Double?,
        val decodeSeconds: Double?,
        val framesDecoded: Double?,
        val concealed: Double?,
        val samplesReceived: Double?,
        val bufferSeconds: Double?,
        val bufferEmitted: Double?,
    )

    companion object {
        /**
         * Every stats member [read] looks at. The connection copies only these out of the native report, so
         * addresses, ports and other identifiers of the network never leave it (CLAUDE.md rule 2).
         */
        val KEYS: Set<String> = setOf(
            "kind", "mediaType", "bytesSent", "bytesReceived", "packetsReceived", "packetsLost", "totalEncodeTime",
            "framesEncoded", "totalDecodeTime", "framesDecoded", "concealedSamples", "totalSamplesReceived",
            "jitterBufferDelay", "jitterBufferEmittedCount", "currentRoundTripTime", "availableOutgoingBitrate",
            "roundTripTime", "fractionLost", "jitter", "frameWidth", "frameHeight", "framesPerSecond", "freezeCount",
            "totalFreezesDuration", "qualityLimitationReason", "powerEfficientEncoder", "codecId", "mimeType",
            "selectedCandidatePairId", "localCandidateId", "remoteCandidateId", "candidateType", "responsesReceived",
        )

        /** The types [read] needs, kept first when a report is larger than the bound (protocol review L5). */
        private val NEEDED_TYPES =
            setOf("transport", "outbound-rtp", "inbound-rtp", "remote-inbound-rtp", "codec", "media-source")

        /**
         * Reduces a native report to what [read] uses (security review L6): only [KEYS] members; identifiers
         * replaced by opaque ones (`s0`, `s1`, ...) with the references between entries remapped, so nothing of
         * the native report's naming leaves the connection; at most [limit] entries, the needed types and the
         * selected path first so a large report never loses them. O(n) in the report's size.
         */
        fun sanitize(report: Map<String, StatEntry>, limit: Int): Map<String, StatEntry> {
            val pairId = report.values.firstOrNull { it.type == "transport" }?.members?.get("selectedCandidatePairId")
            val pair = (pairId as? String)?.let { report[it] }?.members
            val path = setOfNotNull(pairId, pair?.get("localCandidateId"), pair?.get("remoteCandidateId"))
            val (first, rest) = report.entries.partition { it.key in path || it.value.type in NEEDED_TYPES }
            val kept = (first.asSequence() + rest.asSequence()).take(limit.coerceAtLeast(0)).toList()
            val opaque = HashMap<String, String>(kept.size * 2)
            kept.forEachIndexed { index, entry -> opaque[entry.key] = "s$index" }
            return kept.associate { (id, entry) ->
                val members = entry.members.filterKeys { it in KEYS }.mapValues { (key, value) ->
                    // A reference to an entry that was not kept becomes null, never the native identifier.
                    if (key.endsWith("Id")) (value as? String)?.let(opaque::get) else value
                }
                opaque.getValue(id) to StatEntry(entry.type, members)
            }
        }

        private const val MILLIS_PER_SECOND = 1_000.0
        private const val BITS_PER_BYTE = 8.0

        /** Bounds a ratio of counters (a jitter-buffer delay in seconds per sample stays far below this). */
        private const val MAX_RATIO = 1.0e6
        private val LIMITATIONS = setOf("none", "cpu", "bandwidth", "other")

        /** Codec names shown in diagnostics; anything else reads as null. */
        private val CODECS = setOf("opus", "av1", "vp9", "vp8", "h264", "red", "ulpfec", "flexfec-03")

        private fun StatEntry.kind(): String? = (members["kind"] ?: members["mediaType"]) as? String

        private fun Map<String, Any?>?.number(key: String): Double? =
            (this?.get(key) as? Number)?.toDouble()?.takeIf { it.isFinite() && it >= 0.0 }

        private fun Collection<StatEntry>.sumCounter(type: String, key: String): Double? {
            // A negative counter (packetsLost under duplication) counts as zero instead of dropping the stream, so
            // the sum never jumps when it turns positive (protocol review L11).
            val values = filter { it.type == type }.mapNotNull { entry ->
                (entry.members[key] as? Number)?.toDouble()?.takeIf { it.isFinite() }?.coerceAtLeast(0.0)
            }
            return if (values.isEmpty()) null else values.sum()
        }

        private fun selectedPair(report: Map<String, StatEntry>): Map<String, Any?>? {
            val id = report.values.firstOrNull { it.type == "transport" }?.members?.get("selectedCandidatePairId")
            return (id as? String)?.let { report[it] }?.takeIf { it.type == "candidate-pair" }?.members
        }

        private fun remoteRoundTrip(entries: Collection<StatEntry>): Int? = entries
            .filter { it.type == "remote-inbound-rtp" }
            .mapNotNull { it.members.number("roundTripTime") }
            .maxOrNull()?.let(::secondsToMs)

        /** The partner's view of this phone's packets: the worst fraction lost across this phone's streams. */
        private fun outgoingLoss(entries: Collection<StatEntry>): Double? = entries
            .filter { it.type == "remote-inbound-rtp" }
            .mapNotNull { it.members.number("fractionLost")?.coerceAtMost(1.0) }
            .maxOrNull()

        private fun delta(before: Double?, now: Double?): Double? =
            if (before == null || now == null || now < before) null else now - before

        private fun ratio(part: Double?, whole: Double?): Double? =
            if (part == null || whole == null || whole <= 0.0) null else (part / whole).coerceIn(0.0, MAX_RATIO)

        private fun lossOf(lost: Double?, received: Double?): Double? =
            if (lost == null || received == null) null else ratio(lost, lost + received)

        private fun rate(bytes: Double?, seconds: Double?): Int? =
            if (bytes == null || seconds == null || seconds <= 0.0) {
                null
            } else {
                (bytes * BITS_PER_BYTE / seconds).toIntBounded()
            }

        private fun secondsToMs(seconds: Double): Int = (seconds * MILLIS_PER_SECOND).toIntBounded()

        private fun Double.toIntBounded(): Int = coerceIn(0.0, Int.MAX_VALUE.toDouble()).toInt()

        private fun codecOf(report: Map<String, StatEntry>, stream: Map<String, Any?>?): String? {
            val id = stream?.get("codecId") as? String ?: return null
            val mime = report[id]?.takeIf { it.type == "codec" }?.members?.get("mimeType") as? String ?: return null
            return mime.substringAfter('/').lowercase().takeIf { it in CODECS }
        }

        /** Candidate types only; addresses are never read. */
        private fun pathOf(report: Map<String, StatEntry>, pair: Map<String, Any?>?): PathKind {
            if (pair == null) return PathKind.Unknown
            val types = listOf("localCandidateId", "remoteCandidateId").mapNotNull { key ->
                (pair[key] as? String)?.let { report[it]?.members?.get("candidateType") as? String }
            }
            return when {
                types.isEmpty() -> PathKind.Unknown
                types.any { it == "relay" } -> PathKind.Relayed
                else -> PathKind.Direct
            }
        }
    }
}
