import com.android.build.api.artifact.SingleArtifact
import java.io.File
import java.util.Properties
import javax.xml.parsers.DocumentBuilderFactory
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.w3c.dom.Element

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeCompiler)
}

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

val signingPropsFile = File("C:/Dev/lifeos-keys/signing.properties")
val hasReleaseSigning = signingPropsFile.isFile
val releaseProps = Properties().apply {
    if (hasReleaseSigning) {
        val cleaned = signingPropsFile.readText(Charsets.UTF_8).removePrefix("\uFEFF")
        load(cleaned.reader())
    }
}

android {
    namespace = "com.vaultflow.core"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.vaultflow.core"
        minSdk = 31
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = File(releaseProps.getProperty("storeFile"))
                storePassword = releaseProps.getProperty("storePassword")
                keyAlias = releaseProps.getProperty("keyAlias")
                keyPassword = releaseProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
    }

    lint {
        warningsAsErrors = true
        abortOnError = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        allWarningsAsErrors.set(true)
    }
}

val verifyReleaseSigning = tasks.register("verifyReleaseSigning") {
    group = "verification"
    description = "Fails closed if C:\\Dev\\lifeos-keys\\signing.properties is missing for release builds."
    doLast {
        if (!signingPropsFile.isFile) {
            throw GradleException(
                "Release signing key missing: C:\\Dev\\lifeos-keys\\signing.properties not found. " +
                    "Run scripts/create-release-key.ps1 first. Release builds never fall back to debug signing.",
            )
        }
    }
}

val archiveCoreReleaseMapping = tasks.register("archiveReleaseMapping") {
    group = "build"
    description = "Copies R8 mapping.txt to C:\\Dev\\lifeos-keys\\mappings\\<versionName>\\."
    doLast {
        val versionName = android.defaultConfig.versionName ?: "unknown"
        val mapping = layout.buildDirectory.file("outputs/mapping/release/mapping.txt").get().asFile
        if (mapping.isFile) {
            val dest = File("C:/Dev/lifeos-keys/mappings/$versionName/androidCore-mapping.txt")
            dest.parentFile.mkdirs()
            mapping.copyTo(dest, overwrite = true)
        }
    }
}

tasks.matching { it.name == "assembleRelease" || it.name == "installRelease" }.configureEach {
    dependsOn(verifyReleaseSigning)
}
tasks.matching { it.name == "assembleRelease" }.configureEach {
    finalizedBy(archiveCoreReleaseMapping)
}

val verifyNoInternetAll = tasks.register("verifyNoInternet") {
    group = "verification"
    description = "Verifies no variant of androidCore declares android.permission.INTERNET."
}
val verifyBackupDisabledAll = tasks.register("verifyBackupDisabled") {
    group = "verification"
    description = "Verifies backup and device-transfer extraction are disabled on every variant."
}
val verifyNoOutboundIntentsAll = tasks.register("verifyNoOutboundIntents") {
    group = "verification"
    description = "Verifies no forbidden outbound intents or unallowlisted exported components exist."
}

androidComponents {
    onVariants { variant ->
        val capName = variant.name.replaceFirstChar { it.uppercaseChar() }
        val mergedManifest = variant.artifacts.get(SingleArtifact.MERGED_MANIFEST)

        val verifyInternetTask = tasks.register<VerifyNoInternetTask>("verifyNoInternet$capName") {
            group = "verification"
            description = "Verifies ${variant.name} merged manifest has no INTERNET permission."
            this.mergedManifest.set(mergedManifest)
        }
        val verifyBackupTask = tasks.register<VerifyBackupDisabledTask>("verifyBackupDisabled$capName") {
            group = "verification"
            description = "Verifies ${variant.name} excludes all backup and device-transfer domains."
            this.mergedManifest.set(mergedManifest)
            dataExtractionRulesXml.set(layout.projectDirectory.file("src/main/res/xml/data_extraction_rules.xml"))
            fullBackupRulesXml.set(layout.projectDirectory.file("src/main/res/xml/backup_rules.xml"))
        }
        val verifyOutboundTask = tasks.register<VerifyNoOutboundIntentsTask>("verifyNoOutboundIntents$capName") {
            group = "verification"
            description = "Verifies ${variant.name} has no forbidden outbound intents or exported components."
            this.mergedManifest.set(mergedManifest)
            sourceDir.set(layout.projectDirectory.dir("src/main"))
            allowlistFile.set(layout.projectDirectory.file("outbound-intent-allowlist.txt"))
        }

        verifyNoInternetAll.configure { dependsOn(verifyInternetTask) }
        verifyBackupDisabledAll.configure { dependsOn(verifyBackupTask) }
        verifyNoOutboundIntentsAll.configure { dependsOn(verifyOutboundTask) }

        tasks.matching { it.name == "assemble$capName" }.configureEach {
            dependsOn(verifyInternetTask, verifyBackupTask, verifyOutboundTask)
        }
    }
}

tasks.named("check") {
    dependsOn(verifyNoInternetAll, verifyBackupDisabledAll, verifyNoOutboundIntentsAll)
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
}
