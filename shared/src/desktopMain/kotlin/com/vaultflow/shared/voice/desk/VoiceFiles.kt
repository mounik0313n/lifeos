package com.vaultflow.shared.voice.desk

import com.vaultflow.shared.brain.desk.ModelCheck
import com.vaultflow.shared.brain.desk.ModelInstaller
import com.vaultflow.shared.brain.desk.ModelManifest
import com.vaultflow.shared.brain.desk.ModelManifestEntry
import java.io.File
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The pinned voice manifest (`voice/voice-models.json`, same schema as `brain/models.json`; a
 * parallel file so the brain manifest and its strict parser stay untouched). Entries:
 * `bin/<file>` = whisper.cpp b5907 CPU build files (the zip matched GitHub's published SHA-256;
 * every file hash was taken from inside that verified zip), model ids for the speech + VAD models,
 * and `piper/...` placeholders that stay UNPINNED until Piper is actually installed and pinned.
 */
object VoiceManifest {
    const val RESOURCE = "/voice/voice-models.json"
    const val MODEL_SMALL_Q5_1 = "whisper-small-q5_1"
    const val MODEL_SILERO_VAD = "silero-vad-v5.1.2"
    const val BIN_PREFIX = "bin/"
    const val CLI = "bin/whisper-cli.exe"
    const val PIPER_EXE = "piper/piper.exe"
    const val PIPER_VOICE = "piper/voice"

    /** whisper-cli will not start without these. */
    val REQUIRED_BINARIES = listOf(CLI, "bin/whisper.dll", "bin/ggml.dll", "bin/ggml-base.dll")

    fun bundled(): ModelManifest {
        val text = VoiceManifest::class.java.getResourceAsStream(RESOURCE)?.use { it.readBytes().decodeToString() }
            ?: error("bundled $RESOURCE missing")
        return ModelManifest.parse(text)
    }

    fun binaries(manifest: ModelManifest): List<ModelManifestEntry> = manifest.models.filter { it.id.startsWith(BIN_PREFIX) }
}

enum class VoiceFilesState { NOT_CHECKED, VERIFIED, MISSING, HASH_MISMATCH, SIZE_MISMATCH, UNPINNED, FOREIGN_DLL }

/** Content-free status for the Voice settings section / tray / selftest. */
data class VoiceFilesStatus(
    val state: VoiceFilesState,
    /** Which file and why (file names and codes only). */
    val detail: String = "",
    val files: Int = 0,
    val hashMs: Long = 0,
) {
    val ok: Boolean get() = state == VoiceFilesState.VERIFIED

    /** Failure code for `SpeechToTextException` / `VoiceSession.preflight`. */
    val code: String get() = "stt_not_ready:${state.name.lowercase()}"
}

/**
 * Verifies the whisper binary, its DLLs and both models against the pinned voice manifest before
 * first use (streaming SHA-256 via the existing [ModelInstaller.verify]). Refuses on any mismatch,
 * and also refuses when the whisper folder contains a `ggml*.dll` that is not pinned (ggml's
 * backend loader would pick it up). Results are cached per (path, size, mtime) so the 190 MB
 * model is hashed once per process, and re-hashed if a file changes.
 */
class VoiceFilesVerifier(
    private val settings: () -> VoiceSettings,
    private val manifest: ModelManifest = VoiceManifest.bundled(),
    private val nowNs: () -> Long = System::nanoTime,
) {
    private val installer = ModelInstaller(manifest)
    private val mutex = Mutex()
    @Volatile private var cachedKey: String? = null

    @Volatile var status: VoiceFilesStatus = VoiceFilesStatus(VoiceFilesState.NOT_CHECKED)
        private set

    /** Returns the cached result while no file changed; otherwise re-verifies. */
    suspend fun ensure(): VoiceFilesStatus = mutex.withLock {
        val key = fingerprint()
        if (key == cachedKey && status.state != VoiceFilesState.NOT_CHECKED) return@withLock status
        val result = verifyNow()
        status = result
        cachedKey = key
        result
    }

    /** Forces a full re-hash (settings "Re-check" button). */
    suspend fun recheck(): VoiceFilesStatus = mutex.withLock {
        val result = verifyNow()
        status = result
        cachedKey = fingerprint()
        result
    }

    fun cliFile(): File = File(settings().whisperDir, "whisper-cli.exe")

    private fun targets(): List<Pair<String, File>> {
        val s = settings()
        val dir = File(s.whisperDir)
        val bins = VoiceManifest.binaries(manifest).filter { it.id in VoiceManifest.REQUIRED_BINARIES || File(dir, it.file).isFile }
        return listOf(s.modelId to File(s.modelPath), s.vadModelId to File(s.vadModelPath)) + bins.map { it.id to File(dir, it.file) }
    }

    private fun fingerprint(): String {
        val dir = File(settings().whisperDir)
        val extra = dir.listFiles()?.filter { it.name.lowercase().let { n -> n.startsWith("ggml") && n.endsWith(".dll") } }
            ?.sortedBy { it.name }?.joinToString(";") { it.name } ?: ""
        return targets().joinToString("|") { (id, f) -> "$id=${f.absolutePath}:${f.length()}:${f.lastModified()}" } + "#" + extra
    }

    private fun verifyNow(): VoiceFilesStatus {
        val t0 = nowNs()
        val s = settings()
        val dir = File(s.whisperDir)
        val pinnedDllNames = VoiceManifest.binaries(manifest).map { it.file.lowercase() }.toSet()
        val foreign = dir.listFiles()?.filter { f ->
            val n = f.name.lowercase()
            n.startsWith("ggml") && n.endsWith(".dll") && n !in pinnedDllNames
        }.orEmpty()
        val cpuVariants = dir.listFiles()?.count { it.name.lowercase().startsWith("ggml-cpu-") && it.name.lowercase().endsWith(".dll") } ?: 0
        val list = targets()
        for ((id, file) in list) {
            val check = installer.verify(id, file)
            val name = file.name
            val failed = when (check) {
                is ModelCheck.Verified -> null
                is ModelCheck.Missing -> VoiceFilesStatus(VoiceFilesState.MISSING, "$name missing")
                is ModelCheck.SizeMismatch -> VoiceFilesStatus(VoiceFilesState.SIZE_MISMATCH, "$name size ${check.actual} != pinned ${check.expected}")
                is ModelCheck.HashMismatch -> VoiceFilesStatus(VoiceFilesState.HASH_MISMATCH, "$name sha256 ${check.actual.take(12)}… != pinned ${check.expected.take(12)}…")
                is ModelCheck.Unpinned -> VoiceFilesStatus(VoiceFilesState.UNPINNED, "$id has no pinned sha256")
                is ModelCheck.UnknownModel -> VoiceFilesStatus(VoiceFilesState.UNPINNED, "$id not in voice manifest")
            }
            if (failed != null) return failed.copy(hashMs = (nowNs() - t0) / 1_000_000)
        }
        if (foreign.isNotEmpty()) {
            return VoiceFilesStatus(VoiceFilesState.FOREIGN_DLL, "unpinned ${foreign.first().name} in whisper folder", hashMs = (nowNs() - t0) / 1_000_000)
        }
        if (cpuVariants == 0) {
            return VoiceFilesStatus(VoiceFilesState.MISSING, "no ggml-cpu-*.dll in whisper folder", hashMs = (nowNs() - t0) / 1_000_000)
        }
        return VoiceFilesStatus(VoiceFilesState.VERIFIED, "${list.size} files pinned", files = list.size, hashMs = (nowNs() - t0) / 1_000_000)
    }
}
