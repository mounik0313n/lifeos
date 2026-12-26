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
    // Slice 7b: pairing QR rendering (ZXing core: pure Java, no Android / Play services).
    implementation(libs.zxing.core)
    // H1: desk unit tests (DPAPI key store, lock wiring). Same kotlin-test/junit artifacts shared already verifies.
    testImplementation(kotlin("test"))
}

compose.desktop {
    application {
        mainClass = "com.vaultflow.desk.MainKt"
        // Instant feedback on launch: the JVM shows desk/resources/common/splash.png before Compose starts and
        // closes it when the first window opens (solid theme, no text from user data).
        jvmArgs += listOf("-splash:\$APPDIR/resources/splash.png")

        nativeDistributions {
            targetFormats(TargetFormat.Msi)
            // Slice 8a+8c: LlamaCppExecutor uses java.net.http (127.0.0.1 only).
            // Slice 10: javax.sound (mic) lives in java.desktop (already required by Compose; listed explicitly).
            // Installer: `:desk:suggestRuntimeModules` (jdeps) adds java.sql (SQLDelight JDBC driver +
            // sqlite-jdbc-crypt; without it the packaged app cannot open its DB), java.naming (sqlite-jdbc),
            // java.instrument (coroutines debug agent hook) and jdk.unsupported (sun.misc.Unsafe).
            // `createDistributable` = jpackage app image (no WiX needed). `packageMsi` needs the WiX
            // toolset, which the Compose plugin would download from the internet: owner OK required first.
            modules("java.desktop", "java.instrument", "java.naming", "java.net.http", "java.sql", "jdk.unsupported")
            appResourcesRootDir.set(project.layout.projectDirectory.dir("resources"))
            // Owner 2026-12-26: user-visible name is Saathi (exe = Saathi.exe); ids, profile dir and sync strings keep "vaultflow".
            packageName = "Saathi"
            packageVersion = "0.1.0"
            windows {
                iconFile.set(project.layout.projectDirectory.file("icons/saathi.ico"))
            }
        }
    }
}
