package com.vaultflow.buildlogic

import java.io.File
import java.security.MessageDigest
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.ConfigurableFileCollection
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.ListProperty
import org.gradle.api.provider.Property
import org.gradle.api.tasks.Input
import org.gradle.api.tasks.InputDirectory
import org.gradle.api.tasks.InputFile
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.Optional
import org.gradle.api.tasks.OutputFile
import org.gradle.api.tasks.PathSensitive
import org.gradle.api.tasks.PathSensitivity
import org.gradle.api.tasks.TaskAction

/** Base for H4 source scanners: a file collection plus the repo root used only to print relative paths. */
abstract class SourceScanTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val sources: ConfigurableFileCollection

    @get:Internal
    abstract val repoRoot: DirectoryProperty

    protected fun sourceTexts(): List<SourceText> {
        val root = repoRoot.get().asFile
        return sources.files.filter { it.isFile }.sortedBy { it.path }
            .map { SourceText(it.relativeTo(root).invariantSeparatorsPath, it.readText(Charsets.UTF_8)) }
    }

    protected fun fail(title: String, violations: List<String>) {
        if (violations.isNotEmpty()) {
            throw GradleException("$title\n" + violations.joinToString("\n") { "  - $it" })
        }
    }
}

abstract class AllowlistedScanTask : SourceScanTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val allowlistFile: RegularFileProperty

    protected fun allowlist(): List<AllowEntry> {
        val f = allowlistFile.get().asFile
        val entries = AuditChecks.parseAllowlist(f.name, f.readLines(Charsets.UTF_8))
        val root = repoRoot.get().asFile
        entries.filter { it.value.contains('/') && !File(root, it.value).isFile }.forEach {
            logger.warn("${f.name}: stale entry (file not found): ${it.value}")
        }
        return entries
    }
}

abstract class VerifyCommonMainPureTask : SourceScanTask() {
    @TaskAction
    fun verify() = fail(
        "FORBIDDEN java.*/javax.*/android.* reference in a common source set (commonMain must stay pure):",
        AuditChecks.findCommonMainImpurities(sourceTexts()),
    )
}

abstract class VerifyLoopbackHttpTask : AllowlistedScanTask() {
    @TaskAction
    fun verify() = fail(
        "FORBIDDEN HTTP client / remote URL outside the loopback guard (config/audit/loopback-http-allowlist.txt):",
        AuditChecks.findRawHttp(sourceTexts(), allowlist()),
    )
}

abstract class VerifyServerSocketsBoundTask : AllowlistedScanTask() {
    @TaskAction
    fun verify() = fail(
        "FORBIDDEN listening socket without an explicit non-wildcard bind address (config/audit/server-socket-allowlist.txt):",
        AuditChecks.findUnboundServerSockets(sourceTexts(), allowlist()),
    )
}

abstract class VerifyNoShellExecTask : AllowlistedScanTask() {
    @TaskAction
    fun verify() = fail(
        "FORBIDDEN shell execution in app code (config/audit/process-allowlist.txt):",
        AuditChecks.findShellExec(sourceTexts(), allowlist()),
    )
}

abstract class VerifyNoContentLoggingTask : AllowlistedScanTask() {
    @TaskAction
    fun verify() = fail(
        "FORBIDDEN content in log/print calls (ARCHITECTURE s19: ids and codes only; config/audit/content-logging-allowlist.txt):",
        AuditChecks.findContentLogging(sourceTexts(), allowlist()),
    )
}

abstract class VerifyIcuSafeRegexTask : SourceScanTask() {
    @TaskAction
    fun verify() = fail(
        "FORBIDDEN ICU-unsafe regex literal (Android's ICU engine rejects a bare '{' / '}' the JVM accepts; escape it as \\{ / \\}):",
        AuditChecks.findIcuUnsafeRegex(sourceTexts()),
    )
}

abstract class VerifyNoTelemetrySourcesTask : SourceScanTask() {
    @TaskAction
    fun verify() = fail(
        "FORBIDDEN telemetry/analytics/crash-reporting SDK reference in sources, manifests or build scripts:",
        AuditChecks.findTelemetryInSources(sourceTexts()),
    )
}

/** Uses `git ls-files` / `git check-ignore` (build tooling only, never app code). */
abstract class VerifyNoSecretsInRepoTask : DefaultTask() {
    @get:Internal
    abstract val repoRoot: DirectoryProperty

    private fun git(root: File, vararg args: String): Pair<Int, String> {
        val p = ProcessBuilder(listOf("git") + args).directory(root).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader(Charsets.UTF_8).readText()
        return p.waitFor() to out
    }

    @TaskAction
    fun verify() {
        val root = repoRoot.get().asFile
        val (code, out) = git(root, "ls-files", "-z")
        if (code != 0) throw GradleException("verifyNoSecretsInRepo: git ls-files failed: $out")
        val tracked = out.split('\u0000').filter { it.isNotBlank() }
        val violations = AuditChecks.findSecretViolations(
            tracked = tracked,
            isIgnored = { path -> git(root, "check-ignore", "--no-index", "-q", path).first == 0 },
            readText = { rel ->
                val f = File(root, rel)
                if (!f.isFile || f.length() > 2_000_000) {
                    null
                } else {
                    val bytes = f.readBytes()
                    if (bytes.take(8000).any { it.toInt() == 0 }) null else String(bytes, Charsets.UTF_8)
                }
            },
        )
        if (violations.isNotEmpty()) {
            throw GradleException(
                "FORBIDDEN secret/data files tracked, missing .gitignore coverage, or key material in tracked files:\n" +
                    violations.joinToString("\n") { "  - $it" },
            )
        }
    }
}

abstract class VerifyCoreManifestPermissionsTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val mergedManifest: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val allowlistFile: RegularFileProperty

    @get:Input
    abstract val applicationId: Property<String>

    @TaskAction
    fun verify() {
        val allow = AuditChecks.parseAllowlist("permission-allowlist.txt", allowlistFile.get().asFile.readLines(Charsets.UTF_8))
        val v = AuditChecks.findPermissionViolations(mergedManifest.get().asFile, allow, applicationId.get())
        if (v.isNotEmpty()) {
            throw GradleException("CORE merged-manifest permission violations:\n" + v.joinToString("\n") { "  - $it" })
        }
    }
}

abstract class VerifyAuditGuardSelfTestsTask : DefaultTask() {
    @get:InputDirectory
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val fixtureDir: DirectoryProperty

    @TaskAction
    fun verify() {
        val n = AuditChecks.verifySelfTests(fixtureDir.get().asFile)
        logger.lifecycle("H4 audit guard self-tests: $n negative/clean fixture checks passed")
    }
}

/**
 * Per-project SBOM fragment: one line per resolved external artifact,
 * `group|name|version|type|sha256|<project>:<configuration>`, written from the resolved files.
 */
abstract class SbomFragmentTask : DefaultTask() {
    @get:Input
    abstract val coordinates: ListProperty<String>

    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val artifactFiles: ConfigurableFileCollection

    @get:OutputFile
    abstract val output: RegularFileProperty

    @TaskAction
    fun write() {
        // coordinates entries: "<config>|<group>|<name>|<version>|<absolutePath>"
        val lines = coordinates.get().map { entry ->
            val p = entry.split('|')
            val file = File(p[4])
            val type = file.extension.ifEmpty { "jar" }
            val sha = sha256(file)
            "${p[1]}|${p[2]}|${p[3]}|$type|$sha|${p[0]}"
        }.distinct().sorted()
        output.get().asFile.apply { parentFile.mkdirs() }.writeText(lines.joinToString("\n", postfix = "\n"), Charsets.UTF_8)
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}

/**
 * Aggregates all fragments into one CycloneDX 1.5 JSON (`build/reports/sbom/vaultflow-sbom.cdx.json`).
 * Deterministic: no timestamp, sorted components, serial number derived from the content hash.
 */
abstract class AggregateSbomTask : DefaultTask() {
    @get:InputFiles
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val fragments: ConfigurableFileCollection

    @get:InputFile
    @get:Optional
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val modelsManifest: RegularFileProperty

    @get:Input
    abstract val appVersion: Property<String>

    @get:OutputFile
    abstract val output: RegularFileProperty

    @get:OutputFile
    abstract val componentList: RegularFileProperty

    private fun esc(s: String) = buildString {
        for (c in s) when (c) {
            '"' -> append("\\\""); '\\' -> append("\\\\"); '\n' -> append("\\n"); '\r' -> append("\\r"); '\t' -> append("\\t")
            else -> if (c < ' ') append("\\u%04x".format(c.code)) else append(c)
        }
    }

    @TaskAction
    fun write() {
        data class Comp(val group: String, val name: String, val version: String, val type: String, val sha: String)
        val usedBy = sortedMapOf<String, MutableSet<String>>()
        val comps = sortedMapOf<String, Comp>()
        fragments.files.filter { it.isFile }.sortedBy { it.path }.forEach { f ->
            f.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.forEach { line ->
                val p = line.split('|')
                val c = Comp(p[0], p[1], p[2], p[3], p[4])
                val key = "pkg:maven/${c.group}/${c.name}@${c.version}?type=${c.type}"
                comps[key] = c
                usedBy.getOrPut(key) { sortedSetOf() }.add(p[5])
            }
        }
        val models = mutableListOf<Triple<String, String, String>>() // id, version, sha
        modelsManifest.orNull?.asFile?.takeIf { it.isFile }?.readText(Charsets.UTF_8)?.let { text ->
            Regex("""\{[^{}]*"id"\s*:\s*"([^"]+)"[^{}]*\}""").findAll(text).forEach { m ->
                val block = m.value
                val sha = Regex(""""sha256"\s*:\s*"([0-9a-f]{64})"""").find(block)?.groupValues?.get(1) ?: return@forEach
                val ver = Regex(""""version"\s*:\s*"([^"]*)"""").find(block)?.groupValues?.get(1) ?: ""
                models.add(Triple(m.groupValues[1], ver, sha))
            }
        }
        val body = StringBuilder()
        val entries = comps.map { (ref, c) ->
            """    {"type":"library","bom-ref":"${esc(ref)}","group":"${esc(c.group)}","name":"${esc(c.name)}","version":"${esc(c.version)}",""" +
                """"purl":"${esc(ref)}","hashes":[{"alg":"SHA-256","content":"${c.sha}"}],""" +
                """"properties":[{"name":"vaultflow:usedBy","value":"${esc(usedBy.getValue(ref).joinToString(","))}"}]}"""
        } + models.sortedBy { it.first }.map { (id, ver, sha) ->
            """    {"type":"machine-learning-model","bom-ref":"model:${esc(id)}","name":"${esc(id)}","version":"${esc(ver)}",""" +
                """"hashes":[{"alg":"SHA-256","content":"$sha"}],"properties":[{"name":"vaultflow:source","value":"pinned in shared/src/desktopMain/resources/brain/models.json; file lives outside the repo"}]}"""
        }
        body.append(entries.joinToString(",\n"))
        val digest = MessageDigest.getInstance("SHA-256").digest(body.toString().toByteArray(Charsets.UTF_8))
        val h = digest.joinToString("") { "%02x".format(it) }
        val serial = "${h.substring(0, 8)}-${h.substring(8, 12)}-5${h.substring(13, 16)}-a${h.substring(17, 20)}-${h.substring(20, 32)}"
        val json = buildString {
            append("{\n")
            append("  \"bomFormat\": \"CycloneDX\",\n  \"specVersion\": \"1.5\",\n")
            append("  \"serialNumber\": \"urn:uuid:$serial\",\n  \"version\": 1,\n")
            append("  \"metadata\": {\"tools\":[{\"vendor\":\"VaultFlow\",\"name\":\"build-logic AggregateSbomTask\",\"version\":\"1\"}],")
            append("\"component\":{\"type\":\"application\",\"bom-ref\":\"vaultflow\",\"name\":\"VaultFlow\",\"version\":\"${esc(appVersion.get())}\"},")
            append("\"properties\":[{\"name\":\"vaultflow:scope\",\"value\":\"runtime classpaths of androidCore, androidLink (debug+release), desk, shared(desktop); plus pinned model files\"}]},\n")
            append("  \"components\": [\n").append(body).append("\n  ]\n}\n")
        }
        output.get().asFile.apply { parentFile.mkdirs() }.writeText(json, Charsets.UTF_8)
        componentList.get().asFile.apply { parentFile.mkdirs() }
            .writeText(comps.values.map { "${it.group}:${it.name}:${it.version}" }.distinct().sorted().joinToString("\n", postfix = "\n"), Charsets.UTF_8)
        logger.lifecycle("SBOM: ${comps.size} library components + ${models.size} models -> ${output.get().asFile}")
    }
}
