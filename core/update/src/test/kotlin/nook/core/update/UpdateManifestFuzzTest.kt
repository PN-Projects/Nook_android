package nook.core.update

import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Mutation fuzzer for the update manifest parser (ADR-057; TESTING_STRATEGY.md section 1 item 3), in the style of
 * ProtocolFuzzTest. Seeds are valid CI manifests; mutations delete, insert, duplicate, swap and truncate at the
 * character and line level, with an alphabet biased towards the format's separators, digits and unsafe Unicode.
 * Every input must give a value or PLATFORM_UPDATE_CHECK_FAILED within the time bound, and every accepted manifest
 * must satisfy the invariants the updater relies on.
 *
 * Budget: `-Pnook.fuzzSeconds=N` (default 3 seconds); the seed is printed so a failure reproduces.
 */
class UpdateManifestFuzzTest {
    private val seconds = System.getProperty("nook.fuzzSeconds")?.toLongOrNull() ?: DEFAULT_SECONDS
    private val seed = System.getProperty("nook.fuzzSeed")?.toLongOrNull() ?: System.nanoTime()
    private val hash = "ab".repeat(32)

    private val corpus = listOf(
        "format=nook-update/1\nversion=0.1.3\napk=universal Nook-0.1.3-universal.apk 10704987 $hash\n" +
            "note=Faster pairing\n",
        "\r\nformat=nook-update/1\r\nversion=v2.13.7\r\napk=arm64-v8a Nook-2.13.7-arm64-v8a.apk 1 $hash\r\n" +
            "apk=x86_64 Nook-2.13.7-x86_64.apk 99 $hash\r\nfuture=field\r\nnote=a\r\nnote=b\r\n",
        "format=nook-update/1\nversion=0.0.1\napk=universal Nook-0.0.1-universal.apk 268435456 $hash\n" +
            (1..12).joinToString("") { "note=note $it\n" },
    )

    @Test
    fun `the manifest parser survives mutation and accepts only well-formed manifests`() {
        corpus.forEach { assertTrue(UpdateManifestParser.parse(it, ARTIFACT) is Outcome.Success) }
        val random = Random(seed)
        val deadline = System.nanoTime() + seconds * NANOS_PER_SECOND
        var executions = 0L
        do {
            val input = mutate(corpus[random.nextInt(corpus.size)], random)
            val started = System.nanoTime()
            val outcome = try {
                UpdateManifestParser.parse(input, ARTIFACT)
            } catch (thrown: Throwable) {
                throw AssertionError("parser threw on ${input.length} chars (seed $seed): $thrown", thrown)
            }
            val elapsedMillis = (System.nanoTime() - started) / NANOS_PER_MILLI
            assertTrue("took ${elapsedMillis}ms on one input (seed $seed)", elapsedMillis < MAX_MILLIS_PER_INPUT)
            when (outcome) {
                is Outcome.Failure ->
                    assertEquals("seed $seed", ErrorCode.PLATFORM_UPDATE_CHECK_FAILED, outcome.error.code)
                is Outcome.Success -> checkInvariants(outcome.value)
            }
            executions++
        } while (System.nanoTime() < deadline)
        println("fuzz[update-manifest] seed=$seed executions=$executions")
    }

    private fun checkInvariants(m: UpdateManifest) {
        val context = "seed $seed"
        assertTrue(context, m.apks.isNotEmpty() && m.apks.size <= UpdateManifestParser.MAX_APKS)
        assertEquals(context, m.apks.size, m.apks.distinctBy { it.abi }.size)
        m.apks.forEach { apk ->
            assertEquals(context, "$ARTIFACT-${m.version}-${apk.abi}.apk", apk.fileName)
            assertTrue(context, apk.fileName.none { it == '/' || it == '\\' } && !apk.fileName.contains(".."))
            assertTrue(context, apk.sizeBytes in 1..UpdateManifestParser.MAX_APK_BYTES)
            assertTrue(context, SHA256.matches(apk.sha256))
        }
        assertTrue(context, m.notes.size <= UpdateManifestParser.MAX_NOTES)
        m.notes.forEach { note ->
            assertTrue(context, note.isNotBlank() && note.length <= UpdateManifestParser.MAX_NOTE_CHARS)
            assertTrue(context, note.codePoints().noneMatch { Character.getType(it).toByte() in UNSAFE })
        }
    }

    private fun mutate(seed: String, random: Random): String {
        var s = seed
        repeat(1 + random.nextInt(MAX_MUTATIONS)) {
            s = when (random.nextInt(OPERATIONS)) {
                0 -> s.deleteRange(random)
                1 -> s.insertAt(random, randomText(random))
                2 -> s.duplicateLine(random)
                3 -> s.swapLines(random)
                4 -> s.take(random.nextInt(s.length + 1))
                5 -> s.replaceChar(random)
                else -> s + randomText(random)
            }
            if (s.length > MAX_INPUT) s = s.take(MAX_INPUT)
        }
        return s
    }

    private fun String.deleteRange(random: Random): String {
        if (isEmpty()) return this
        val start = random.nextInt(length)
        return removeRange(start, minOf(length, start + 1 + random.nextInt(MAX_SPAN)))
    }

    private fun String.insertAt(random: Random, text: String): String {
        val at = random.nextInt(length + 1)
        return substring(0, at) + text + substring(at)
    }

    private fun String.replaceChar(random: Random): String {
        if (isEmpty()) return this
        val at = random.nextInt(length)
        return substring(0, at) + randomText(random, 1) + substring(at + 1)
    }

    private fun String.duplicateLine(random: Random): String {
        val lines = split('\n')
        val i = random.nextInt(lines.size)
        return (lines.take(i + 1) + lines[i] + lines.drop(i + 1)).joinToString("\n")
    }

    private fun String.swapLines(random: Random): String {
        val lines = split('\n').toMutableList()
        val a = random.nextInt(lines.size)
        val b = random.nextInt(lines.size)
        lines[a] = lines[b].also { lines[b] = lines[a] }
        return lines.joinToString("\n")
    }

    private fun randomText(random: Random, max: Int = MAX_SPAN): String =
        buildString { repeat(1 + random.nextInt(max)) { append(ALPHABET[random.nextInt(ALPHABET.size)]) } }

    private companion object {
        const val ARTIFACT = "Nook"
        const val DEFAULT_SECONDS = 3L
        const val NANOS_PER_SECOND = 1_000_000_000L
        const val NANOS_PER_MILLI = 1_000_000L
        const val MAX_MILLIS_PER_INPUT = 250L
        const val MAX_INPUT = 32 * 1024
        const val MAX_MUTATIONS = 6
        const val MAX_SPAN = 24
        const val OPERATIONS = 7
        val SHA256 = Regex("[0-9a-f]{64}")
        val UNSAFE = setOf(
            Character.CONTROL,
            Character.FORMAT,
            Character.LINE_SEPARATOR,
            Character.PARAGRAPH_SEPARATOR,
            Character.SURROGATE,
            Character.PRIVATE_USE,
        )
        val ALPHABET: List<String> = listOf(
            "=", "\n", "\r", " ", ".", "-", "/", "\\", "0", "1", "9", "99", "100", "a", "f", "v", "apk=", "note=",
            "version=", "format=", "nook-update/1", "Nook", "universal", "0.1.3", "\u0000", "\t", "\u202E", "\u200B",
            "\uFEFF", "\u2028", "\uD800", "\uDB40\uDC41", "\u0669", "é", "😀", "..", "%2e",
        )
    }
}
