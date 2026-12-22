package nook.core.rtc.quality

import kotlin.random.Random
import nook.core.rtc.PathKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class QualityRingTest {
    @Test
    fun keepsTheLastSamplesOldestFirst() {
        val ring = QualityRing(capacity = 3)
        assertNull(ring.latest())
        (1L..5L).forEach { ring.add(QualitySample(atMillis = it)) }
        assertEquals(listOf(3L, 4L, 5L), ring.snapshot().map { it.atMillis })
        assertEquals(5L, ring.latest()?.atMillis)
        assertEquals(3, ring.size)
        ring.clear()
        assertEquals(emptyList<QualitySample>(), ring.snapshot())
    }

    @Test
    fun capacityIsBounded() {
        assertThrows(IllegalArgumentException::class.java) { QualityRing(0) }
        assertThrows(IllegalArgumentException::class.java) { QualityRing(QualityRing.MAX_CAPACITY + 1) }
    }
}

class CodecRankingTest {
    private val all = VideoCodec.entries.toSet()
    private val hardware = CodecSupport(hardwareEncode = true, hardwareDecode = true)
    private val decodeOnly = CodecSupport(hardwareEncode = false, hardwareDecode = true)

    @Test
    fun theBestCodecBothRunInHardwareComesFirst() {
        val both = mapOf(VideoCodec.Av1 to hardware, VideoCodec.Vp9 to hardware)
        assertEquals(listOf(VideoCodec.Av1, VideoCodec.Vp9, VideoCodec.Vp8), CodecRanking.rank(all, both, both))
        val vp9 = mapOf(VideoCodec.Av1 to decodeOnly, VideoCodec.Vp9 to hardware)
        assertEquals(listOf(VideoCodec.Vp9, VideoCodec.Vp8, VideoCodec.Av1), CodecRanking.rank(all, both, vp9))
    }

    @Test
    fun anUnknownPartnerGetsVp8First() {
        val local = mapOf(VideoCodec.Av1 to hardware, VideoCodec.Vp9 to hardware)
        assertEquals(listOf(VideoCodec.Vp8, VideoCodec.Vp9, VideoCodec.Av1), CodecRanking.rank(all, local, null))
    }

    @Test
    fun onlyAvailableCodecsAndNeverH264() {
        assertEquals(listOf(VideoCodec.Vp8), CodecRanking.rank(setOf(VideoCodec.Vp8), emptyMap(), null))
        assertNull(VideoCodec.ofMime("video/H264"))
        assertNull(VideoCodec.ofName("h264"))
        assertEquals(VideoCodec.Vp9, VideoCodec.ofMime("VIDEO/vp9"))
        assertEquals(VideoCodec.Av1, VideoCodec.ofName("av1"))
    }

    @Test
    fun hardwareSupportRoundTripsThroughCapabilityBitsAndOldVersionsMeanSoftware() {
        val local = mapOf(VideoCodec.Av1 to decodeOnly, VideoCodec.Vp9 to hardware, VideoCodec.Vp8 to hardware)
        val features = CodecFeatures.encode(local)
        assertEquals(CodecFeatures.VP9_HARDWARE, features)
        val partner = CodecFeatures.decode(features or (1L shl 31)) // An unknown later bit is ignored.
        assertEquals(listOf(VideoCodec.Vp9, VideoCodec.Vp8, VideoCodec.Av1), CodecRanking.rank(all, local, partner))
        assertEquals(listOf(VideoCodec.Vp8, VideoCodec.Vp9, VideoCodec.Av1), CodecRanking.rank(all, local, CodecFeatures.decode(0)))
    }
}

class StatsReaderTest {
    private fun report(vararg entries: Pair<String, StatEntry>) = mapOf(*entries)

    private fun entry(type: String, vararg members: Pair<String, Any?>) = StatEntry(type, mapOf(*members))

    private fun call(bytesSent: Long, packetsLost: Long, packetsReceived: Long, concealed: Long, samples: Long) =
        report(
            "T" to entry("transport", "selectedCandidatePairId" to "P"),
            "P" to entry(
                "candidate-pair",
                "currentRoundTripTime" to 0.08,
                "availableOutgoingBitrate" to 2_500_000.0,
                "localCandidateId" to "L",
                "remoteCandidateId" to "R",
            ),
            "L" to entry("local-candidate", "candidateType" to "srflx", "address" to "203.0.113.7"),
            "R" to entry("remote-candidate", "candidateType" to "relay", "address" to "198.51.100.9"),
            "VO" to entry(
                "outbound-rtp",
                "kind" to "video",
                "bytesSent" to bytesSent,
                "frameWidth" to 1280L,
                "frameHeight" to 720L,
                "framesPerSecond" to 30.0,
                "qualityLimitationReason" to "bandwidth",
                "codecId" to "C1",
            ),
            "AI" to entry(
                "inbound-rtp",
                "kind" to "audio",
                "packetsLost" to packetsLost,
                "packetsReceived" to packetsReceived,
                "jitter" to 0.012,
                "concealedSamples" to concealed,
                "totalSamplesReceived" to samples,
                "codecId" to "C2",
            ),
            "RI" to entry("remote-inbound-rtp", "fractionLost" to 0.03, "roundTripTime" to 0.09),
            "C1" to entry("codec", "mimeType" to "video/VP8"),
            "C2" to entry("codec", "mimeType" to "audio/opus"),
        )

    @Test
    fun readsRatesFromTwoReports() {
        val reader = StatsReader()
        val first = reader.read(1_000, call(bytesSent = 0, packetsLost = 0, packetsReceived = 0, 0, 0))
        assertNull(first.sentBps) // No rate from a single report.
        assertEquals(80, first.roundTripMs)
        assertEquals(2_500_000, first.availableOutgoingBps)
        val second = reader.read(2_000, call(bytesSent = 250_000, packetsLost = 5, packetsReceived = 95, 480, 48_000))
        assertEquals(2_000_000, second.sentBps)
        assertEquals(0.05, second.incomingLoss!!, 1e-9)
        assertEquals(0.01, second.concealmentRatio!!, 1e-9)
        assertEquals(0.03, second.outgoingLoss!!, 1e-9)
        assertEquals(12, second.jitterMs)
        assertEquals(1280, second.sentWidth)
        assertEquals("bandwidth", second.limitation)
        assertEquals("vp8", second.videoCodec)
        assertEquals("opus", second.audioCodec)
        assertEquals(PathKind.Relayed, second.path)
    }

    @Test
    fun countersThatGoBackwardsGiveNoRate() {
        val reader = StatsReader()
        reader.read(1_000, call(bytesSent = 500_000, packetsLost = 9, packetsReceived = 90, 0, 0))
        val after = reader.read(2_000, call(bytesSent = 100, packetsLost = 0, packetsReceived = 10, 0, 0))
        assertNull(after.sentBps)
        assertNull(after.incomingLoss)
    }

    @Test
    fun anyReportIsReadWithoutThrowing() {
        val random = Random(SEED)
        val types = listOf("transport", "candidate-pair", "outbound-rtp", "inbound-rtp", "remote-inbound-rtp", "codec")
        val keys = listOf(
            "kind", "bytesSent", "packetsLost", "fractionLost", "currentRoundTripTime", "codecId", "mimeType",
            "selectedCandidatePairId", "localCandidateId", "candidateType", "framesEncoded", "totalEncodeTime",
        )
        val values = listOf<Any?>(
            null, "video", "audio", "P", "C", -1L, Double.NaN, Double.POSITIVE_INFINITY, 1e300, 0, Long.MAX_VALUE,
            listOf(1), "video/H264",
        )
        val reader = StatsReader()
        repeat(RUNS) { index ->
            val report = (0 until random.nextInt(8)).associate { id ->
                val members = (0 until random.nextInt(6)).associate { keys.random(random) to values.random(random) }
                listOf("P", "C", "T$id").random(random) to StatEntry(types.random(random), members)
            }
            val sample = reader.read(index * 1_000L, report)
            sample.sentBps?.let { assert(it >= 0) }
            sample.outgoingLoss?.let { assert(it in 0.0..1.0) }
            sample.incomingLoss?.let { assert(it in 0.0..1.0) }
            sample.concealmentRatio?.let { assert(it >= 0.0) }
        }
    }

    private companion object {
        const val SEED = 7
        const val RUNS = 5_000
    }
}

class ConnectionTestTest {
    private fun samples(mbps: Double?, rtt: Int?, loss: Double?, count: Int = 10) = (1..count).map {
        QualitySample(
            atMillis = it * 1_000L,
            availableOutgoingBps = mbps?.let { value -> (value * 1_000_000).toInt() },
            roundTripMs = rtt,
            outgoingLoss = loss,
            incomingLoss = loss?.div(2),
        )
    }

    @Test
    fun verdictsFollowTheTargets() {
        assertEquals(Verdict.Excellent, ConnectionTest.judge(samples(6.0, 60, 0.0)).verdict)
        assertEquals(VideoPreset.MaxQuality, ConnectionTest.judge(samples(6.0, 60, 0.0)).preset)
        assertEquals(Verdict.Good, ConnectionTest.judge(samples(2.0, 60, 0.0)).verdict)
        assertEquals(Verdict.Good, ConnectionTest.judge(samples(6.0, 200, 0.0)).verdict)
        assertEquals(Verdict.Fair, ConnectionTest.judge(samples(1.0, 60, 0.0)).verdict)
        assertEquals(Verdict.Poor, ConnectionTest.judge(samples(0.3, 60, 0.0)).verdict)
        val lossy = ConnectionTest.judge(samples(6.0, 60, 0.2))
        assertEquals(Verdict.Poor, lossy.verdict)
        assertEquals(VideoPreset.DataSaver, lossy.preset)
        assertEquals(AudioProfile.DataSaver, lossy.audio)
    }

    @Test
    fun tooFewSamplesAreUnknownAndTheWindowIsTenSeconds() {
        assertEquals(Verdict.Unknown, ConnectionTest.judge(samples(6.0, 60, 0.0, count = 4)).verdict)
        assertEquals(Verdict.Unknown, ConnectionTest.judge(samples(null, null, null)).verdict)
        assertEquals(Verdict.Unknown, ConnectionTest.judge(emptyList()).verdict)
        val all = samples(6.0, 60, 0.0, count = 30)
        assertEquals((6..15).map { it * 1_000L }, ConnectionTest.window(all, 5_000).map { it.atMillis })
    }

    @Test
    fun mediansIgnoreASingleSpike() {
        val spiky = samples(6.0, 60, 0.0).toMutableList()
        spiky[3] = spiky[3].copy(roundTripMs = 5_000, availableOutgoingBps = 10_000)
        val report = ConnectionTest.judge(spiky)
        assertEquals(Verdict.Excellent, report.verdict)
        assertEquals(60, report.roundTripMs)
    }
}
