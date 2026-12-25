plugins {
    id("vaultflow.common-guards")
    id("vaultflow.android.app-common")
    id("vaultflow.android.core-guards")
    alias(libs.plugins.composeCompiler)
}

android {
    namespace = "com.vaultflow.core"

    defaultConfig {
        applicationId = "com.vaultflow.core"
        versionCode = 1
        versionName = "0.1.0"
    }
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.glance.appwidget)
    // Phone sync: QR decode for Desk pairing (ZXing core only: pure Java, no ML Kit / Play services; pinned since 7b).
    implementation(libs.zxing.core)
    implementation(libs.androidx.health.connect.client) // Connectors: Health Connect (system IPC, no INTERNET)
    implementation(libs.androidx.work.runtime.ktx) // Connectors: same version Glance already merges
}
