plugins {
    id("vaultflow.common-guards")
    id("vaultflow.android.app-common")
    alias(libs.plugins.composeCompiler)
}

android {
    namespace = "com.vaultflow.link"

    defaultConfig {
        applicationId = "com.vaultflow.link"
        versionCode = 1
        versionName = "0.1.0"
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    // Host unit tests (SocketPipeEngine LAN-only rules, CallerVerifier). kotlin-test-junit 2.4.21 + junit 4.13.2 + hamcrest 1.3 are already verified.
    testImplementation(kotlin("test-junit"))
}
