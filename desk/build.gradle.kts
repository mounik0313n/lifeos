import org.jetbrains.compose.desktop.application.dsl.TargetFormat

plugins {
    id("vaultflow.common-guards")
    alias(libs.plugins.kotlinJvm)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        allWarningsAsErrors.set(true)
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.compose.desktop)
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    // Slice 6: Win32 foreground window / idle / RegisterHotKey via JNA (desk only, no native code of ours).
    implementation(libs.jna)
    implementation(libs.jna.platform)
}

compose.desktop {
    application {
        mainClass = "com.vaultflow.desk.MainKt"

        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            // Slice 8a+8c: LlamaCppExecutor uses java.net.http (127.0.0.1 only).
            // Slice 10: javax.sound (mic) lives in java.desktop (already required by Compose; listed explicitly).
            modules("java.net.http", "java.desktop")
            packageName = "VaultFlow"
            packageVersion = "0.1.0"
        }
    }
}
