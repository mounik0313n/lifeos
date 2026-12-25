import com.vaultflow.buildlogic.SbomFragmentTask
import com.vaultflow.buildlogic.VerifyNoPrereleaseDepsTask
import com.vaultflow.buildlogic.VerifyNoTelemetryDepsTask
import org.gradle.api.artifacts.component.ComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.bundling.AbstractArchiveTask
import org.gradle.kotlin.dsl.register

val targetConfigs = setOf(
    "debugRuntimeClasspath",
    "debugCompileClasspath",
    "releaseRuntimeClasspath",
    "desktopRuntimeClasspath",
    "desktopCompileClasspath",
    "desktopTestRuntimeClasspath",
    "androidHostTestRuntimeClasspath",
    "runtimeClasspath",
    "compileClasspath",
)

/** Runtime classpaths that ship: these go into the SBOM (H4). */
val sbomConfigs = listOf(
    "debugRuntimeClasspath",
    "releaseRuntimeClasspath",
    "runtimeClasspath",
    "desktopRuntimeClasspath",
)

val allCoords = objects.listProperty(String::class.java)

val verifyNoPrereleaseDeps = tasks.register<VerifyNoPrereleaseDepsTask>("verifyNoPrereleaseDeps") {
    group = "verification"
    description = "Fails if any resolved dependency version matches pre-release patterns."
    resolvedCoordinates.set(allCoords)
}

val verifyNoTelemetryDeps = tasks.register<VerifyNoTelemetryDepsTask>("verifyNoTelemetryDeps") {
    group = "verification"
    description = "Fails if any resolved dependency matches the telemetry/analytics deny-list."
    resolvedCoordinates.set(allCoords)
}

val sbomFragment = tasks.register<SbomFragmentTask>("sbomFragment") {
    group = "reporting"
    description = "Writes this project's resolved runtime artifacts (group|name|version|type|sha256) for the aggregate SBOM."
    output.set(layout.buildDirectory.file("sbom/fragment.txt"))
}

// H4 fix: this plugin is applied BEFORE the Android/Kotlin plugins create their configurations, so an
// eager `configurations.filter { ... }` here saw nothing and both dependency guards checked ZERO
// coordinates on every module (AGP 9 creates variant configurations even after afterEvaluate callbacks
// registered this early). React to every configuration as it is created instead; the tasks now also fail
// on empty input so this can never silently regress.
configurations.configureEach {
    val cfg = this
    if (cfg.isCanBeResolved && cfg.name in targetConfigs) {
        run {
            val cfgName = cfg.name
            val coords: Provider<List<String>> = cfg.incoming.resolutionResult.rootComponent.map { root ->
                val visited = mutableSetOf<ComponentIdentifier>()
                val found = mutableListOf<String>()
                fun walk(comp: ResolvedComponentResult) {
                    if (!visited.add(comp.id)) return
                    val id = comp.id
                    if (id is ModuleComponentIdentifier) {
                        found.add("$cfgName|${id.group}:${id.module}|${id.version}")
                    }
                    comp.dependencies.forEach { dep ->
                        if (dep is ResolvedDependencyResult) {
                            walk(dep.selected)
                        }
                    }
                }
                walk(root)
                found
            }
            allCoords.addAll(coords)
        }
    }
    if (cfg.isCanBeResolved && cfg.name in sbomConfigs) {
        run {
            val projName = project.name
            val cfgName = cfg.name
            val view = cfg.incoming.artifactView {
                componentFilter { it is ModuleComponentIdentifier }
            }
            sbomFragment.configure {
                coordinates.addAll(
                    view.artifacts.resolvedArtifacts.map { set ->
                        set.mapNotNull { a ->
                            val id = a.id.componentIdentifier as? ModuleComponentIdentifier ?: return@mapNotNull null
                            "$projName:$cfgName|${id.group}|${id.module}|${id.version}|${a.file.absolutePath}"
                        }
                    },
                )
                artifactFiles.from(view.files)
            }
        }
    }
}

// H4: reproducible archives (Gradle 9 defaults, pinned explicitly so a future default change cannot regress them).
tasks.withType<AbstractArchiveTask>().configureEach {
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}

tasks.matching { it.name == "check" }.configureEach {
    dependsOn(verifyNoPrereleaseDeps, verifyNoTelemetryDeps)
}
