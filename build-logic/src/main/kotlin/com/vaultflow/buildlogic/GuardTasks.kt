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

        // <queries> is forbidden except <package> entries explicitly allowlisted as `queries-package:<pkg>`
        // (phone sync: CORE must see com.vaultflow.link to bind its signature-protected PipeService).
        // Any <intent> / <provider> query (outbound-intent discovery) is always a violation.
        if (manifestText.contains("<queries")) {
            val qdoc = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
                .newDocumentBuilder().parse(manifestFile)
            val queries = qdoc.getElementsByTagName("queries")
            for (i in 0 until queries.length) {
                val children = queries.item(i).childNodes
                for (j in 0 until children.length) {
                    val child = children.item(j) as? Element ?: continue
                    val pkg = child.getAttributeNS(androidNs, "name")
                    if (child.tagName != "package" || "queries-package:$pkg" !in allowlist) {
                        violations.add("manifest: contains forbidden <queries> entry <${child.tagName}> '$pkg'")
                    }
                }
            }
        }
        if (manifestText.contains("android.intent.action.SENDTO")) {
            violations.add("manifest: contains forbidden android.intent.action.SENDTO")
        }
        // P0-3: SEND is allowed ONLY as the exact inbound text/plain filter of a reviewed `inbound-share:` activity.
        violations.addAll(AuditChecks.findInboundShareViolations(manifestFile, allowlist).filterNot { it.contains("SENDTO") })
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

                    // The inbound share filter line of the CORE manifest is checked structurally on the merged manifest.
                    val inboundShareLine = file.name == "AndroidManifest.xml" && INBOUND_SHARE_LINE.matches(trimmed)
                    for ((label, regex) in forbiddenPatterns) {
                        if (inboundShareLine && label == "android.intent.action.SEND") continue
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

    private companion object {
        val INBOUND_SHARE_LINE = Regex("""<action\s+android:name="android\.intent\.action\.SEND"\s*/>""")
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
        val coords = resolvedCoordinates.get()
        if (coords.isEmpty()) {
            throw GradleException("verifyNoPrereleaseDeps resolved ZERO coordinates: the guard would check nothing (wiring bug).")
        }
        val violations = GuardChecks.findPrereleaseViolations(coords)
        if (violations.isNotEmpty()) {
            throw GradleException(
                "FORBIDDEN pre-release dependency versions detected:\n" +
                    violations.joinToString("\n") { "  - $it" },
            )
        }
    }
}

abstract class VerifyNoTelemetryDepsTask : DefaultTask() {
    @get:Input
    abstract val resolvedCoordinates: org.gradle.api.provider.ListProperty<String>

    @TaskAction
    fun verify() {
        val coords = resolvedCoordinates.get()
        // H4: an empty input means the guard checked nothing (it once silently did on Android modules).
        logger.lifecycle("verifyNoTelemetryDeps: checked ${coords.size} resolved coordinates in ${coords.map { it.substringBefore('|') }.distinct().sorted()}")
        if (coords.isEmpty()) {
            throw GradleException("verifyNoTelemetryDeps resolved ZERO coordinates: the guard would check nothing (wiring bug).")
        }
        val violations = GuardChecks.findTelemetryViolations(coords)
        if (violations.isNotEmpty()) {
            throw GradleException(
                "FORBIDDEN telemetry/analytics/crash-reporting dependencies detected:\n" +
                    violations.joinToString("\n") { "  - $it" },
            )
        }
    }
}

abstract class VerifyGradleWrapperJarTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val wrapperJar: RegularFileProperty

    @get:Input
    abstract val expectedSha256: Property<String>

    @TaskAction
    fun verify() {
        val file = wrapperJar.get().asFile
        if (!file.isFile) {
            throw GradleException("Gradle wrapper JAR missing: ${file.absolutePath}")
        }
        val actual = GuardChecks.sha256Hex(file.readBytes())
        val expected = expectedSha256.get().lowercase()
        if (actual != expected) {
            throw GradleException(
                "Gradle wrapper JAR SHA-256 mismatch!\n" +
                    "  file:     ${file.absolutePath}\n" +
                    "  expected: $expected\n" +
                    "  actual:   $actual",
            )
        }
    }
}

object GuardChecks {
    private val PRERELEASE_REGEX = Regex("(?i)(alpha|beta|rc|dev|eap|snapshot|-m\\d)")

    val TELEMETRY_DENY_PREFIXES: List<String> = listOf(
        "com.google.firebase:",
        "com.google.android.gms:play-services-measurement",
        "com.google.android.gms:play-services-analytics",
        "com.crashlytics.",
        "io.sentry:",
        "com.bugsnag:",
        "com.mixpanel.",
        "com.amplitude:",
        "com.segment.",
        "com.flurry.",
        "com.microsoft.appcenter:",
        "com.datadoghq:",
        "com.newrelic.",
        "io.opentelemetry:",
        "org.posthog:",
        "com.onesignal:",
        "com.braze:",
        "com.appsflyer:",
        "com.adjust.",
        "com.branch.",
        // H4 additions
        "com.google.android.datatransport:",
        "com.google.android.gms:play-services-ads",
        "com.google.mlkit:",
        "com.google.android.gms:play-services-mlkit",
        "io.branch.",
        "com.instabug.",
        "io.embrace:",
        "ch.acra:",
        "com.heapanalytics.",
        "com.posthog:",
        "com.flurry.android:",
        "com.splunk.",
        "io.honeycomb.",
        "com.google.android.play:core-analytics",
    )

    fun findPrereleaseViolations(coordinates: List<String>): List<String> =
        coordinates
            .filter { coord ->
                val version = coord.substringAfterLast('|')
                PRERELEASE_REGEX.containsMatchIn(version)
            }
            .sorted()
            .distinct()

    fun findTelemetryViolations(coordinates: List<String>): List<String> =
        coordinates
            .filter { coord ->
                val parts = coord.split("|")
                val groupModule = if (parts.size >= 2) parts[1] else coord
                TELEMETRY_DENY_PREFIXES.any { prefix ->
                    groupModule.startsWith(prefix, ignoreCase = true)
                }
            }
            .sorted()
            .distinct()

    fun sha256Hex(bytes: ByteArray): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }

    /** Self-tests verifying all three dependency/wrapper guards fail closed on bad inputs. */
    fun verifySelfTests() {
        val badTelemetry = listOf("runtimeClasspath|com.google.firebase:firebase-analytics|22.0.0")
        if (findTelemetryViolations(badTelemetry).isEmpty()) {
            throw GradleException("Guard self-test FAILED: telemetry guard missed firebase-analytics")
        }
        val badPrerelease = listOf("runtimeClasspath|org.example:demo|1.2.3-alpha01")
        if (findPrereleaseViolations(badPrerelease).isEmpty()) {
            throw GradleException("Guard self-test FAILED: prerelease guard missed 1.2.3-alpha01")
        }
        val cleanDeps = listOf("runtimeClasspath|org.jetbrains.kotlinx:kotlinx-coroutines-core|1.11.0")
        if (findTelemetryViolations(cleanDeps).isNotEmpty()) {
            throw GradleException("Guard self-test FAILED: telemetry guard falsely flagged clean dep")
        }
        if (findPrereleaseViolations(cleanDeps).isNotEmpty()) {
            throw GradleException("Guard self-test FAILED: prerelease guard falsely flagged clean dep")
        }
        val sampleHash = sha256Hex("vaultflow-wrapper-check".toByteArray(Charsets.UTF_8))
        val tamperedHash = sha256Hex("vaultflow-wrapper-TAMPERED".toByteArray(Charsets.UTF_8))
        if (sampleHash == tamperedHash) {
            throw GradleException("Guard self-test FAILED: sha256Hex collision on tampered input")
        }
    }
}

abstract class VerifyPs1ScriptsTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val scriptsDir: DirectoryProperty

    @TaskAction
    fun verify() {
        val dir = scriptsDir.get().asFile
        val ps1Files = dir.listFiles { f -> f.isFile && f.extension.equals("ps1", ignoreCase = true) }
            ?.sortedBy { it.name }
            .orEmpty()
        if (ps1Files.isEmpty()) return

        val nonAsciiErrors = mutableListOf<String>()
        for (file in ps1Files) {
            val bytes = file.readBytes()
            val bad = bytes.withIndex().filter { it.value.toInt() and 0xFF > 127 }
            if (bad.isNotEmpty()) {
                val first = bad.first()
                nonAsciiErrors.add("${file.name}: contains ${bad.size} non-ASCII byte(s) (first at offset ${first.index})")
            }
        }
        if (nonAsciiErrors.isNotEmpty()) {
            throw GradleException(
                "FORBIDDEN non-ASCII bytes in scripts/*.ps1 (must be pure ASCII for PS 5.1):\n" +
                    nonAsciiErrors.joinToString("\n") { "  - $it" },
            )
        }

        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        if (!isWindows) return

        val pathsLiteral = ps1Files.joinToString(",") { "'${it.absolutePath.replace("'", "''")}'" }
        val template = listOf(
            "\$ErrorActionPreference = 'Stop'",
            "\$paths = @(__PATHS__)",
            "\$bad = 0",
            "foreach (\$p in \$paths) {",
            "  \$tokens = \$null; \$errs = \$null",
            "  [System.Management.Automation.Language.Parser]::ParseFile(\$p, [ref]\$tokens, [ref]\$errs) | Out-Null",
            "  if (\$errs.Count -gt 0) {",
            "    Write-Output \"PARSE_FAIL:\$p\"",
            "    foreach (\$e in \$errs) { Write-Output \"  line \$(\$e.Extent.StartLineNumber): \$(\$e.Message)\" }",
            "    \$bad++",
            "  }",
            "}",
            "if (\$bad -gt 0) { exit 1 }",
        ).joinToString("\n").replace("__PATHS__", pathsLiteral)
        val proc = ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-Command", template)
            .redirectErrorStream(true)
            .start()
        val output = proc.inputStream.bufferedReader().readText()
        val code = proc.waitFor()
        if (code != 0) {
            throw GradleException("PowerShell 5.1 parse error in scripts/*.ps1:\n$output")
        }
    }
}

abstract class VerifyWiringTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sharedCommonMainDir: DirectoryProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val androidCoreMainDir: DirectoryProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val androidLinkMainDir: DirectoryProperty

    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val deskMainDir: DirectoryProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val allowlistFile: RegularFileProperty

    @TaskAction
    fun verify() {
        val allowlist = allowlistFile.get().asFile.readLines(Charsets.UTF_8)
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .mapNotNull { line ->
                val idx = line.indexOf('#')
                if (idx <= 0) {
                    throw GradleException("wiring-allowlist.txt entry missing 1-line justification after '#': $line")
                }
                val name = line.substring(0, idx).trim()
                val reason = line.substring(idx + 1).trim()
                if (reason.isEmpty()) {
                    throw GradleException("wiring-allowlist.txt entry has empty justification: $line")
                }
                name
            }
            .toSet()

        val declRegex = Regex("""^\s*(?:open\s+)?(?:class|object)\s+([A-Z][A-Za-z0-9_]*(?:Engine|Handler|Session|Sensor|Planner|Interpreter|Service|Controller|Reconciler|Builder|Checker|Policy|Executor|Runner))\b""")
        val sharedRoot = sharedCommonMainDir.get().asFile
        val consumerRoots = listOf(
            androidCoreMainDir.get().asFile,
            androidLinkMainDir.get().asFile,
            deskMainDir.get().asFile,
            File(sharedRoot, "com/vaultflow/shared/store/VaultFlowRuntime.kt"),
        )
        val consumerCorpus = buildString {
            for (r in consumerRoots) {
                if (!r.exists()) continue
                if (r.isFile) {
                    append(r.readText(Charsets.UTF_8)).append('\n')
                } else {
                    r.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
                        append(f.readText(Charsets.UTF_8)).append('\n')
                    }
                }
            }
        }

        val sharedFiles = sharedRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        val declToSource = mutableMapOf<String, String>()
        val declToRel = mutableMapOf<String, String>()
        for (file in sharedFiles) {
            val rel = file.relativeTo(sharedRoot).invariantSeparatorsPath
            val text = file.readText(Charsets.UTF_8)
            file.readLines(Charsets.UTF_8).forEach { line ->
                val m = declRegex.find(line) ?: return@forEach
                val className = m.groupValues[1]
                declToSource[className] = text
                declToRel[className] = rel
            }
        }

        // BFS transitive reachability from composition roots (androidCore, androidLink, desk, VaultFlowRuntime).
        val reachable = mutableSetOf<String>()
        val frontier = ArrayDeque<String>()
        frontier.add(consumerCorpus)
        while (frontier.isNotEmpty()) {
            val text = frontier.removeFirst()
            for ((name, source) in declToSource) {
                if (name !in reachable && Regex("""\b$name\b""").containsMatchIn(text)) {
                    reachable.add(name)
                    frontier.add(source)
                }
            }
        }

        val unwired = declToRel.keys
            .filter { it !in reachable && it !in allowlist }
            .sorted()
            .map { "$it (${declToRel.getValue(it)})" }

        if (unwired.isNotEmpty()) {
            throw GradleException(
                "UNWIRED shared components (not referenced by any composition root or VaultFlowRuntime):\n" +
                    unwired.sorted().joinToString("\n") { "  - $it" } +
                    "\nWire them into a composition root, or add a justified entry to wiring-allowlist.txt.",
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
