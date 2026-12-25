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
}
