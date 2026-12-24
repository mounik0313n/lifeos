import com.android.build.api.artifact.SingleArtifact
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

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    buildFeatures {
        compose = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

val verifyNoInternetAll = tasks.register("verifyNoInternet") {
    group = "verification"
    description = "Verifies no variant of androidCore declares android.permission.INTERNET."
}

androidComponents {
    onVariants { variant ->
        val capName = variant.name.replaceFirstChar { it.uppercaseChar() }
        val verifyTask = tasks.register<VerifyNoInternetTask>("verifyNoInternet$capName") {
            group = "verification"
            description = "Verifies ${variant.name} merged manifest has no INTERNET permission."
            mergedManifest.set(variant.artifacts.get(SingleArtifact.MERGED_MANIFEST))
        }
        verifyNoInternetAll.configure { dependsOn(verifyTask) }
        tasks.matching { it.name == "assemble$capName" }.configureEach {
            dependsOn(verifyTask)
        }
    }
}

tasks.named("check") {
    dependsOn(verifyNoInternetAll)
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
}
