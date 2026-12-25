plugins {
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.androidKmpLibrary) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.kotlinSerialization) apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.sqldelight) apply false
}

subprojects {
    val verifyNoPrereleaseDeps = tasks.register("verifyNoPrereleaseDeps") {
        group = "verification"
        description = "Fails if any resolved dependency version matches pre-release patterns."
        val targetConfigs = listOf(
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
                    val visited = mutableSetOf<org.gradle.api.artifacts.component.ComponentIdentifier>()
                    val found = mutableListOf<String>()
                    fun walk(comp: org.gradle.api.artifacts.result.ResolvedComponentResult) {
                        if (!visited.add(comp.id)) return
                        val id = comp.id
                        if (id is org.gradle.api.artifacts.component.ModuleComponentIdentifier) {
                            found.add("$cfgName|${id.group}:${id.module}|${id.version}")
                        }
                        comp.dependencies.forEach { dep ->
                            if (dep is org.gradle.api.artifacts.result.ResolvedDependencyResult) {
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
        inputs.property("resolvedCoordinates", allCoords)
        val prerelease = Regex("(?i)(alpha|beta|rc|dev|eap|snapshot|-m\\d)")
        doLast {
            val violations = allCoords.get()
                .filter { coord -> prerelease.containsMatchIn(coord.substringAfterLast('|')) }
                .sorted()
                .distinct()
            if (violations.isNotEmpty()) {
                throw org.gradle.api.GradleException(
                    "FORBIDDEN pre-release dependency versions detected in ${project.path}:\n" +
                        violations.joinToString("\n") { "  - $it" },
                )
            }
        }
    }
    tasks.matching { it.name == "check" }.configureEach {
        dependsOn(verifyNoPrereleaseDeps)
    }
}
