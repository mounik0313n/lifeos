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
}
