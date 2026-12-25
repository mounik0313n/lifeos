package com.vaultflow.shared.brain.desk

import com.vaultflow.shared.store.BrainQueries
import java.io.File
import java.security.MessageDigest
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class ModelManifestEntry(
    val id: String,
    val file: String,
    val size: Long,
    val sha256: String,
    val version: String,
) {
    /** False while the manifest still carries a placeholder instead of a real SHA-256. */
    val isPinned: Boolean get() = sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' }

    val localModelId: String get() = "$id@$version"
}

@Serializable
data class ModelManifest(val models: List<ModelManifestEntry>) {
    fun entry(id: String): ModelManifestEntry? = models.firstOrNull { it.id == id }

    companion object {
        const val RESOURCE = "/brain/models.json"
        private val json = Json { ignoreUnknownKeys = false }

        fun parse(text: String): ModelManifest = json.decodeFromString(serializer(), text)

        /** The pinned manifest bundled in the Desk/shared JVM resources. */
        fun bundled(): ModelManifest {
            val text = ModelManifest::class.java.getResourceAsStream(RESOURCE)?.use { it.readBytes().decodeToString() }
                ?: error("bundled $RESOURCE missing")
            return parse(text)
        }
    }
}

sealed interface ModelCheck {
    data class Verified(val entry: ModelManifestEntry, val file: File, val hashed: Boolean) : ModelCheck
    data class Missing(val path: String) : ModelCheck
    data class SizeMismatch(val expected: Long, val actual: Long) : ModelCheck
    data class HashMismatch(val expected: String, val actual: String) : ModelCheck
    data class Unpinned(val id: String) : ModelCheck
    data class UnknownModel(val id: String) : ModelCheck
}

/**
 * ARCHITECTURE §3.1 model installer, Desk flavour: the file stays where the owner put it
 * (5 GB; no copy), is verified by STREAMING SHA-256 against the pinned manifest (size first, so a
 * truncated/oversized file is refused without hashing), and is recorded in device-local
 * `local_models`. Installing a new version activates it and keeps the previous row (inactive)
 * for rollback; promotion gating on brain evals is Slice 9c.
 */
class ModelInstaller(
    private val manifest: ModelManifest,
    private val clockNowMs: () -> Long = System::currentTimeMillis,
) {
    fun verify(modelId: String, file: File): ModelCheck {
        val entry = manifest.entry(modelId) ?: return ModelCheck.UnknownModel(modelId)
        if (!entry.isPinned) return ModelCheck.Unpinned(entry.id)
        if (!file.isFile) return ModelCheck.Missing(file.path)
        val size = file.length()
        if (size != entry.size) return ModelCheck.SizeMismatch(entry.size, size)
        val actual = sha256(file)
        return if (actual == entry.sha256) ModelCheck.Verified(entry, file, hashed = true) else ModelCheck.HashMismatch(entry.sha256, actual)
    }

    /**
     * Cheap re-check on app start: if `local_models` already holds this exact file + size + pinned
     * hash as the active model, trust it without re-hashing (full re-verify via [install]).
     */
    fun fastCheck(modelId: String, file: File, queries: BrainQueries): ModelCheck? {
        val entry = manifest.entry(modelId) ?: return ModelCheck.UnknownModel(modelId)
        if (!entry.isPinned) return ModelCheck.Unpinned(entry.id)
        if (!file.isFile) return ModelCheck.Missing(file.path)
        // Per model id (Slice 9a: the chat model and the embedder are both active at once).
        val row = activeRowFor(entry.id, queries) ?: return null
        val same = row.id == entry.localModelId && row.file_ == file.absolutePath &&
            row.sha256 == entry.sha256 && row.size == entry.size && file.length() == entry.size
        return if (same) ModelCheck.Verified(entry, file, hashed = false) else null
    }

    /** Full verify; on success records/activates the model in `local_models` (previous rows kept). */
    fun install(modelId: String, file: File, queries: BrainQueries): ModelCheck {
        val check = verify(modelId, file)
        if (check is ModelCheck.Verified) {
            queries.transaction {
                // Deactivate only older versions of THIS model id; other models stay active.
                for (old in queries.selectLocalModels().executeAsList()) {
                    if (old.active == 1L && old.id.startsWith("${check.entry.id}@") && old.id != check.entry.localModelId) {
                        queries.upsertLocalModel(old.id, old.file_, old.sha256, old.size, old.version, old.installed_at, 0L)
                    }
                }
                queries.upsertLocalModel(
                    id = check.entry.localModelId,
                    file_ = file.absolutePath,
                    sha256 = check.entry.sha256,
                    size = check.entry.size,
                    version = check.entry.version,
                    installed_at = clockNowMs(),
                    active = 1L,
                )
            }
        }
        return check
    }

    /** The active `local_models` row for manifest id [id] (rows are keyed `"<id>@<version>"`). */
    fun activeRowFor(id: String, queries: BrainQueries) =
        queries.selectLocalModels().executeAsList().firstOrNull { it.active == 1L && it.id.startsWith("$id@") }

    companion object {
        private const val BUFFER = 8 * 1024 * 1024

        fun sha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(BUFFER)
            file.inputStream().use { input ->
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
