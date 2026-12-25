import com.android.build.api.artifact.SingleArtifact
import com.android.build.api.dsl.ApplicationExtension
import com.android.build.api.variant.ApplicationAndroidComponentsExtension
import com.vaultflow.buildlogic.ArchiveReleaseMappingTask
import com.vaultflow.buildlogic.VerifyBackupDisabledTask
import com.vaultflow.buildlogic.VerifyDebugSigningTask
import com.vaultflow.buildlogic.VerifyReleaseSigningTask
import java.io.File
import java.util.Properties
import org.gradle.api.JavaVersion
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.register
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension

plugins {
    id("com.android.application")
}

val signingPropsPath = "C:/Dev/lifeos-keys/signing.properties"
val mappingsRootPath = "C:/Dev/lifeos-keys/mappings"
val signingPropsFile = File(signingPropsPath)
val hasReleaseSigning = signingPropsFile.isFile
val releaseProps = Properties().apply {
    if (hasReleaseSigning) {
        val cleaned = signingPropsFile.readText(Charsets.UTF_8).removePrefix("\uFEFF")
        load(cleaned.reader())
    }
}

extensions.configure<ApplicationExtension> {
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        minSdk = 31
        targetSdk = 37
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
        debug {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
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

extensions.configure<KotlinAndroidProjectExtension> {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
        allWarningsAsErrors.set(true)
    }
}

val propsPath = signingPropsPath

val verifyDebugSigning = tasks.register<VerifyDebugSigningTask>("verifyDebugSigning") {
    group = "verification"
    description = "Fails closed if C:\\Dev\\lifeos-keys\\signing.properties is missing for debug assemble/install."
    this.signingPropsPath.set(propsPath)
}

val verifyReleaseSigning = tasks.register<VerifyReleaseSigningTask>("verifyReleaseSigning") {
    group = "verification"
    description = "Fails closed if C:\\Dev\\lifeos-keys\\signing.properties is missing for release builds."
    this.signingPropsPath.set(propsPath)
}

tasks.matching { it.name == "assembleDebug" || it.name == "installDebug" }.configureEach {
    dependsOn(verifyDebugSigning)
}

val archiveReleaseMapping = tasks.register<ArchiveReleaseMappingTask>("archiveReleaseMapping") {
    group = "build"
    description = "Copies R8 mapping.txt to C:\\Dev\\lifeos-keys\\mappings\\<versionName>\\."
    val appExt = extensions.getByType(ApplicationExtension::class.java)
    versionName.set(provider { appExt.defaultConfig.versionName ?: "unknown" })
    moduleName.set(project.name)
    this.mappingsRootPath.set(mappingsRootPath)
    mappingFile.set(layout.buildDirectory.file("outputs/mapping/release/mapping.txt"))
}

tasks.matching { it.name == "assembleRelease" || it.name == "installRelease" }.configureEach {
    dependsOn(verifyReleaseSigning)
}
tasks.matching { it.name == "assembleRelease" }.configureEach {
    finalizedBy(archiveReleaseMapping)
}

val verifyBackupDisabledAll = tasks.register("verifyBackupDisabled") {
    group = "verification"
    description = "Verifies backup and device-transfer extraction are disabled on every variant."
}

extensions.configure<ApplicationAndroidComponentsExtension> {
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
