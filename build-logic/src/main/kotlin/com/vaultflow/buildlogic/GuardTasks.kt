package com.vaultflow.buildlogic

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.w3c.dom.Element

abstract class VerifyNoInternetTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val mergedManifest: RegularFileProperty

    @TaskAction
    fun verify() {
        val manifestFile = mergedManifest.asFile.orNull
            ?: throw GradleException("Merged manifest path is missing.")
        if (!manifestFile.exists()) {
            throw GradleException("Merged manifest does not exist: ${manifestFile.absolutePath}")
        }
        val content = manifestFile.readText(Charsets.UTF_8)
        if (content.contains("android.permission.INTERNET")) {
            throw GradleException(
                "FORBIDDEN: android.permission.INTERNET found in ${manifestFile.absolutePath}. " +
                    "VaultFlow CORE must NEVER declare INTERNET permission.",
            )
        }
    }
}

abstract class VerifyBackupDisabledTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val mergedManifest: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val dataExtractionRulesXml: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val fullBackupRulesXml: RegularFileProperty

    @TaskAction
    fun verify() {
        val manifestText = mergedManifest.get().asFile.readText(Charsets.UTF_8)
        val requiredAttrs = listOf(
            "android:allowBackup=\"false\"",
            "android:dataExtractionRules=\"@xml/data_extraction_rules\"",
            "android:fullBackupContent=\"@xml/backup_rules\"",
        )
        for (attr in requiredAttrs) {
            if (!manifestText.contains(attr)) {
                throw GradleException("FORBIDDEN: merged manifest missing required backup attribute: $attr")
            }
        }

        val requiredDomains = listOf("root", "file", "database", "sharedpref", "external")
        val extractionText = dataExtractionRulesXml.get().asFile.readText(Charsets.UTF_8)
        for (section in listOf("cloud-backup", "device-transfer")) {
            val regex = Regex("<$section[^>]*>(.*?)</$section>", RegexOption.DOT_MATCHES_ALL)
            val body = regex.find(extractionText)?.groupValues?.get(1)
                ?: throw GradleException("data_extraction_rules.xml missing <$section> section.")
            for (domain in requiredDomains) {
                if (!Regex("<exclude\\s+domain=\"$domain\"\\s+path=\"\\.\"").containsMatchIn(body)) {
                    throw GradleException(
                        "data_extraction_rules.xml <$section> must exclude domain=\"$domain\" path=\".\".",
                    )
                }
            }
        }

        val fullText = fullBackupRulesXml.get().asFile.readText(Charsets.UTF_8)
        for (domain in requiredDomains) {
            if (!Regex("<exclude\\s+domain=\"$domain\"\\s+path=\"\\.\"").containsMatchIn(fullText)) {
                throw GradleException(
                    "backup_rules.xml must exclude domain=\"$domain\" path=\".\".",
                )
            }
        }
    }
}

abstract class VerifyNoOutboundIntentsTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val mergedManifest: RegularFileProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sourceDir: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val allowlistFile: RegularFileProperty

    @TaskAction
    fun verify() {
        val allowlist = allowlistFile.get().asFile.readLines(Charsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .toSet()

        val violations = mutableListOf<String>()
        val manifestFile = mergedManifest.get().asFile
        val manifestText = manifestFile.readText(Charsets.UTF_8)
        val androidNs = "http://schemas.android.com/apk/res/android"

        if (manifestText.contains("<queries")) {
            violations.add("manifest: contains forbidden <queries> block")
        }
        if (manifestText.contains("android.intent.action.SENDTO")) {
            violations.add("manifest: contains forbidden android.intent.action.SENDTO")
        }
        if (Regex("android\\.intent\\.action\\.SEND(?![A-Z])").containsMatchIn(manifestText)) {
            violations.add("manifest: contains forbidden android.intent.action.SEND")
        }
        if (manifestText.contains("android.intent.action.VIEW") &&
            (manifestText.contains("scheme=\"http\"") || manifestText.contains("scheme=\"https\""))
        ) {
            violations.add("manifest: contains android.intent.action.VIEW with http/https scheme")
        }

        val doc = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
        }.newDocumentBuilder().parse(manifestFile)

        for (tag in listOf("activity", "service", "receiver", "provider")) {
            val nodes = doc.getElementsByTagName(tag)
            for (i in 0 until nodes.length) {
                val el = nodes.item(i) as Element
                val exported = el.getAttributeNS(androidNs, "exported")
                if (exported != "true") continue

                val name = el.getAttributeNS(androidNs, "name")
                val permission = el.getAttributeNS(androidNs, "permission")
                val allowKey = "exported-component:$name"

                val isLauncher = tag == "activity" && hasLauncherIntentFilter(el, androidNs)
                val isSystemBound = permission.startsWith("android.permission.BIND_")
                val isProvider = tag == "provider"

                if (isProvider) {
                    violations.add("manifest: exported <provider> is forbidden: $name")
                } else if (!isLauncher && !isSystemBound && allowKey !in allowlist) {
                    violations.add(
                        "manifest: exported <$tag> '$name' is not launcher, not BIND_*-protected, " +
                            "and not in allowlist ($allowKey)",
                    )
                }
            }
        }

        val forbiddenPatterns = listOf(
            "ACTION_SEND" to Regex("\\bACTION_SEND\\b"),
            "ACTION_SENDTO" to Regex("\\bACTION_SENDTO\\b"),
            "android.intent.action.SEND" to Regex("android\\.intent\\.action\\.SEND\\b"),
            "android.intent.action.VIEW" to Regex("android\\.intent\\.action\\.VIEW\\b"),
            "ACTION_VIEW with http/https" to Regex("ACTION_VIEW.*https?://|https?://.*ACTION_VIEW"),
            "Intent.createChooser" to Regex("Intent\\.createChooser"),
            "setPrimaryClip" to Regex("\\bsetPrimaryClip\\s*\\("),
            "WebView" to Regex("\\bWebView\\b"),
            "Uri.parse(\"http" to Regex("Uri\\.parse\\(\\s*\"https?"),
            "DownloadManager" to Regex("\\bDownloadManager\\b"),
            "CustomTabs" to Regex("\\bCustomTabs"),
        )
        val flaggedCalls = listOf(
            "startActivity(" to Regex("\\bstartActivity\\s*\\("),
            "startService(" to Regex("\\bstartService\\s*\\("),
            "sendBroadcast(" to Regex("\\bsendBroadcast\\s*\\("),
        )

        val root = sourceDir.get().asFile
        root.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "java" || it.extension == "xml") }
            .forEach { file ->
                val rel = file.relativeTo(root.parentFile.parentFile).invariantSeparatorsPath
                file.readLines(Charsets.UTF_8).forEachIndexed { idx, line ->
                    val lineNo = idx + 1
                    val trimmed = line.trim()
                    if (trimmed.startsWith("//") || trimmed.startsWith("*")) return@forEachIndexed

                    for ((label, regex) in forbiddenPatterns) {
                        if (regex.containsMatchIn(line)) {
                            violations.add("$rel:$lineNo: forbidden pattern '$label'")
                        }
                    }
                    for ((label, regex) in flaggedCalls) {
                        if (regex.containsMatchIn(line)) {
                            val allowed = allowlist.any { entry ->
                                entry.startsWith("call:$rel:") && line.contains(entry.removePrefix("call:$rel:"))
                            }
                            if (!allowed) {
                                violations.add(
                                    "$rel:$lineNo: unallowlisted call '$label' — add explicit entry to outbound-intent-allowlist.txt",
                                )
                            }
                        }
                    }
                }
            }

        if (violations.isNotEmpty()) {
            throw GradleException(
                "FORBIDDEN outbound intent / component violations in androidCore:\n" +
                    violations.joinToString("\n") { "  - $it" },
            )
        }
    }

    private fun hasLauncherIntentFilter(el: Element, androidNs: String): Boolean {
        val filters = el.getElementsByTagName("intent-filter")
        for (i in 0 until filters.length) {
            val f = filters.item(i) as Element
            val actions = f.getElementsByTagName("action")
            val categories = f.getElementsByTagName("category")
            var hasMain = false
            var hasLauncher = false
            for (j in 0 until actions.length) {
                val a = actions.item(j) as Element
                if (a.getAttributeNS(androidNs, "name") == "android.intent.action.MAIN") hasMain = true
            }
            for (j in 0 until categories.length) {
                val c = categories.item(j) as Element
                if (c.getAttributeNS(androidNs, "name") == "android.intent.category.LAUNCHER") hasLauncher = true
            }
            if (hasMain && hasLauncher) return true
        }
        return false
    }
}

abstract class VerifyReleaseSigningTask : DefaultTask() {
    @get:Input
    abstract val signingPropsPath: Property<String>

    @TaskAction
    fun verify() {
        val signingPropsFile = File(signingPropsPath.get())
        if (!signingPropsFile.isFile) {
            throw GradleException(
                "Release signing key missing: ${signingPropsFile.path} not found. " +
                    "Run scripts/create-release-key.ps1 first. Release builds never fall back to debug signing.",
            )
        }
    }
}

abstract class VerifyDebugSigningTask : DefaultTask() {
    @get:Input
    abstract val signingPropsPath: Property<String>

    @TaskAction
    fun verify() {
        val signingPropsFile = File(signingPropsPath.get())
        if (!signingPropsFile.isFile) {
            throw GradleException(
                "Persistent keystore signing config missing: ${signingPropsFile.path} not found. " +
                    "Debug assemble/install uses the persistent keystore so H3 is an in-place upgrade.",
            )
        }
    }
}

abstract class VerifyNoPrereleaseDepsTask : DefaultTask() {
    @get:Input
    abstract val resolvedCoordinates: org.gradle.api.provider.ListProperty<String>

    @TaskAction
    fun verify() {
        val prerelease = Regex("(?i)(alpha|beta|rc|dev|eap|snapshot|-m\\d)")
        val violations = resolvedCoordinates.get()
            .filter { coord ->
                val parts = coord.split("|")
                val version = parts.lastOrNull() ?: ""
                prerelease.containsMatchIn(version)
            }
            .sorted()
            .distinct()
        if (violations.isNotEmpty()) {
            throw GradleException(
                "FORBIDDEN pre-release dependency versions detected:\n" +
                    violations.joinToString("\n") { "  - $it" },
            )
        }
    }
}

abstract class ArchiveReleaseMappingTask : DefaultTask() {
    @get:Input
    abstract val versionName: Property<String>

    @get:Input
    abstract val moduleName: Property<String>

    @get:Input
    abstract val mappingsRootPath: Property<String>

    @get:Internal
    abstract val mappingFile: RegularFileProperty

    @TaskAction
    fun archive() {
        val mapping = mappingFile.get().asFile
        if (mapping.isFile) {
            val dest = File(mappingsRootPath.get(), "${versionName.get()}/${moduleName.get()}-mapping.txt")
            dest.parentFile.mkdirs()
            mapping.copyTo(dest, overwrite = true)
        }
    }
}
