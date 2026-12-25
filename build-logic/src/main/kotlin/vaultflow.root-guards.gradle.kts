import com.vaultflow.buildlogic.GuardChecks
import com.vaultflow.buildlogic.VerifyGradleWrapperJarTask
import com.vaultflow.buildlogic.VerifyPs1ScriptsTask
import com.vaultflow.buildlogic.VerifyWiringTask
import org.gradle.kotlin.dsl.register

val verifyGradleWrapperJar = tasks.register<VerifyGradleWrapperJarTask>("verifyGradleWrapperJar") {
    group = "verification"
    description = "Verifies gradle/wrapper/gradle-wrapper.jar matches the pinned official SHA-256."
    wrapperJar.set(layout.projectDirectory.file("gradle/wrapper/gradle-wrapper.jar"))
    expectedSha256.set("621008afc4f5d59357fcf06ffa644dd5aade5e091bdc363742710445f73cdaf8")
}

val verifyGuardSelfTests = tasks.register("verifyGuardSelfTests") {
    group = "verification"
    description = "Runs negative self-tests for telemetry, prerelease, and wrapper SHA-256 guards."
    doLast {
        GuardChecks.verifySelfTests()
    }
}

val verifyPs1Scripts = tasks.register<VerifyPs1ScriptsTask>("verifyPs1Scripts") {
    group = "verification"
    description = "Verifies all scripts/*.ps1 are pure ASCII and parse cleanly under powershell.exe 5.1."
    scriptsDir.set(layout.projectDirectory.dir("scripts"))
}

val verifyWiring = tasks.register<VerifyWiringTask>("verifyWiring") {
    group = "verification"
    description = "Fails if a public engine/service class in shared/ is not reachable from any composition root."
    sharedCommonMainDir.set(layout.projectDirectory.dir("shared/src/commonMain/kotlin"))
    androidCoreMainDir.set(layout.projectDirectory.dir("androidCore/src/main/kotlin"))
    androidLinkMainDir.set(layout.projectDirectory.dir("androidLink/src/main/kotlin"))
    deskMainDir.set(layout.projectDirectory.dir("desk/src/main/kotlin"))
    allowlistFile.set(layout.projectDirectory.file("wiring-allowlist.txt"))
}

subprojects {
    tasks.matching { it.name == "check" }.configureEach {
        dependsOn(verifyGradleWrapperJar, verifyGuardSelfTests, verifyPs1Scripts, verifyWiring)
    }
}
