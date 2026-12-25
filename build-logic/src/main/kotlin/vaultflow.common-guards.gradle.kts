import com.vaultflow.buildlogic.VerifyNoPrereleaseDepsTask
import com.vaultflow.buildlogic.VerifyNoTelemetryDepsTask
import org.gradle.api.artifacts.component.ComponentIdentifier
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.provider.Provider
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

val coordProviders = mutableListOf<Provider<List<String>>>()
configurations
    .filter { it.isCanBeResolved && it.name in targetConfigs }
    .forEach { cfg ->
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
        coordProviders.add(coords)
    }

val allCoords: Provider<List<String>> = objects.listProperty(String::class.java).apply {
    coordProviders.forEach { addAll(it) }
}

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

tasks.matching { it.name == "check" }.configureEach {
    dependsOn(verifyNoPrereleaseDeps, verifyNoTelemetryDeps)
}
