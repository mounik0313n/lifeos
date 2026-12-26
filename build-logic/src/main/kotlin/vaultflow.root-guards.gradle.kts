import com.vaultflow.buildlogic.AggregateSbomTask
import com.vaultflow.buildlogic.GuardChecks
import com.vaultflow.buildlogic.VerifyAuditGuardSelfTestsTask
import com.vaultflow.buildlogic.VerifyCommonMainPureTask
import com.vaultflow.buildlogic.VerifyGradleWrapperJarTask
import com.vaultflow.buildlogic.VerifyIcuSafeRegexTask
import com.vaultflow.buildlogic.VerifyLoopbackHttpTask
import com.vaultflow.buildlogic.VerifyNoContentLoggingTask
import com.vaultflow.buildlogic.VerifyNoSecretsInRepoTask
import com.vaultflow.buildlogic.VerifyNoShellExecTask
import com.vaultflow.buildlogic.VerifyNoTelemetrySourcesTask
import com.vaultflow.buildlogic.VerifyPs1ScriptsTask
import com.vaultflow.buildlogic.VerifyServerSocketsBoundTask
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

// ---------------------------------------------------------------- H4 audit guards
// App code = every module's production source sets (main, debug, release, and every KMP *Main set).
// Tests are excluded (they may open ServerSocket(0) to find a free port, name shells in deny-lists, ...).
// build-logic is build tooling, not app code; .claude/ holds other agents' worktrees.
val excludedTrees = listOf("build-logic/**", ".claude/**", "**/build/**", ".gradle/**", ".kotlin/**")

fun appSources() = fileTree(layout.projectDirectory) {
    include("*/src/main/**/*.kt", "*/src/main/**/*.java")
    include("*/src/debug/**/*.kt", "*/src/debug/**/*.java", "*/src/release/**/*.kt", "*/src/release/**/*.java")
    include("*/src/*Main/**/*.kt", "*/src/*Main/**/*.java")
    exclude(excludedTrees)
}

val verifyCommonMainPure = tasks.register<VerifyCommonMainPureTask>("verifyCommonMainPure") {
    group = "verification"
    description = "Fails on java.*/javax.*/android.*/dalvik.* imports or fully-qualified uses in commonMain/commonTest."
    repoRoot.set(layout.projectDirectory)
    sources.from(fileTree(layout.projectDirectory) {
        include("*/src/commonMain/**/*.kt", "*/src/commonTest/**/*.kt")
        exclude(excludedTrees)
    })
}

val verifyLoopbackHttp = tasks.register<VerifyLoopbackHttpTask>("verifyLoopbackHttp") {
    group = "verification"
    description = "Fails on any HTTP client outside a requireLoopback-guarded allowlisted file, or any remote URL literal."
    repoRoot.set(layout.projectDirectory)
    sources.from(appSources())
    allowlistFile.set(layout.projectDirectory.file("config/audit/loopback-http-allowlist.txt"))
}

val verifyServerSocketsBound = tasks.register<VerifyServerSocketsBoundTask>("verifyServerSocketsBound") {
    group = "verification"
    description = "Fails on ServerSocket/listener construction without an explicit non-wildcard bind address."
    repoRoot.set(layout.projectDirectory)
    sources.from(appSources())
    allowlistFile.set(layout.projectDirectory.file("config/audit/server-socket-allowlist.txt"))
}

val verifyNoShellExec = tasks.register<VerifyNoShellExecTask>("verifyNoShellExec") {
    group = "verification"
    description = "Fails on Runtime.exec, shell literals, or ProcessBuilder outside allowlisted files / with a shell argv[0]."
    repoRoot.set(layout.projectDirectory)
    sources.from(appSources())
    allowlistFile.set(layout.projectDirectory.file("config/audit/process-allowlist.txt"))
}

val verifyNoContentLogging = tasks.register<VerifyNoContentLoggingTask>("verifyNoContentLogging") {
    group = "verification"
    description = "Fails on log/print calls that interpolate or pass content-like values (title, body, prompt, transcript, ...)."
    repoRoot.set(layout.projectDirectory)
    sources.from(appSources())
    allowlistFile.set(layout.projectDirectory.file("config/audit/content-logging-allowlist.txt"))
}

// Robustness audit 2026-12-26: a bare `}` in a RulesEngine regex is valid on the JVM but throws on Android (ICU),
// which killed every phone engine at start. Scans the code that runs on Android.
val verifyIcuSafeRegex = tasks.register<VerifyIcuSafeRegexTask>("verifyIcuSafeRegex") {
    group = "verification"
    description = "Fails on regex literals with an unescaped '{' or '}' that is not a quantifier (ICU/Android rejects them)."
    repoRoot.set(layout.projectDirectory)
    sources.from(fileTree(layout.projectDirectory) {
        include("shared/src/commonMain/**/*.kt", "shared/src/androidMain/**/*.kt")
        include("androidCore/src/main/**/*.kt", "androidCore/src/debug/**/*.kt", "androidCore/src/release/**/*.kt")
        include("androidLink/src/main/**/*.kt", "androidLink/src/debug/**/*.kt", "androidLink/src/release/**/*.kt")
        exclude(excludedTrees)
    })
}

val verifyNoTelemetrySources = tasks.register<VerifyNoTelemetrySourcesTask>("verifyNoTelemetrySources") {
    group = "verification"
    description = "Fails on telemetry SDK imports, telemetry Gradle plugins, or SDK manifest keys."
    repoRoot.set(layout.projectDirectory)
    sources.from(appSources())
    sources.from(fileTree(layout.projectDirectory) {
        include("**/*.gradle.kts", "**/*.gradle", "gradle/libs.versions.toml", "*/src/*/AndroidManifest.xml")
        exclude(".claude/**", "**/build/**", ".gradle/**", ".kotlin/**", "build-logic/guard-fixtures/**")
    })
}

val verifyNoTelemetry = tasks.register("verifyNoTelemetry") {
    group = "verification"
    description = "H4: no telemetry/analytics/crash SDKs in resolved dependency graphs, sources, manifests or build scripts."
    dependsOn(verifyNoTelemetrySources)
    dependsOn(subprojects.map { "${it.path}:verifyNoTelemetryDeps" })
}

val verifyNoSecretsInRepo = tasks.register<VerifyNoSecretsInRepoTask>("verifyNoSecretsInRepo") {
    group = "verification"
    description = "Fails if keystores/signing props/age/db/sqlite/models are tracked, .gitignore misses them, or key material is committed."
    repoRoot.set(layout.projectDirectory)
}

val verifyAuditGuardSelfTests = tasks.register<VerifyAuditGuardSelfTestsTask>("verifyAuditGuardSelfTests") {
    group = "verification"
    description = "Negative tests: every H4 audit scanner must flag the violating fixtures and pass the clean ones."
    fixtureDir.set(layout.projectDirectory.dir("build-logic/guard-fixtures"))
}

val sbom = tasks.register<AggregateSbomTask>("sbom") {
    group = "reporting"
    description = "Writes an aggregate CycloneDX 1.5 SBOM (JSON) to build/reports/sbom/ from every module's resolved runtime classpaths."
    dependsOn(subprojects.map { "${it.path}:sbomFragment" })
    fragments.from(subprojects.map { p -> p.layout.buildDirectory.file("sbom/fragment.txt") })
    modelsManifest.set(layout.projectDirectory.file("shared/src/desktopMain/resources/brain/models.json"))
    appVersion.set("0.1.0")
    output.set(layout.buildDirectory.file("reports/sbom/vaultflow-sbom.cdx.json"))
    componentList.set(layout.buildDirectory.file("reports/sbom/components.txt"))
}

val verifyAuditGuards = tasks.register("verifyAuditGuards") {
    group = "verification"
    description = "H4: runs every final-audit guard (sources, deps, secrets, self-tests)."
    dependsOn(
        verifyCommonMainPure, verifyLoopbackHttp, verifyServerSocketsBound, verifyNoShellExec, verifyNoContentLogging,
        verifyIcuSafeRegex, verifyNoTelemetry, verifyNoSecretsInRepo, verifyAuditGuardSelfTests,
    )
}

// Every module must apply the shared guards, so a new module can never silently skip them.
subprojects {
    afterEvaluate {
        if (!pluginManager.hasPlugin("vaultflow.common-guards")) {
            throw GradleException("Module $path must apply id(\"vaultflow.common-guards\") (H4 audit coverage).")
        }
    }
}

subprojects {
    tasks.matching { it.name == "check" }.configureEach {
        dependsOn(verifyGradleWrapperJar, verifyGuardSelfTests, verifyPs1Scripts, verifyWiring)
        dependsOn(verifyAuditGuards, sbom)
    }
}
