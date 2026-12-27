package nook.core.rtc.quality

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

/** ADR-123, FR-QUAL-10: the per-device audio processing list is total, bounded and chooses hardware only by name. */
class AudioProcessingListTest {
    private val both = HardwareEffects(echo = true, noise = true)

    private fun valid(text: String): AudioProcessingList {
        val parsed = AudioProcessingList.parse(text)
        assertTrue("$parsed", parsed is AudioListParse.Valid)
        return (parsed as AudioListParse.Valid).list
    }

    private fun invalid(text: String): AudioListParse.Invalid {
        val parsed = AudioProcessingList.parse(text)
        assertTrue("$parsed", parsed is AudioListParse.Invalid)
        return parsed as AudioListParse.Invalid
    }

    private fun line(vararg cells: String) = cells.joinToString("\t")

    private val list = valid(
        listOf(
            "# comment",
            "",
            line("Acme", "Phone 1", "26", "30", "hardware", "hardware", "software", "lab 2026-12, docs/perf/x.md"),
            line("acme", "PHONE 1", "31", "*", "software", "hardware", "software", "lab 2026-12, docs/perf/x.md"),
            line("Acme", "*", "26", "*", "hardware", "software", "hardware", "lab 2026-12, docs/perf/y.md"),
        ).joinToString("\n"),
    )

    @Test
    fun anUnlistedPhoneGetsTheSoftwareDefault() {
        assertEquals(AudioProcessing.SOFTWARE, list.select(DeviceModel("Other", "Phone 1", 30), both))
        assertEquals(AudioProcessing.SOFTWARE, AudioProcessingList.EMPTY.select(DeviceModel("Acme", "x", 30), both))
    }

    @Test
    fun theExactModelAndItsSdkRangeWinOverTheManufacturerWildcard() {
        val old = list.select(DeviceModel(" ACME ", "phone 1", 28), both)
        assertEquals(AudioProcessing(AudioPath.Hardware, AudioPath.Hardware, AudioPath.Software, listed = true), old)
        val new = list.select(DeviceModel("Acme", "Phone 1", 35), both)
        assertEquals(AudioProcessing(AudioPath.Software, AudioPath.Hardware, AudioPath.Software, listed = true), new)
        val other = list.select(DeviceModel("Acme", "Phone 2", 33), both)
        assertEquals(AudioPath.Hardware, other.echo)
        assertEquals(AudioPath.Software, other.noise)
        // An SDK below every range of the model falls back to the wildcard, then to the default.
        assertEquals(AudioProcessing.SOFTWARE, list.select(DeviceModel("Acme", "Phone 1", 25), both))
    }

    @Test
    fun hardwareIsUsedOnlyWhenThePlatformOffersItAndGainIsAlwaysSoftware() {
        val none = list.select(DeviceModel("Acme", "Phone 1", 28), HardwareEffects(echo = false, noise = false))
        assertEquals(AudioProcessing(AudioPath.Software, AudioPath.Software, AudioPath.Software, listed = true), none)
        // The wildcard line asks for hardware gain: the library has no such switch, so it stays software.
        assertEquals(AudioPath.Software, list.select(DeviceModel("Acme", "Phone 9", 30), both).gain)
    }

    @Test
    fun malformedLinesAreRefusedWithTheirLine() {
        val good = line("Acme", "P", "26", "*", "software", "software", "software", "lab")
        assertEquals(AudioListError.Columns, invalid("$good\nAcme\tP\t26").error)
        assertEquals(2, invalid("$good\nAcme\tP\t26").line)
        val cases = mapOf(
            line("", "P", "26", "*", "software", "software", "software", "lab") to AudioListError.Field,
            line("*", "P", "26", "*", "software", "software", "software", "lab") to AudioListError.Field,
            line("Acme", "P", "26", "*", "software", "software", "software", " ") to AudioListError.Field,
            line("Acme", "P\u0007", "26", "*", "software", "software", "software", "lab") to AudioListError.Field,
            line("Acme", "x".repeat(65), "26", "*", "software", "software", "software", "lab") to AudioListError.Field,
            line("Acme", "P", "*", "*", "software", "software", "software", "lab") to AudioListError.Sdk,
            line("Acme", "P", "0", "*", "software", "software", "software", "lab") to AudioListError.Sdk,
            line("Acme", "P", "30", "26", "software", "software", "software", "lab") to AudioListError.Sdk,
            line("Acme", "P", "-1", "26", "software", "software", "software", "lab") to AudioListError.Sdk,
            line("Acme", "P", "99999", "*", "software", "software", "software", "lab") to AudioListError.Sdk,
            line("Acme", "P", "26", "*", "Hardware", "software", "software", "lab") to AudioListError.Path,
            line("Acme", "P", "26", "*", "software", "on", "software", "lab") to AudioListError.Path,
        )
        cases.forEach { (text, error) -> assertEquals(text, error, invalid(text).error) }
    }

    @Test
    fun overlappingRangesForOneModelAreRefused() {
        val text = listOf(
            line("Acme", "P", "26", "30", "software", "software", "software", "lab"),
            line("ACME", "p", "30", "*", "software", "software", "software", "lab"),
        ).joinToString("\n")
        assertEquals(AudioListError.Overlap, invalid(text).error)
        // The same range for the wildcard and for a model is not an overlap: the model wins.
        valid(
            listOf(
                line("Acme", "P", "26", "*", "software", "software", "software", "lab"),
                line("Acme", "*", "26", "*", "hardware", "software", "software", "lab"),
            ).joinToString("\n"),
        )
    }

    @Test
    fun theListIsBounded() {
        assertEquals(AudioListError.TooLarge, invalid("#".repeat(AudioProcessingList.MAX_CHARS + 1)).error)
        val many = (0..AudioProcessingList.MAX_ENTRIES).joinToString("\n") { index ->
            line("Acme", "P$index", "26", "*", "software", "software", "software", "lab")
        }
        assertEquals(AudioListError.TooManyEntries, invalid(many).error)
        val most = (1..AudioProcessingList.MAX_ENTRIES).joinToString("\n") { index ->
            line("Acme", "P$index", "26", "*", "software", "software", "software", "lab")
        }
        assertEquals(AudioProcessingList.MAX_ENTRIES, valid(most).size)
    }

    /** Totality: random text, random cells and CRLF never throw; each yields a value or a typed refusal. */
    @Test
    fun anyTextParsesToAValueOrATypedError() {
        val random = Random(SEED)
        val alphabet = "\t\n\r#*0123456789 aAhardwaresoft\u0000\u00e9-"
        repeat(RUNS) {
            val text = String(CharArray(random.nextInt(0, 400)) { alphabet[random.nextInt(alphabet.length)] })
            val parsed = AudioProcessingList.parse(text)
            if (parsed is AudioListParse.Valid) {
                parsed.list.select(DeviceModel("a", "a", random.nextInt(0, 40)), both)
            }
        }
        val crlf = line("Acme", "P", "26", "*", "hardware", "software", "software", "lab") + "\r\n"
        assertEquals(AudioPath.Hardware, valid(crlf).select(DeviceModel("acme", "p", 30), both).echo)
    }

    /** The bundled list (core:assets, licensed in assets/LICENSES.tsv) parses; no phone has passed the lab yet. */
    @Test
    fun theBundledListParses() {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        val root = requireNotNull(dir) { "repository root" }
        val file = File(root, "core/assets/src/main/assets/${AudioProcessingList.ASSET}")
        val bundled = valid(file.readText(Charsets.UTF_8))
        assertEquals(0, bundled.size)
        assertEquals(AudioProcessing.SOFTWARE, bundled.select(DeviceModel("Google", "Pixel 8", 35), both))
    }

    private companion object {
        const val SEED = 123
        const val RUNS = 2_000
    }
}
