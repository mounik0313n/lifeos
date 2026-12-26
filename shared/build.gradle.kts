import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("vaultflow.common-guards")
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidKmpLibrary)
    alias(libs.plugins.kotlinSerialization)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.sqldelight)
}

kotlin {
    compilerOptions {
        allWarningsAsErrors.set(true)
    }

    android {
        namespace = "com.vaultflow.shared"
        compileSdk {
            version = release(37) {
                minorApiLevel = 1
            }
        }
        minSdk = 31

        withHostTest {}

        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
    }

    jvm("desktop") {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_21)
        }
    }

    // Owner decision 2026-12-26: iOS not needed now (Android + Desk only). Turn back on with -Pvf.ios=true / gradle.properties.
    val iosOn = providers.gradleProperty("vf.ios").orNull == "true"
    if (iosOn) {
        iosArm64()
        iosSimulatorArm64()
    }

    jvmToolchain(21)

    sourceSets {
        commonMain.dependencies {
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.material3)
            implementation(libs.compose.ui)
            implementation(libs.sqldelight.coroutines)
            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.datetime)
            implementation(libs.kotlincrypto.rand)
            implementation(libs.kotlincrypto.sha2)
        }
        androidMain.dependencies {
            implementation(libs.sqldelight.android.driver)
            implementation(libs.sqlcipher.android)
            implementation(libs.androidx.sqlite)
            implementation(libs.bouncycastle.bcprov)
        }
        named("desktopMain") {
            dependencies {
                implementation("app.cash.sqldelight:sqlite-driver:${libs.versions.sqldelight.get()}") {
                    exclude(group = "org.xerial", module = "sqlite-jdbc")
                }
                implementation(libs.sqlite.jdbc.crypt)
                implementation(libs.bouncycastle.bcprov)
            }
        }
        if (iosOn) {
            iosMain.dependencies {
                implementation(libs.sqldelight.native.driver)
            }
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotest.property)
        }
        named("desktopTest") {
            dependencies {
                implementation("app.cash.sqldelight:sqlite-driver:${libs.versions.sqldelight.get()}") {
                    exclude(group = "org.xerial", module = "sqlite-jdbc")
                }
                implementation(libs.sqlite.jdbc.crypt)
            }
        }
        named("androidHostTest") {
            dependencies {
                implementation("app.cash.sqldelight:sqlite-driver:${libs.versions.sqldelight.get()}") {
                    exclude(group = "org.xerial", module = "sqlite-jdbc")
                }
                implementation(libs.sqlite.jdbc.crypt)
            }
        }
    }
}

sqldelight {
    databases {
        create("VaultFlowDatabase") {
            packageName.set("com.vaultflow.shared.store")
            dialect(libs.sqldelight.sqlite.dialect)
        }
    }
}
