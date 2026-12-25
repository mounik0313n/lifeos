import com.vaultflow.buildlogic.GuardChecks
import com.vaultflow.buildlogic.VerifyGradleWrapperJarTask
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

subprojects {
    tasks.matching { it.name == "check" }.configureEach {
        dependsOn(verifyGradleWrapperJar, verifyGuardSelfTests)
    }
}
