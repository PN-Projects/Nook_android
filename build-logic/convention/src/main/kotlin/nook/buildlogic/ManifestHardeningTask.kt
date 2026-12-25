package nook.buildlogic

import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.CacheableTask
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Asserts the hardening rules of SECURITY_AND_THREAT_MODEL.md section 5 and release checklist item 1 on the merged
 * manifest AND on the contents of the security resources it references. On API 24+ cleartext policy comes from the
 * network security config, and on API 31+ device-to-device transfer ignores allowBackup, so checking only that the
 * attributes exist would let a weakened XML file through.
 *
 * Every check fails closed: an unresolvable reference, a non-literal value (for example `@bool/x`) or an unknown
 * shape is a violation.
 */
@CacheableTask
abstract class ManifestHardeningTask : DefaultTask() {

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val mergedManifest: RegularFileProperty

    /** The application module's own resource directories for this variant (the app's resources win over libraries). */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val resourceDirectories: ConfigurableFileCollection

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val permissionAllowList: RegularFileProperty

    /** Release uses the strict list only; debug adds the debug-tooling list (Compose preview and test hosts). */
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val exportedAllowLists: ConfigurableFileCollection

    @get:Input
    abstract val applicationId: Property<String>

    @get:Input
    abstract val releaseVariant: Property<Boolean>

    @get:OutputFile
    abstract val report: RegularFileProperty

    @TaskAction
    fun check() {
        val document = parse(mergedManifest.get().asFile)
        val violations = mutableListOf<String>()
        val app = document.getElementsByTagName("application").item(0) as? Element
            ?: throw GradleException("Merged manifest has no <application> element")
        val release = releaseVariant.get()

        checkApplication(app, release, violations)
        checkSecurityResources(app, violations)
        checkPermissions(document, violations)
        checkComponents(document, violations)
        checkForbiddenMetadata(document, violations)

        val reportFile = report.get().asFile
        reportFile.parentFile.mkdirs()
        if (violations.isNotEmpty()) {
            reportFile.writeText("FAILED\n" + violations.joinToString("\n"))
            throw GradleException("Manifest hardening failed:\n - " + violations.joinToString("\n - "))
        }
        reportFile.writeText("PASSED\n")
    }

    private fun checkApplication(app: Element, release: Boolean, violations: MutableList<String>) {
        if (attr(app, "allowBackup") != "false") violations += "application android:allowBackup must be false"
        if (attr(app, "usesCleartextTraffic") != "false") {
            violations += "application android:usesCleartextTraffic must be false"
        }
        // Other apps must not record Nook's playback (call audio, private media); the platform default is true.
        if (attr(app, "allowAudioPlaybackCapture") != "false") {
            violations += "application android:allowAudioPlaybackCapture must be false"
        }
        if (release && attr(app, "debuggable") == "true") violations += "release build is debuggable"
        if (release && attr(app, "testOnly") == "true") violations += "release build is testOnly"
        // Empty task affinity on the application stops task hijacking ("StrandHogg") on older Android versions.
        if (attr(app, "taskAffinity") != "") violations += "application android:taskAffinity must be the empty string"
        if (app.ownerDocument.documentElement.hasAttributeNS(ANDROID_NS, "sharedUserId")) {
            violations += "sharedUserId is forbidden"
        }
    }

    private fun checkSecurityResources(app: Element, violations: MutableList<String>) {
        resolveXml(attr(app, "networkSecurityConfig"), "networkSecurityConfig", violations)
            .forEach { checkNetworkSecurityConfig(it, violations) }
        resolveXml(attr(app, "dataExtractionRules"), "dataExtractionRules", violations)
            .forEach { checkDataExtractionRules(it, violations) }
        resolveXml(attr(app, "fullBackupContent"), "fullBackupContent", violations)
            .forEach { checkFullBackupContent(it, violations) }
    }

    /** No cleartext anywhere and only the system trust store: user CAs would allow interception of broker TLS. */
    private fun checkNetworkSecurityConfig(file: File, violations: MutableList<String>) {
        val root = parse(file).documentElement
        val where = "network security config ${file.name}"
        if (root.tagName != "network-security-config") violations += "$where: unexpected root <${root.tagName}>"
        val base = root.childElements("base-config").singleOrNull()
        if (base == null || base.getAttribute("cleartextTrafficPermitted") != "false") {
            violations += "$where: <base-config cleartextTrafficPermitted=\"false\"> required"
        }
        root.allElements().forEach { element ->
            if (element.hasAttribute("cleartextTrafficPermitted") &&
                element.getAttribute("cleartextTrafficPermitted") != "false"
            ) {
                violations += "$where: cleartext permitted on <${element.tagName}>"
            }
            if (element.tagName == "certificates" && element.getAttribute("src") != "system") {
                violations += "$where: trust anchor other than the system store (${element.getAttribute("src")})"
            }
            if (element.tagName == "debug-overrides") violations += "$where: <debug-overrides> is forbidden"
        }
    }

    /** Both cloud backup and device transfer must exist, exclude every domain and include nothing. */
    private fun checkDataExtractionRules(file: File, violations: MutableList<String>) {
        val root = parse(file).documentElement
        val where = "data extraction rules ${file.name}"
        if (root.tagName != "data-extraction-rules") violations += "$where: unexpected root <${root.tagName}>"
        listOf("cloud-backup", "device-transfer").forEach { section ->
            val sections = root.childElements(section)
            if (sections.size != 1) violations += "$where: exactly one <$section> required"
            sections.forEach { checkExcludesEverything(it, "$where <$section>", violations) }
        }
        // Android 15 cross-platform transfer, if declared, must exclude everything as well.
        root.childElements("cross-platform-transfer").forEach {
            checkExcludesEverything(it, "$where <cross-platform-transfer>", violations)
        }
    }

    private fun checkFullBackupContent(file: File, violations: MutableList<String>) {
        val root = parse(file).documentElement
        val where = "full backup content ${file.name}"
        if (root.tagName != "full-backup-content") violations += "$where: unexpected root <${root.tagName}>"
        checkExcludesEverything(root, where, violations)
    }

    private fun checkExcludesEverything(section: Element, where: String, violations: MutableList<String>) {
        if (section.allElements().any { it.tagName == "include" }) violations += "$where: <include> is forbidden"
        val excluded = section.childElements("exclude")
            .filter { it.getAttribute("path") == "." }
            .map { it.getAttribute("domain") }
            .toSet()
        (BACKUP_DOMAINS - excluded).forEach { violations += "$where: domain '$it' is not excluded" }
    }

    private fun checkPermissions(document: Document, violations: MutableList<String>) {
        val appId = applicationId.get()
        val allowed = readList(permissionAllowList.get().asFile).map { it.replace("\${applicationId}", appId) }
        PERMISSION_TAGS.forEach { tag ->
            document.getElementsByTagName(tag).elements().map { attr(it, "name").orEmpty() }
                .filterNot { it in allowed }
                .forEach { violations += "<$tag> not allow-listed: $it" }
        }
        // A permission this app declares must be signature-level, or another app could obtain it.
        document.getElementsByTagName("permission").elements().forEach { permission ->
            val level = attr(permission, "protectionLevel").orEmpty()
            if (!level.split('|').contains("signature")) {
                violations += "declared permission is not signature-level: ${attr(permission, "name")}"
            }
        }
    }

    /**
     * Exported components must be allow-listed. An entry is `name` or `name permission`; with a permission, the
     * component must declare exactly that android:permission, and an exported service must always have one (security
     * review L: a service that loses its permission would be bindable by any app, so the gate fails instead).
     */
    private fun checkComponents(document: Document, violations: MutableList<String>) {
        val appId = applicationId.get()
        val allowedExported = exportedAllowLists.files.flatMap(::readList).associate { entry ->
            val parts = entry.split(WHITESPACE)
            parts.first() to parts.getOrNull(1)
        }
        COMPONENT_TAGS.forEach { tag ->
            document.getElementsByTagName(tag).elements().forEach { component ->
                val name = attr(component, "name").orEmpty().let { if (it.startsWith(".")) appId + it else it }
                val exported = attr(component, "exported")
                val hasFilter = component.getElementsByTagName("intent-filter").length > 0
                when {
                    exported != null && exported != "true" && exported != "false" ->
                        violations += "$tag exported is not a literal true or false: $name"
                    exported == "true" && name !in allowedExported ->
                        violations += "$tag exported but not allow-listed: $name"
                    exported == null && hasFilter ->
                        violations += "$tag has an intent filter without explicit exported: $name"
                }
                if (exported == "true" && name in allowedExported) {
                    val required = allowedExported[name]
                    val declared = attr(component, "permission")
                    when {
                        required == null && tag == "service" ->
                            violations += "exported service must be allow-listed with its required permission: $name"
                        required != null && declared != required ->
                            violations += "$tag must require android:permission=\"$required\": $name (has $declared)"
                    }
                }
                if (attr(component, "grantUriPermissions") == "true" ||
                    component.getElementsByTagName("grant-uri-permission").length > 0
                ) {
                    violations += "$tag grants URI permissions (forbidden): $name"
                }
                val affinity = attr(component, "taskAffinity")
                if (affinity != null && affinity != "") violations += "$tag sets a task affinity: $name"
                component.getElementsByTagName("data").elements().forEach { data ->
                    if (attr(data, "scheme") != null || attr(data, "host") != null) {
                        violations += "$tag declares a URL scheme or host (forbidden): $name"
                    }
                }
            }
        }
    }

    /** Library initializers that reach the network or Play Services (downloadable emoji and fonts). */
    private fun checkForbiddenMetadata(document: Document, violations: MutableList<String>) {
        document.getElementsByTagName("meta-data").elements()
            .map { attr(it, "name").orEmpty() }
            .filter { it in FORBIDDEN_METADATA }
            .forEach { violations += "forbidden library initializer or downloadable resource: $it" }
    }

    /** Resolves `@xml/name` against the app's resource directories, including qualified `xml-*` folders. */
    private fun resolveXml(reference: String?, attribute: String, violations: MutableList<String>): List<File> {
        if (reference == null) {
            violations += "application android:$attribute missing"
            return emptyList()
        }
        val name = reference.removePrefix("@xml/")
        if (name == reference || name.isEmpty()) {
            violations += "application android:$attribute is not an @xml reference: $reference"
            return emptyList()
        }
        val files = resourceDirectories.files
            .flatMap { dir -> dir.listFiles().orEmpty().filter { it.isDirectory && it.name.matches(XML_DIR) } }
            .map { File(it, "$name.xml") }
            .filter { it.isFile }
        if (files.isEmpty()) violations += "application android:$attribute: $reference not found in app resources"
        return files
    }

    private fun parse(file: File): Document {
        val factory = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            // Harden the parser itself: no external entities or DTDs.
            setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
            isExpandEntityReferences = false
        }
        return factory.newDocumentBuilder().parse(file)
    }

    private fun attr(element: Element, name: String): String? =
        element.getAttributeNS(ANDROID_NS, name).takeIf { element.hasAttributeNS(ANDROID_NS, name) }

    private fun readList(file: File): List<String> =
        file.readLines().map { it.substringBefore('#').trim() }.filter { it.isNotEmpty() }

    private fun org.w3c.dom.NodeList.elements(): List<Element> = (0 until length).mapNotNull { item(it) as? Element }

    private fun Element.childElements(tag: String): List<Element> =
        childNodes.elements().filter { it.tagName == tag }

    private fun Element.allElements(): List<Element> = getElementsByTagName("*").elements()

    private companion object {
        const val ANDROID_NS = "http://schemas.android.com/apk/res/android"
        val COMPONENT_TAGS = listOf("activity", "activity-alias", "service", "receiver", "provider")
        val PERMISSION_TAGS = listOf("uses-permission", "uses-permission-sdk-23", "uses-permission-sdk-m")
        val XML_DIR = Regex("xml(-.+)?")
        val WHITESPACE = Regex("\\s+")
        val BACKUP_DOMAINS = setOf(
            "root", "file", "database", "sharedpref", "external",
            "device_root", "device_file", "device_database", "device_sharedpref",
        )
        val FORBIDDEN_METADATA = setOf(
            "androidx.emoji2.text.EmojiCompatInitializer",
            "preloaded_fonts",
            "com.google.android.gms.version",
        )
    }
}
