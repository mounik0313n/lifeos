import com.android.build.api.artifact.SingleArtifact
import java.io.File
import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeCompiler)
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

val signingPropsFile = File("C:/Dev/lifeos-keys/signing.properties")
val hasReleaseSigning = signingPropsFile.isFile
val releaseProps = Properties().apply {
    if (hasReleaseSigning) {
        val cleaned = signingPropsFile.readText(Charsets.UTF_8).removePrefix("\uFEFF")
        load(cleaned.reader())
    }
}

android {
    namespace = "com.vaultflow.link"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        applicationId = "com.vaultflow.link"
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

val archiveLinkReleaseMapping = tasks.register("archiveReleaseMapping") {
    group = "build"
    description = "Copies R8 mapping.txt to C:\\Dev\\lifeos-keys\\mappings\\<versionName>\\."
    doLast {
        val versionName = android.defaultConfig.versionName ?: "unknown"
        val mapping = layout.buildDirectory.file("outputs/mapping/release/mapping.txt").get().asFile
        if (mapping.isFile) {
            val dest = File("C:/Dev/lifeos-keys/mappings/$versionName/androidLink-mapping.txt")
            dest.parentFile.mkdirs()
            mapping.copyTo(dest, overwrite = true)
        }
    }
}

tasks.matching { it.name == "assembleRelease" || it.name == "installRelease" }.configureEach {
    dependsOn(verifyReleaseSigning)
}
tasks.matching { it.name == "assembleRelease" }.configureEach {
    finalizedBy(archiveLinkReleaseMapping)
}

val verifyBackupDisabledAll = tasks.register("verifyBackupDisabled") {
    group = "verification"
    description = "Verifies backup and device-transfer extraction are disabled on every variant."
}

androidComponents {
    onVariants { variant ->
        val capName = variant.name.replaceFirstChar { it.uppercaseChar() }
        val verifyBackupTask = tasks.register<VerifyBackupDisabledTask>("verifyBackupDisabled$capName") {
            group = "verification"
            description = "Verifies ${variant.name} excludes all backup and device-transfer domains."
            mergedManifest.set(variant.artifacts.get(SingleArtifact.MERGED_MANIFEST))
            dataExtractionRulesXml.set(layout.projectDirectory.file("src/main/res/xml/data_extraction_rules.xml"))
            fullBackupRulesXml.set(layout.projectDirectory.file("src/main/res/xml/backup_rules.xml"))
        }
        verifyBackupDisabledAll.configure { dependsOn(verifyBackupTask) }
        tasks.matching { it.name == "assemble$capName" }.configureEach {
            dependsOn(verifyBackupTask)
        }
    }
}

tasks.named("check") {
    dependsOn(verifyBackupDisabledAll)
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
}
