package com.vaultflow.shared.brain.desk

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * T21: the pinned llama.cpp binary manifest (`brain/llama-binaries.json`, same schema and strict parser
 * as `brain/models.json`). Ids are `bin/<file>`: `llama-server.exe` plus EVERY `.dll` that ships in the
 * owner's llama folder (llama-server.exe is a 10 KB stub that loads `llama-server-impl.dll`, ggml loads
 * its CPU/CUDA backends from the same folder at run time, and Windows searches the exe folder first).
 */
object LlamaBinaryManifest {
    const val RESOURCE = "/brain/llama-binaries.json"
    const val BIN_PREFIX = "bin/"
    const val SERVER_EXE = "llama-server.exe"

    /** llama-server will not start without these (checked even if the manifest were trimmed). */
    val REQUIRED = listOf(SERVER_EXE, "llama-server-impl.dll", "llama-common.dll", "llama.dll", "ggml.dll", "ggml-base.dll")

    fun bundled(): ModelManifest {
        val text = LlamaBinaryManifest::class.java.getResourceAsStream(RESOURCE)?.use { it.readBytes().decodeToString() }
            ?: error("bundled $RESOURCE missing")
        return ModelManifest.parse(text)
    }
}

enum class LlamaBinaryState { VERIFIED, MISSING, SIZE_MISMATCH, HASH_MISMATCH, UNPINNED, FOREIGN_DLL }

/** Content-free result (file names and codes only) for the brain status line / selftest / Guardian. */
data class LlamaBinaryStatus(val state: LlamaBinaryState, val detail: String = "", val files: Int = 0, val hashMs: Long = 0) {
    val ok: Boolean get() = state == LlamaBinaryState.VERIFIED

    /** `ServerStart.Failed` code; the prefix is what the UI and Guardian key on. */
    val code: String get() = "llama_binary_untrusted:${state.name.lowercase()}"

    companion object {
        /** Test seam only: a launcher-faked server has no binaries to hash. */
        val VERIFIED_FOR_TESTS = LlamaBinaryStatus(LlamaBinaryState.VERIFIED, "test")
    }
}

/**
 * Verifies `llama-server.exe` and every DLL next to it against [manifest] by streaming SHA-256
 * ([ModelInstaller.verify]) BEFORE each launch. Refuses on any mismatch, on a missing required file, and on
 * any `.dll` in the folder that is not pinned (it could be side-loaded). Results are cached per
 * (path, size, mtime) of every file so the ~0.8 GB of CUDA DLLs is hashed once per process, and re-hashed
 * when anything in the folder changes. Shared by the chat and embedder managers (same folder).
 */
class LlamaBinaryVerifier(private val manifest: ModelManifest = LlamaBinaryManifest.bundled()) {
    private val installer = ModelInstaller(manifest)
    private val cache = ConcurrentHashMap<String, LlamaBinaryStatus>()

    @Synchronized
    fun verify(serverExe: File): LlamaBinaryStatus {
        val dir = serverExe.absoluteFile.parentFile ?: return LlamaBinaryStatus(LlamaBinaryState.MISSING, "no folder")
        val key = fingerprint(serverExe, dir)
        cache[key]?.let { return it }
        val result = verifyNow(serverExe, dir)
        if (result.ok) cache[key] = result else cache.clear()
        return result
    }

    private fun dlls(dir: File): List<File> =
        dir.listFiles()?.filter { it.isFile && it.name.lowercase().endsWith(".dll") }?.sortedBy { it.name.lowercase() }.orEmpty()

    private fun fingerprint(exe: File, dir: File): String =
        (listOf(exe) + dlls(dir)).joinToString("|") { "${it.absolutePath}:${it.length()}:${it.lastModified()}" }

    private fun verifyNow(exe: File, dir: File): LlamaBinaryStatus {
        val t0 = System.nanoTime()
        fun done(s: LlamaBinaryStatus) = s.copy(hashMs = (System.nanoTime() - t0) / 1_000_000)
        if (!exe.isFile) return done(LlamaBinaryStatus(LlamaBinaryState.MISSING, "${exe.name} missing"))
        if (!exe.name.equals(LlamaBinaryManifest.SERVER_EXE, ignoreCase = true)) {
            return done(LlamaBinaryStatus(LlamaBinaryState.UNPINNED, "${exe.name} is not ${LlamaBinaryManifest.SERVER_EXE}"))
        }
        val pinned = manifest.models.filter { it.id.startsWith(LlamaBinaryManifest.BIN_PREFIX) }.associateBy { it.file.lowercase() }
        val present = dlls(dir)
        val foreign = present.firstOrNull { it.name.lowercase() !in pinned }
        if (foreign != null) return done(LlamaBinaryStatus(LlamaBinaryState.FOREIGN_DLL, "unpinned ${foreign.name} in llama folder"))
        for (req in LlamaBinaryManifest.REQUIRED) {
            if (!File(dir, req).isFile) return done(LlamaBinaryStatus(LlamaBinaryState.MISSING, "$req missing"))
        }
        val targets = listOf(exe) + present
        for (f in targets) {
            val entry = pinned[f.name.lowercase()] ?: return done(LlamaBinaryStatus(LlamaBinaryState.UNPINNED, "${f.name} not in llama manifest"))
            val failed = when (val c = installer.verify(entry.id, f)) {
                is ModelCheck.Verified -> null
                is ModelCheck.Missing -> LlamaBinaryStatus(LlamaBinaryState.MISSING, "${f.name} missing")
                is ModelCheck.SizeMismatch -> LlamaBinaryStatus(LlamaBinaryState.SIZE_MISMATCH, "${f.name} size ${c.actual} != pinned ${c.expected}")
                is ModelCheck.HashMismatch ->
                    LlamaBinaryStatus(LlamaBinaryState.HASH_MISMATCH, "${f.name} sha256 ${c.actual.take(12)}… != pinned ${c.expected.take(12)}…")
                is ModelCheck.Unpinned, is ModelCheck.UnknownModel -> LlamaBinaryStatus(LlamaBinaryState.UNPINNED, "${f.name} has no pinned sha256")
            }
            if (failed != null) return done(failed)
        }
        return done(LlamaBinaryStatus(LlamaBinaryState.VERIFIED, "${targets.size} files pinned", files = targets.size))
    }

    companion object {
        /** One verifier (one cache) per process for the bundled manifest. */
        val shared: LlamaBinaryVerifier by lazy { LlamaBinaryVerifier() }
    }
}
