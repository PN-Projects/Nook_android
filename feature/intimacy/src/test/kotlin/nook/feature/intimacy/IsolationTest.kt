package nook.feature.intimacy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Isolation by module and by surface (CLAUDE.md rule 18, ADR-109 item 10, INTIMACY_MODE.md section 6 test 5), checked
 * over the repository's sources:
 * - no module but the app's two wiring points imports feature:intimacy, and nothing outside it names its store;
 * - the store has no DAO, table or query anyone else could reach (it is a sealed file, not a database);
 * - nothing in the feature posts a notification, writes a platform log, a widget, a shortcut or a search index;
 * - every screen of the section holds the secure window flag first thing;
 * - the copy makes no "unhackable"-style claims, and states what the boundaries map reveals (CLAUDE.md rule 20).
 */
class IsolationTest {
    private val root: File by lazy {
        var dir: File? = File("").absoluteFile
        while (dir != null && !File(dir, "settings.gradle.kts").exists()) dir = dir.parentFile
        requireNotNull(dir) { "repository root" }
    }

    private val feature: File get() = File(root, "feature/intimacy/src/main")

    private fun sources(dir: File): Sequence<File> =
        dir.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }

    private fun mainSources(): Sequence<File> = sequenceOf("app", "core", "feature")
        .map { File(root, it) }
        .flatMap { top ->
            top.walkTopDown().filter { it.isDirectory && it.name == "main" && it.parentFile?.name == "src" }
        }
        .flatMap(::sources)

    @Test
    fun `no other module imports the feature, and only the app wires it`() {
        val importers = mainSources()
            .filterNot { it.path.replace('\\', '/').contains("/feature/intimacy/") }
            .filter { file -> file.readText().contains("nook.feature.intimacy") }
            .map { it.name }
            .toSet()
        // ADR-121: the third wiring point answers Intimacy Call Mode with feature:call's Private call; the fourth
        // answers the gallery's "Pause incoming media" question from the chat's stored setting.
        assertEquals(
            setOf("AppRoot.kt", "PanicWiring.kt", "IntimacyCallWiring.kt", "IntimacyMediaWiring.kt"),
            importers,
        )
        // And each imports only its port, nothing of the store, the gallery or the cards.
        val ports = mapOf(
            "IntimacyCallWiring.kt" to "nook.feature.intimacy.call.IntimacyCallPort",
            "IntimacyMediaWiring.kt" to "nook.feature.intimacy.media.IntimacyMediaPort",
        )
        for ((file, port) in ports) {
            val wiring = File(root, "app/src/main/kotlin/nook/app/di/$file").readText()
            val imported = Regex("import (nook\\.feature\\.intimacy\\.[\\w.]+)").findAll(wiring)
                .map { it.groupValues[1] }
            assertEquals(listOf(port), imported.toList())
        }
    }

    @Test
    fun `no module outside the feature can read the gallery, and the gallery reaches no vault, chat or cache`() {
        // ADR-121 item 2: its classes, file names and labels exist only inside feature:intimacy.
        val outside = mainSources().filterNot { it.path.replace('\\', '/').contains("/feature/intimacy/") }
        val names = listOf(
            "GalleryStore",
            "GalleryIndex",
            "GalleryEntry",
            "SpaceGallery",
            "PhotoClean",
            "gallery-index",
            "gallery-item",
            "intimacy/gallery",
        )
        val offenders = outside
            .filter { file -> names.any { Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(file.readText()) } }
            .map { it.name }
            .toList()
        assertEquals(emptyList<String>(), offenders)
        // Every gallery class is internal: nothing public another module could call.
        val gallery = File(feature, "kotlin/nook/feature/intimacy/gallery")
        val declarations =
            Regex("^(public |)(class|object|interface|enum class|data class|fun) ", RegexOption.MULTILINE)
        for (file in sources(gallery)) {
            val text = file.readText()
            assertTrue("${file.name} declares something public", !declarations.containsMatchIn(text))
        }
        // Nothing of the gallery path reaches the vault's index, the chat, the database, a cache, a temporary file,
        // shared storage or another app.
        val banned = listOf(
            "nook.core.media.Vault", "VaultLibrary", "VaultMedia", "MediaImporter", "nook.feature.chat",
            "ChatTransport", "TransferTransport", "nook.core.storage.db", "AttachmentDao", "cacheDir", "createTempFile",
            "newTemporaryFile", "MediaStore", "getExternal", "FileProvider", "Intent.ACTION_SEND", "openFileOutput",
            "Environment.",
        )
        val paths = sources(gallery) + sequenceOf(
            File(feature, "kotlin/nook/feature/intimacy/SpaceGallery.kt"),
            File(feature, "kotlin/nook/feature/intimacy/ui/JustUsGalleryUi.kt"),
            File(feature, "kotlin/nook/feature/intimacy/ui/JustUsMoreViewModels.kt"),
        )
        for (file in paths) {
            val text = file.readText()
            for (word in banned) assertTrue("${file.name} uses $word", !text.contains(word))
        }
    }

    @Test
    fun `the call's consent bar and the camera window hold the secure flag`() {
        val call = File(feature, "kotlin/nook/feature/intimacy/ui/JustUsCallUi.kt").readText()
        val bar = call.substringAfter("fun JustUsCallBar(").substringBefore("@Composable")
        assertTrue(bar.contains("ProtectFromCapture()"))
        assertTrue(bar.indexOf("ProtectFromCapture()") < bar.indexOf("Column("))
        val gallery = File(feature, "kotlin/nook/feature/intimacy/ui/JustUsGalleryUi.kt").readText()
        val camera = gallery.substringAfter("private fun Camera(").substringBefore("/** Where a touch")
        assertTrue(camera.contains("SecureFlagPolicy.SecureOn"))
        assertTrue(camera.indexOf("ProtectFromCapture()") < camera.indexOf("InAppCamera("))
        // The in-app camera only: the system camera is never launched (INTIMATE_MEDIA_PROTECTION.md leak path 3).
        val text = sources(feature).joinToString("\n") { it.readText() }
        for (word in listOf("ACTION_IMAGE_CAPTURE", "TakePicture", "ACTION_VIDEO_CAPTURE", "CaptureVideo")) {
            assertTrue("feature:intimacy uses $word", !text.contains(word))
        }
    }

    @Test
    fun `the media port is required everywhere, with no default that never pauses`() {
        // Re-review L1: a default port answering "not paused" would let a build or caller skip FR-MEDIA-6 silently.
        val inFeature = sources(feature).map { it.readText() }.toList()
        assertTrue(inFeature.none { it.contains("NoMediaPause") })
        assertTrue(inFeature.none { Regex("IntimacyMediaPort\\s*=").containsMatchIn(it) })
        val port = File(feature, "kotlin/nook/feature/intimacy/media/IntimacyMediaPort.kt").readText()
        assertTrue(Regex(":\\s*IntimacyMediaPort").findAll(port).none())
    }

    @Test
    fun `nothing outside the feature can reach its store`() {
        val outside = mainSources().filterNot { it.path.replace('\\', '/').contains("/feature/intimacy/") }
        val names = listOf("IntimacyVault", "LocalRecord", "OpenVault", "store.bin", "WrapIntimacyKey", "IntimacyStore")
        // DomainLabel declares the two labels: the only mention allowed outside the feature.
        val offenders = outside
            .filterNot { it.name == "DomainLabel.kt" }
            .filter { file -> names.any { Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(file.readText()) } }
            .map { it.name }
            .toList()
        assertEquals(emptyList<String>(), offenders)
        // The store is a sealed file: the feature declares no Room entity, DAO or query.
        val text = sources(feature).joinToString("\n") { it.readText() }
        for (banned in listOf("@Dao", "@Entity", "@Query", "RoomDatabase", "SQLite")) {
            assertTrue("feature:intimacy must not declare $banned", !text.contains(banned))
        }
    }

    @Test
    fun `nothing in the feature reaches notifications, logs, widgets, shortcuts or search`() {
        val banned = listOf(
            "NotificationCompat", "NotificationManager", "Notification.Builder", "android.util.Log", "println(",
            "printStackTrace", "AppWidget", "ShortcutManager", "SearchManager", "ContentProvider", "Toast",
            "MediaStore", "getExternal", "cacheDir", "ClipboardManager", "Intent.ACTION_SEND",
        )
        for (file in sources(feature)) {
            val text = file.readText()
            for (word in banned) assertTrue("${file.name} uses $word", !text.contains(word))
        }
        val manifest = File(feature, "AndroidManifest.xml")
        val components = manifest.exists() && manifest.readText().contains("<activity")
        assertTrue("feature:intimacy declares no components", !components)
    }

    @Test
    fun `every screen holds the secure flag before anything is drawn`() {
        val screen = File(feature, "kotlin/nook/feature/intimacy/ui/JustUsScreen.kt").readText()
        val body = screen.substringAfter("fun JustUsScreen(").substringAfter("{")
        val start = body.trimStart()
        assertTrue(start.startsWith("// First, unconditionally") || start.startsWith("ProtectFromCapture()"))
        assertTrue(body.substringBefore("LockWhenLeft(").contains("ProtectFromCapture()"))
        // The enable dialog is a window of its own: it holds the flag too.
        val entry = File(feature, "kotlin/nook/feature/intimacy/ui/JustUsEntry.kt").readText()
        val dialog = entry.substringAfter("NookDialog(onDismissRequest = onClose) {").trimStart()
        assertTrue(dialog.startsWith("ProtectFromCapture()"))
    }

    @Test
    fun `the copy makes no absolute security claims`() {
        val strings = File(feature, "res/values/strings.xml").readText().lowercase()
        for (word in listOf("unhackable", "100% secure", "perfectly secure", "more secure than", "impossible to")) {
            assertTrue("copy says $word", !strings.contains(word))
        }
        // The mutual match reveals the partner's No on a topic this person marked yes (security review): the copy must
        // say so and must not promise otherwise.
        for (claim in listOf("never a single answer", "never reveals", "no one can tell")) {
            assertTrue("copy claims $claim", !strings.contains(claim))
        }
        assertTrue(strings.contains("if you said yes to something that does not appear, your partner did not"))
    }
}
