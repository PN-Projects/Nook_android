package nook.core.rtc.quality

import java.util.Locale

/** Where one voice clean-up step runs (CALL_QUALITY.md section 3.1). */
enum class AudioPath { Hardware, Software }

/**
 * Which echo canceller, noise suppressor and gain control a call uses (CALL_QUALITY.md section 3.1, FR-QUAL-10,
 * ADR-123). [listed]: this phone matched an entry of the bundled list; otherwise every step is [AudioPath.Software],
 * the safe default (WebRTC's own processing, the same on every phone).
 */
data class AudioProcessing(
    val echo: AudioPath,
    val noise: AudioPath,
    val gain: AudioPath,
    val listed: Boolean,
) {
    companion object {
        /** The default: WebRTC's software path for all three. */
        val SOFTWARE = AudioProcessing(AudioPath.Software, AudioPath.Software, AudioPath.Software, listed = false)
    }
}

/**
 * The phone as the platform names it (Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT). Read only to choose
 * the audio path; never sent, stored or logged.
 */
data class DeviceModel(val manufacturer: String, val model: String, val sdk: Int)

/** Whether the platform offers a hardware echo canceller and noise suppressor on this phone at all. */
data class HardwareEffects(val echo: Boolean, val noise: Boolean)

/** One validated line of the list: a manufacturer, a model (or every model) and an SDK range. */
class AudioListEntry internal constructor(
    val manufacturer: String,
    val model: String?,
    val minSdk: Int,
    val maxSdk: Int,
    val echo: AudioPath,
    val noise: AudioPath,
    val gain: AudioPath,
) {
    override fun toString(): String = "AudioListEntry($manufacturer, ${model ?: "*"}, $minSdk..$maxSdk)"
}

/** Why a list was refused. */
enum class AudioListError { TooLarge, TooManyEntries, Columns, Field, Sdk, Path, Overlap }

/** The result of [AudioProcessingList.parse]: a list, or the first problem and its 1-based line. */
sealed interface AudioListParse {
    data class Valid(val list: AudioProcessingList) : AudioListParse

    data class Invalid(val error: AudioListError, val line: Int) : AudioListParse
}

/**
 * The bundled per-device audio processing list (CALL_QUALITY.md section 3.1, FR-QUAL-10, ADR-123), from
 * core:assets `calls/audio_processing.tsv` (licensed in assets/LICENSES.tsv).
 *
 * The format is tab separated, one entry a line, `#` lines and blank lines ignored:
 * `manufacturer, model, min_sdk, max_sdk, echo, noise, gain, evidence`. Manufacturer and model are compared with
 * Build.MANUFACTURER and Build.MODEL ignoring case and surrounding spaces; model `*` is every model of that
 * manufacturer; max_sdk `*` has no upper bound. echo, noise and gain are `hardware` or `software`. evidence (the
 * lab result behind the line) is required and not kept.
 *
 * Selection ([select]): an entry for the exact model wins over a `*` entry; within one model the SDK ranges may not
 * overlap (refused at parse time), so at most one entry matches. A listed `hardware` is used only when the platform
 * offers that effect; gain is always software, because the pinned library has no hardware gain control switch.
 * An unlisted phone, or any refused list, gets [AudioProcessing.SOFTWARE].
 *
 * Parsing is total: any text yields [AudioListParse.Valid] or a typed [AudioListParse.Invalid], never an exception.
 * Bounded: at most [MAX_CHARS] characters, [MAX_ENTRIES] entries and [MAX_FIELD] characters a field. O(n log n) in
 * the entries to parse (the overlap check sorts each model's ranges), O(k) to select for k entries of one model.
 */
class AudioProcessingList private constructor(private val byModel: Map<String, List<AudioListEntry>>) {
    val size: Int get() = byModel.values.sumOf { it.size }

    /** The audio path for [device], given what its platform offers. */
    fun select(device: DeviceModel, available: HardwareEffects): AudioProcessing {
        val manufacturer = normalize(device.manufacturer)
        val entry = find(key(manufacturer, normalize(device.model)), device.sdk)
            ?: find(key(manufacturer, null), device.sdk)
            ?: return AudioProcessing.SOFTWARE
        return AudioProcessing(
            echo = choose(entry.echo, available.echo),
            noise = choose(entry.noise, available.noise),
            gain = AudioPath.Software,
            listed = true,
        )
    }

    private fun choose(listed: AudioPath, offered: Boolean): AudioPath =
        if (listed == AudioPath.Hardware && offered) AudioPath.Hardware else AudioPath.Software

    private fun find(key: String, sdk: Int): AudioListEntry? =
        byModel[key]?.firstOrNull { sdk >= it.minSdk && sdk <= it.maxSdk }

    companion object {
        /** The bundled list in core:assets. */
        const val ASSET = "calls/audio_processing.tsv"
        const val MAX_CHARS = 64 * 1024
        const val MAX_ENTRIES = 1_000
        const val MAX_FIELD = 64
        const val MAX_EVIDENCE = 200
        const val MIN_SDK = 1
        const val MAX_SDK = 1_000
        private const val COLUMNS = 8
        private const val COL_MANUFACTURER = 0
        private const val COL_MODEL = 1
        private const val COL_MIN_SDK = 2
        private const val COL_MAX_SDK = 3
        private const val COL_ECHO = 4
        private const val COL_NOISE = 5
        private const val COL_GAIN = 6
        private const val COL_EVIDENCE = 7
        private const val MAX_SDK_DIGITS = 4
        private const val WILDCARD = "*"

        val EMPTY = AudioProcessingList(emptyMap())

        /** Parses [text]; see the class for the format and bounds. */
        fun parse(text: String): AudioListParse {
            if (text.length > MAX_CHARS) return AudioListParse.Invalid(AudioListError.TooLarge, 0)
            val entries = HashMap<String, MutableList<AudioListEntry>>()
            var count = 0
            text.lineSequence().forEachIndexed { index, raw ->
                val line = raw.removeSuffix("\r")
                if (line.isBlank() || line.startsWith("#")) return@forEachIndexed
                if (++count > MAX_ENTRIES) return AudioListParse.Invalid(AudioListError.TooManyEntries, index + 1)
                when (val parsed = entry(line)) {
                    is LineResult.Bad -> return AudioListParse.Invalid(parsed.error, index + 1)
                    is LineResult.Good -> entries.getOrPut(key(parsed.entry.manufacturer, parsed.entry.model)) {
                        ArrayList()
                    }.add(parsed.entry)
                }
            }
            entries.values.forEach { list ->
                list.sortBy { it.minSdk }
                for (i in 1 until list.size) {
                    if (list[i].minSdk <= list[i - 1].maxSdk) return AudioListParse.Invalid(AudioListError.Overlap, 0)
                }
            }
            return AudioListParse.Valid(AudioProcessingList(entries))
        }

        private sealed interface LineResult {
            class Good(val entry: AudioListEntry) : LineResult

            class Bad(val error: AudioListError) : LineResult
        }

        @Suppress("ReturnCount") // One early refusal per field keeps the format readable.
        private fun entry(line: String): LineResult {
            val cells = line.split('\t')
            if (cells.size != COLUMNS) return LineResult.Bad(AudioListError.Columns)
            val manufacturer = field(cells[COL_MANUFACTURER]) ?: return LineResult.Bad(AudioListError.Field)
            val model = field(cells[COL_MODEL]) ?: return LineResult.Bad(AudioListError.Field)
            if (manufacturer == WILDCARD) return LineResult.Bad(AudioListError.Field)
            val minSdk = sdk(cells[COL_MIN_SDK], wildcard = false) ?: return LineResult.Bad(AudioListError.Sdk)
            val maxSdk = sdk(cells[COL_MAX_SDK], wildcard = true) ?: return LineResult.Bad(AudioListError.Sdk)
            if (minSdk > maxSdk) return LineResult.Bad(AudioListError.Sdk)
            val echo = path(cells[COL_ECHO]) ?: return LineResult.Bad(AudioListError.Path)
            val noise = path(cells[COL_NOISE]) ?: return LineResult.Bad(AudioListError.Path)
            val gain = path(cells[COL_GAIN]) ?: return LineResult.Bad(AudioListError.Path)
            val evidence = cells[COL_EVIDENCE].trim()
            if (evidence.isEmpty() || evidence.length > MAX_EVIDENCE || evidence.any(Char::isISOControl)) {
                return LineResult.Bad(AudioListError.Field)
            }
            val entry = AudioListEntry(
                manufacturer = manufacturer,
                model = model.takeUnless { it == WILDCARD },
                minSdk = minSdk,
                maxSdk = maxSdk,
                echo = echo,
                noise = noise,
                gain = gain,
            )
            return LineResult.Good(entry)
        }

        /** A non-empty, bounded field without control characters, normalized for comparison. */
        private fun field(cell: String): String? {
            val value = normalize(cell)
            return value.takeIf { it.isNotEmpty() && it.length <= MAX_FIELD && it.none(Char::isISOControl) }
        }

        private fun sdk(cell: String, wildcard: Boolean): Int? {
            val value = cell.trim()
            if (wildcard && value == WILDCARD) return MAX_SDK
            if (value.isEmpty() || value.length > MAX_SDK_DIGITS || !value.all { it in '0'..'9' }) return null
            return value.toInt().takeIf { it in MIN_SDK..MAX_SDK }
        }

        private fun path(cell: String): AudioPath? = when (cell.trim()) {
            "hardware" -> AudioPath.Hardware
            "software" -> AudioPath.Software
            else -> null
        }

        private fun normalize(value: String): String = value.trim().lowercase(Locale.ROOT)

        private fun key(manufacturer: String, model: String?): String = "$manufacturer\t${model ?: WILDCARD}"
    }
}
