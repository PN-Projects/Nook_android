package nook.core.update

import io.kotest.property.Arb
import io.kotest.property.arbitrary.int
import io.kotest.property.arbitrary.string
import io.kotest.property.checkAll
import kotlinx.coroutines.test.runTest
import nook.core.common.error.ErrorCode
import nook.core.common.result.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI

class UpdateRulesTest {
    private val hash = "ab".repeat(32)

    private fun manifest(vararg lines: String) = (listOf("format=nook-update/1") + lines).joinToString("\n")

    private fun parse(text: String) = UpdateManifestParser.parse(text, "Nook")

    // ------------------------------------------------------------------------------------------------ versions

    @Test
    fun `versions parse with or without v and give increasing codes`() {
        assertEquals(ReleaseVersion(0, 1, 0), ReleaseVersion.parse("0.1.0"))
        assertEquals(ReleaseVersion(1, 4, 2), ReleaseVersion.parse("v1.4.2"))
        assertEquals(100, ReleaseVersion(0, 1, 0).versionCode)
        assertEquals(21_307, ReleaseVersion(2, 13, 7).versionCode)
        assertTrue(ReleaseVersion(1, 99, 99) < ReleaseVersion(2, 0, 0))
        listOf(
            "", "1.2", "1.2.3.4", "1.2.3-rc1", "-1.2.3", "1.100.0", "1.0.100", "99999.0.0", " 1.2.3", "v",
            "0.1.\u0669", "\uFF10.1.0",
        )
            .forEach { assertNull(it, ReleaseVersion.parse(it)) }
    }

    @Test
    fun `version code order equals semantic order (property)`() = runTest {
        val part = Arb.int(0..99)
        checkAll(Arb.int(0..50), part, part, Arb.int(0..50), part, part) { a, b, c, x, y, z ->
            val left = ReleaseVersion(a, b, c)
            val right = ReleaseVersion(x, y, z)
            val semantic = compareValuesBy(left, right, { it.major }, { it.minor }, { it.patch })
            assertEquals(semantic.coerceIn(-1, 1), left.versionCode.compareTo(right.versionCode).coerceIn(-1, 1))
        }
    }

    // ------------------------------------------------------------------------------------------------ manifest

    @Test
    fun `a CI manifest parses`() {
        val text = manifest(
            "version=0.1.3",
            "apk=universal Nook-0.1.3-universal.apk 10704987 $hash",
            "apk=arm64-v8a Nook-0.1.3-arm64-v8a.apk 9000000 ${"cd".repeat(32)}",
            "note=Pairing says when the phone is offline",
            "",
        )
        val m = (parse(text) as Outcome.Success).value
        assertEquals(ReleaseVersion(0, 1, 3), m.version)
        assertEquals(2, m.apks.size)
        assertEquals(listOf("Pairing says when the phone is offline"), m.notes)
        assertEquals("arm64-v8a", m.pickApk(listOf("arm64-v8a", "armeabi-v7a"))?.abi)
        assertEquals("universal", m.pickApk(listOf("x86_64"))?.abi)
    }

    @Test
    fun `windows line endings, unknown keys and leading blank lines are accepted`() {
        val apk = "apk=universal Nook-1.0.0-universal.apk 5 $hash"
        val text = "\r\n" + manifest("version=1.0.0", "future=field", "no equals sign", apk).replace("\n", "\r\n")
        assertTrue(parse(text).isSuccess)
    }

    @Test
    fun `malformed manifests are refused with a typed error`() {
        val apk = "apk=universal Nook-0.1.3-universal.apk 10 $hash"
        val bad = listOf(
            "" to "empty",
            "<html>Not Found</html>" to "not a manifest",
            "format=nook-update/2\nversion=0.1.3\n$apk" to "unknown format",
            manifest("version=0.1.3") to "no apk",
            manifest(apk) to "no version",
            manifest("version=0.1.3", "version=0.1.4", apk) to "two versions",
            manifest("version=0.1.3", "format=nook-update/1", apk) to "format twice",
            manifest("version=0.1.3-rc", apk) to "suffix",
            manifest("version=0.1.3", "apk=universal Nook-0.1.4-universal.apk 10 $hash") to "other version in name",
            manifest("version=0.1.3", "apk=universal ../Nook-0.1.3-universal.apk 10 $hash") to "path",
            manifest("version=0.1.3", "apk=universal Evil-0.1.3-universal.apk 10 $hash") to "other artifact",
            manifest("version=0.1.3", "apk=universal Nook-0.1.3-universal.apk 0 $hash") to "zero size",
            manifest("version=0.1.3", "apk=universal Nook-0.1.3-universal.apk 999999999999 $hash") to "huge",
            manifest("version=0.1.3", "apk=universal Nook-0.1.3-universal.apk 10 ${hash.uppercase()}") to "uppercase",
            manifest("version=0.1.3", "apk=universal Nook-0.1.3-universal.apk 10 ${hash.drop(2)}") to "short hash",
            manifest("version=0.1.3", "apk=universal  Nook-0.1.3-universal.apk 10 $hash") to "double space",
            manifest("version=0.1.3", apk, apk) to "duplicate abi",
            manifest("version=0.1.3", "apk=UNI Nook-0.1.3-UNI.apk 10 $hash") to "abi case",
            manifest("version=0.1.3", apk, "note=" + "x".repeat(600)) to "line too long",
            manifest("version=0.1.3", *Array(9) { "apk=a$it Nook-0.1.3-a$it.apk 10 $hash" }) to "too many apks",
        )
        bad.forEach { (text, why) ->
            val result = parse(text)
            assertTrue(why, result is Outcome.Failure)
            assertEquals(why, ErrorCode.PLATFORM_UPDATE_CHECK_FAILED, (result as Outcome.Failure).error.code)
        }
        assertTrue(parse("x".repeat(UpdateManifestParser.MAX_BYTES + 1)) is Outcome.Failure)
    }

    @Test
    fun `unsafe or oversized notes are dropped, and at most eight are kept`() {
        val unsafe = listOf(
            "note=bidi \u202E override", "note=bell \u0007", "note=zero\u200Bwidth", "note=bom \uFEFF",
            "note=line\u2028separator", "note=para\u2029graph", "note=tag \uDB40\uDC41", "note=lone \uD800",
            "note=private \uE000",
        )
        val notes = listOf("note=ok") + unsafe + listOf("note=" + "n".repeat(201)) + List(20) { "note=n$it" }
        val text = manifest("version=0.1.3", "apk=universal Nook-0.1.3-universal.apk 10 $hash", *notes.toTypedArray())
        val m = (parse(text) as Outcome.Success).value
        assertEquals(UpdateManifestParser.MAX_NOTES, m.notes.size)
        assertEquals("ok", m.notes.first())
        assertEquals(listOf("ok") + List(7) { "n$it" }, m.notes)
    }

    @Test
    fun `the parser is total on arbitrary input (property)`() = runTest {
        checkAll(2_000, Arb.string(0..400)) { s ->
            parse(s)
            parse("format=nook-update/1\n$s")
            parse(manifest("version=0.1.3", "apk=$s"))
        }
    }

    // ------------------------------------------------------------------------------------------- hosts, redirects

    @Test
    fun `only github and its asset CDN are allowed`() {
        listOf(
            "github.com",
            "GitHub.com",
            "github.com.",
            "release-assets.githubusercontent.com",
            "objects.githubusercontent.com"
        )
            .forEach { assertTrue(it, ReleaseHosts.isAllowed(it)) }
        listOf(
            "evilgithub.com", "github.com.attacker.example", "api.github.com", "githubusercontent.com",
            ".githubusercontent.com", "x.githubusercontent.com.evil.example", "gist.github.io", "",
            "a_b.githubusercontent.com", "raw.githubusercontent.com", "1.2.3.4.githubusercontent.com",
            "gist.githubusercontent.com", "user-images.githubusercontent.com",
        ).forEach { assertFalse(it, ReleaseHosts.isAllowed(it)) }
    }

    @Test
    fun `redirects stay on https and allowed hosts, five hops at most`() {
        val start = URI("https://github.com/PN-Projects/Nook_android/releases/latest/download/nook-update.txt")
        assertNotNull(RedirectPolicy.next(start, "https://release-assets.githubusercontent.com/x?sig=1", 0))
        assertNotNull(
            RedirectPolicy.next(start, "/PN-Projects/Nook_android/releases/download/v0.1.3/nook-update.txt", 0)
        )
        listOf(
            null, "", "http://github.com/x", "https://evil.example/x", "https://user:pw@github.com/x",
            "https://github.com:8443/x", "ftp://github.com/x", "https://github.com/%zz", "javascript:alert(1)",
        ).forEach { assertNull(it, RedirectPolicy.next(start, it, 0)) }
        assertNull(RedirectPolicy.next(start, "https://github.com/x", RedirectPolicy.MAX_REDIRECTS))
        assertNull(RedirectPolicy.parse("http://github.com/x"))
        assertNotNull(RedirectPolicy.parse(ReleaseHosts.manifestUrl("PN-Projects/Nook_android")))
    }

    @Test
    fun `urls are built from validated parts`() {
        val v = ReleaseVersion(0, 1, 3)
        assertEquals(
            "https://github.com/PN-Projects/Nook_android/releases/download/v0.1.3/Nook-0.1.3-universal.apk",
            ReleaseHosts.apkUrl("PN-Projects/Nook_android", v, "Nook-0.1.3-universal.apk"),
        )
        assertTrue(ReleaseHosts.isValidRepo("PN-Projects/Nook_android"))
        listOf("", "a", "a/b/c", "../x", "a/b?c", "a b/c").forEach { assertFalse(it, ReleaseHosts.isValidRepo(it)) }
    }

    // ------------------------------------------------------------------------------------------------- policy

    @Test
    fun `checks are due daily, never stuck on a clock that went backwards`() {
        val day = UpdatePolicy.CHECK_INTERVAL_MS
        assertTrue(UpdatePolicy.isCheckDue(now = 5, lastCheck = 0))
        assertFalse(UpdatePolicy.isCheckDue(now = day, lastCheck = 1))
        assertTrue(UpdatePolicy.isCheckDue(now = day + 1, lastCheck = 1))
        assertTrue(UpdatePolicy.isCheckDue(now = 10, lastCheck = 1_000))
        assertTrue(UpdatePolicy.isSnoozed("0.1.3", "0.1.3", snoozedUntil = 100, now = 99))
        assertFalse(UpdatePolicy.isSnoozed("0.1.3", "0.1.3", snoozedUntil = 100, now = 100))
        assertFalse(UpdatePolicy.isSnoozed("0.1.4", "0.1.3", snoozedUntil = 100, now = 1))
    }

    @Test
    fun `digest comparison`() {
        assertTrue(sameDigest(hash, hash))
        assertFalse(sameDigest(hash, "cd".repeat(32)))
        assertFalse(sameDigest(hash, hash.drop(1)))
    }
}
