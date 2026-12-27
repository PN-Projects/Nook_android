package nook.core.rtc.quality.lab

import nook.core.rtc.quality.ChaosProfile
import nook.core.rtc.quality.ChaosRun
import nook.core.rtc.quality.ChaosSecond
import nook.core.rtc.quality.Switches
import nook.core.rtc.quality.VideoStep
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Locale

/**
 * The objective-metric harness (CALL_QUALITY.md section 7, ADR-123), run by `./gradlew :core:rtc:callQualityMetrics`.
 * Skipped in the ordinary unit-test run; the task sets `nook.qualityReport` to docs/perf and this writes:
 * - docs/perf/call-quality-metrics.md, the report with its method and limits;
 * - docs/perf/call-quality/ladder.tsv, audio.tsv and chaos.tsv, the same numbers in a stable, tab-separated form.
 *
 * Everything is seeded, so the same code gives the same numbers on every machine. With `-Pnook.qualityRecordings=dir`
 * it also compares recordings in that folder: `name.ref.y4m` with `name.out.y4m`, `name.ref.wav` with `name.out.wav`.
 */
class CallQualityReport {
    @Test
    fun writeReport() {
        val out = System.getProperty(REPORT_PROPERTY)
        assumeTrue("set by the callQualityMetrics task", out != null)
        val perf = File(requireNotNull(out))
        val tables = File(perf, "call-quality").apply { mkdirs() }
        val ladder = ladderRows()
        val audio = audioRows()
        val chaos = chaosRows(ladder)
        val recordings = System.getProperty(RECORDINGS_PROPERTY)?.let { recordingRows(File(it)) }
        File(tables, "ladder.tsv").writeText(tsv(LADDER_HEADER, ladder.map { it.cells() }))
        File(tables, "audio.tsv").writeText(tsv(AUDIO_HEADER, audio.map { it.cells() }))
        File(tables, "chaos.tsv").writeText(tsv(CHAOS_HEADER, chaos.map { it.cells() }))
        File(perf, "call-quality-metrics.md").writeText(ReportText.markdown(ladder, audio, chaos, recordings))
    }

    // ---- Video: the ladder's resolution and frame rate alone, against the 1080p reference -------------------------

    class LadderRow(val step: VideoStep, val psnr: Double, val ssim: Double, val minSsim: Double) {
        fun cells() = listOf(step.name, "${step.width}x${step.height}@${step.fps}", f2(psnr), f4(ssim), f4(minSsim))
    }

    private fun ladderRows(): List<LadderRow> {
        val frames = (0..LADDER_FRAMES.max()).map { Fixtures.videoFrame(it) }
        return VideoStep.entries.filter { it != VideoStep.Paused }.map { step ->
            val pairs = LADDER_FRAMES.map { index -> frames[index] to Fixtures.throughLadder(frames, index, step) }
            val psnr = pairs.map { (a, b) -> VideoMetrics.psnr(a, b) }
            val ssim = pairs.map { (a, b) -> VideoMetrics.ssim(a, b) }
            LadderRow(step, psnr.average(), ssim.average(), ssim.min())
        }
    }

    // ---- Audio: loss, concealment, segmental SNR and the E-model ---------------------------------------------------

    class AudioRow(
        val lossPercent: Int,
        val burst: Double,
        val concealment: Concealment,
        val lostPercent: Double,
        val segSnr: Double,
        val mos: Double,
    ) {
        fun cells() = listOf("$lossPercent", f1(burst), concealment.name, f2(lostPercent), f2(segSnr), f2(mos))
    }

    private fun audioRows(): List<AudioRow> {
        val speech = Fixtures.speech(AUDIO_SECONDS)
        return AUDIO_LOSSES.flatMap { loss ->
            BURSTS.flatMap { burst ->
                Concealment.entries.map { concealment ->
                    val received = LossChannel.apply(speech, loss / PERCENT, concealment, AUDIO_SEED, burst)
                    val seg = AudioMetrics.segmentalSnr(speech, received.signal, Fixtures.FRAME_SAMPLES) ?: Double.NaN
                    val lost = received.lostFraction * PERCENT
                    val mos = EModel.mos(EModel.rating(lost, TARGET_ONE_WAY_MS, burstR = burst))
                    AudioRow(loss, burst, concealment, lost, seg, mos)
                }
            }
        }
    }

    // ---- Chaos: the adaptation over the chaos matrix ----

    /** One row of the chaos table: one column a parameter. */
    @Suppress("LongParameterList")
    class ChaosRow(
        val profile: ChaosProfile,
        val settled: VideoStep,
        val settledShare: Double,
        val changesPerMinute: Int,
        val flipsPerMinute: Int,
        val settledFlips: Int,
        val audioKbps: Int,
        val meanLossPercent: Double,
        val rungSsim: Double?,
        val mos: Double,
    ) {
        fun cells() = listOf(
            profile.name, settled.name, f2(settledShare), "$changesPerMinute", "$flipsPerMinute", "$settledFlips",
            "$audioKbps", f2(meanLossPercent), rungSsim?.let(::f4) ?: "-", f2(mos),
        )
    }

    private fun chaosRows(ladder: List<LadderRow>): List<ChaosRow> = ChaosProfile.entries.map { profile ->
        val traces = (0 until CHAOS_SEEDS).map { ChaosRun(profile, it).run(CHAOS_SECONDS) }
        val tail = traces.flatMap { it.takeLast(TAIL_SECONDS) }
        val settled = tail.groupingBy { it.target.videoStep }.eachCount().maxBy { it.value }.key
        val video = traces.map(Switches::video)
        val settledFlips = traces.indices.maxOf { index ->
            val flips = Switches.flips(video[index]).filter { it.second > profile.lastEvent + SETTLE_SECONDS }
            Switches.mostInWindow(flips, TEN_MINUTES)
        }
        val connected = tail.filter { it.sample?.roundTripMs != null }
        val loss = tail.map(ChaosSecond::trueLoss).average() * PERCENT
        val rtts = connected.mapNotNull { it.sample?.roundTripMs }.sorted()
        val rtt = if (rtts.isEmpty()) 0 else rtts[rtts.size / 2]
        ChaosRow(
            profile = profile,
            settled = settled,
            settledShare = tail.count { it.target.videoStep == settled }.toDouble() / tail.size,
            changesPerMinute = video.maxOf { Switches.mostInWindow(it, MINUTE) },
            flipsPerMinute = video.maxOf { Switches.mostInWindow(Switches.flips(it), MINUTE) },
            settledFlips = settledFlips,
            audioKbps = tail.map { it.target.audioBps }.sorted()[tail.size / 2] / KILO,
            meanLossPercent = loss,
            rungSsim = ladder.firstOrNull { it.step == settled }?.ssim,
            mos = EModel.mos(EModel.rating(loss.coerceIn(0.0, PERCENT), rtt / 2.0 + DEVICE_AND_BUFFER_MS)),
        )
    }

    // ---- Recordings ----

    class RecordingRow(val name: String, val kind: String, val result: String)

    private fun recordingRows(dir: File): List<RecordingRow> {
        val files = dir.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }.take(MAX_RECORDINGS)
        return files.filter { it.name.endsWith(".ref.y4m") || it.name.endsWith(".ref.wav") }.map { reference ->
            val name = reference.name.removeSuffix(".ref.y4m").removeSuffix(".ref.wav")
            val video = reference.name.endsWith(".y4m")
            val received = File(dir, "$name.out.${if (video) "y4m" else "wav"}")
            val result = when {
                !received.isFile -> "no matching .out file"
                reference.length() > MAX_RECORDING_BYTES || received.length() > MAX_RECORDING_BYTES -> "over 1 GiB"
                video -> compareVideo(reference.readBytes(), received.readBytes())
                else -> compareAudio(reference.readBytes(), received.readBytes())
            }
            RecordingRow(name, if (video) "video" else "audio", result)
        }
    }

    private fun compareVideo(reference: ByteArray, received: ByteArray): String {
        val a = MediaFiles.y4m(reference)
        val b = MediaFiles.y4m(received)
        if (a !is MediaParse.Ok) return "reference refused: ${(a as MediaParse.Refused).error}"
        if (b !is MediaParse.Ok) return "received refused: ${(b as MediaParse.Refused).error}"
        val pairs = a.value.zip(b.value).filter { (x, y) -> x.width == y.width && x.height == y.height }
        if (pairs.isEmpty()) return "no frames of matching size"
        val psnr = pairs.map { (x, y) -> VideoMetrics.psnr(x, y) }.average()
        val ssim = pairs.map { (x, y) -> VideoMetrics.ssim(x, y) }
        return "${pairs.size} frames: PSNR ${f2(psnr)} dB, SSIM ${f4(ssim.average())} (min ${f4(ssim.min())})"
    }

    private fun compareAudio(reference: ByteArray, received: ByteArray): String {
        val a = MediaFiles.wav(reference)
        val b = MediaFiles.wav(received)
        if (a !is MediaParse.Ok) return "reference refused: ${(a as MediaParse.Refused).error}"
        if (b !is MediaParse.Ok) return "received refused: ${(b as MediaParse.Refused).error}"
        if (a.value.sampleRate != b.value.sampleRate) return "sample rates differ"
        val n = minOf(a.value.samples.size, b.value.samples.size)
        val frame = a.value.sampleRate * Fixtures.FRAME_MS / MILLIS
        val seg = AudioMetrics.segmentalSnr(a.value.samples.copyOf(n), b.value.samples.copyOf(n), frame)
        return seg?.let { "segmental SNR ${f2(it)} dB over ${n / a.value.sampleRate} s (not time-aligned here)" }
            ?: "no speech frames"
    }

    companion object {
        const val REPORT_PROPERTY = "nook.qualityReport"
        const val RECORDINGS_PROPERTY = "nook.qualityRecordings"
        val LADDER_FRAMES = listOf(1, 2, 3, 6)
        val AUDIO_LOSSES = listOf(0, 1, 2, 5, 10, 20)
        val BURSTS = listOf(1.0, 3.0)
        const val AUDIO_SECONDS = 60
        const val AUDIO_SEED = 11
        const val CHAOS_SEEDS = 24
        const val CHAOS_SECONDS = 900
        const val TAIL_SECONDS = 180
        const val SETTLE_SECONDS = 240
        const val MINUTE = 60
        const val TEN_MINUTES = 600

        /** Section 1's median mouth-to-ear target, used as the delay for the loss table's MOS. */
        const val TARGET_ONE_WAY_MS = 250.0

        /** Capture, encode, jitter buffer, decode and playout on top of half the round trip: an assumption. */
        const val DEVICE_AND_BUFFER_MS = 150.0
        const val PERCENT = 100.0
        const val KILO = 1_000
        const val MILLIS = 1_000
        const val MAX_RECORDINGS = 200
        const val MAX_RECORDING_BYTES = 1L shl 30

        val LADDER_HEADER = listOf("step", "format", "psnr_db", "ssim_mean", "ssim_min")
        val AUDIO_HEADER =
            listOf("loss_percent", "mean_burst_frames", "concealment", "lost_percent", "segsnr_db", "emodel_mos")
        val CHAOS_HEADER = listOf(
            "profile", "settled_step", "settled_share", "max_video_changes_per_min", "max_flips_per_min",
            "max_settled_flips_per_10min", "median_audio_kbps", "mean_loss_percent", "settled_step_ssim", "emodel_mos",
        )

        fun tsv(header: List<String>, rows: List<List<String>>): String =
            (listOf(header) + rows).joinToString("\n", postfix = "\n") { it.joinToString("\t") }

        fun f1(value: Double) = String.format(Locale.ROOT, "%.1f", value)

        fun f2(value: Double) = String.format(Locale.ROOT, "%.2f", value)

        fun f4(value: Double) = String.format(Locale.ROOT, "%.4f", value)
    }
}
