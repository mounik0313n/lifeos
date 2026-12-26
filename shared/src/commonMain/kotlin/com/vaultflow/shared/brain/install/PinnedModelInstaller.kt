package com.vaultflow.shared.brain.install

import com.vaultflow.shared.store.BrainQueries
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.kotlincrypto.hash.sha2.SHA256

/** One pinned model file (ARCHITECTURE §3.1): id, file name, exact size, SHA-256, version. */
@Serializable
data class PinnedModel(
    val id: String,
    val file: String,
    val size: Long,
    val sha256: String,
    val version: String,
) {
    /** False while the manifest still carries a placeholder instead of a real lowercase SHA-256 hex. */
    val isPinned: Boolean get() = size > 0 && sha256.length == 64 && sha256.all { it in '0'..'9' || it in 'a'..'f' }

    /** `local_models.id` for this exact version. */
    val localModelId: String get() = "$id@$version"
}

@Serializable
data class PinnedModelManifest(val models: List<PinnedModel>) {
    fun entry(id: String): PinnedModel? = models.firstOrNull { it.id == id }

    fun entryForFile(fileName: String): PinnedModel? = models.firstOrNull { it.file == fileName }

    companion object {
        private val json = Json { ignoreUnknownKeys = false }

        fun parse(text: String): PinnedModelManifest = json.decodeFromString(serializer(), text)
    }
}

/** Pull-style byte source (Android: the SAF InputStream). Returns bytes read, or -1 at end of stream. */
fun interface ModelByteSource {
    fun read(buf: ByteArray): Int
}

/** App-private destination. Android: `filesDir/models/<id@version>/<file>` via a `.part` file + rename. */
interface ModelFileStore {
    /** Starts a fresh partial file for [entry]; throws on I/O failure. */
    fun begin(entry: PinnedModel): ModelWriter

    /** Size of the installed file at [path], or null when it is missing. */
    fun sizeOf(path: String): Long?
}

interface ModelWriter {
    fun write(buf: ByteArray, len: Int)

    /** Atomically moves the partial file into place; returns its final path. */
    fun commit(): String

    /** Deletes the partial file (refusal or error). Never touches an installed version. */
    fun abort()
}

sealed interface ModelInstallResult {
    data class Installed(val entry: PinnedModel, val path: String) : ModelInstallResult
    data class UnknownModel(val fileName: String) : ModelInstallResult
    data class Unpinned(val id: String) : ModelInstallResult
    data class VersionMismatch(val expected: String, val pinned: String) : ModelInstallResult
    data class SizeMismatch(val expected: Long, val actual: Long) : ModelInstallResult
    data class HashMismatch(val expected: String, val actual: String) : ModelInstallResult
    data class IoError(val reason: String) : ModelInstallResult

    /** Short machine code, safe to log and show (never content, never a path). */
    val code: String
        get() = when (this) {
            is Installed -> "installed"
            is UnknownModel -> "unknown_model"
            is Unpinned -> "unpinned"
            is VersionMismatch -> "version_mismatch"
            is SizeMismatch -> if (actual < expected) "truncated" else "oversized"
            is HashMismatch -> "hash_mismatch"
            is IoError -> "io_error:$reason"
        }
}

/** Phone Brain card / Ask texts for the §3.1 installer state (no content, no paths). */
object PhoneModelText {
    const val NOT_INSTALLED = "Model not installed — Install / Use your laptop"
    const val UNPINNED = "Phone model hash not pinned yet (assets/brain/phone-models.json) · Use your laptop"
    const val INSTALLING = "Checking SHA-256 and copying the model file…"
    const val INSTALLED_NO_RUNTIME = "Model installed and verified · on-phone runtime not built yet · Use your laptop"
    private const val REFUSED = "Model file refused"
    const val ASK_NOT_INSTALLED = "Model not installed on this phone · Install model · or use your laptop"
    const val INSTALL_ACTION = "Install model"
    const val ASK_NO_RUNTIME = "The model file is installed, but the on-phone runtime is not built yet. Use your laptop for now. Nothing was changed."
    /** Phone, while `phone-models.json` still carries the owner placeholders: no Install / Start / Verify dead end. */
    const val ASK_NOT_SET_UP = "Ask works through your laptop when synced"

    fun refused(code: String): String = "$REFUSED ($code) · nothing was installed · $NOT_INSTALLED"

    /** True when the Ask banner should carry the [INSTALL_ACTION] button (→ `AskIntent.BrainStart` → SAF picker). */
    fun offersInstall(message: String?): Boolean = message == ASK_NOT_INSTALLED

    /**
     * Capability gate for the Brain card's Start / Verify: hidden while the phone manifest is unpinned (nothing
     * could be installed or verified). Any other status (Desk llama.cpp, a pinned phone manifest) keeps them.
     */
    fun showsBrainControls(detail: String?): Boolean = detail != UNPINNED

    /** Initial phone status before the first refresh: unpinned when no manifest entry carries a real hash. */
    fun initialDetail(anyPinned: Boolean): String = if (anyPinned) NOT_INSTALLED else UNPINNED

    /** Ask banner for a phone Brain status detail; null for any other platform's status. */
    fun askMessage(detail: String?): String? = when {
        detail == null -> null
        detail == UNPINNED -> ASK_NOT_SET_UP
        detail == NOT_INSTALLED || detail.startsWith(REFUSED) -> ASK_NOT_INSTALLED
        detail == INSTALLED_NO_RUNTIME -> ASK_NO_RUNTIME
        else -> null
    }
}

/** What the phone Brain card shows for one manifest id. */
enum class InstalledModelState { NOT_INSTALLED, INSTALLED, UNPINNED }

/**
 * ARCHITECTURE §3.1 model installer, phone flavour (pure; host-tested). CORE never fetches: the
 * bytes arrive from a Storage Access Framework pick as a [ModelByteSource]. They are copied into
 * app-private storage WHILE hashing (one pass; stops as soon as the file is longer than pinned),
 * refused on unknown name / unpinned entry / wrong version / wrong size / wrong SHA-256 (the
 * partial file is deleted), then committed and recorded in device-local `local_models`
 * (NOT event-sourced, NOT synced). Older versions of the same id stay on disk and in
 * `local_models` (inactive) so a bad new version can be rolled back; eval-gated promotion is §15.
 */
class PinnedModelInstaller(
    private val manifest: PinnedModelManifest,
    private val store: ModelFileStore,
    private val queries: BrainQueries,
    private val clockNowMs: () -> Long,
) {
    /**
     * @param fileName display name of the picked file; selects the manifest entry.
     * @param expectedVersion when set (a specific version was requested), the pinned version must equal it.
     */
    fun install(fileName: String, source: ModelByteSource, expectedVersion: String? = null): ModelInstallResult {
        val entry = manifest.entryForFile(fileName) ?: return ModelInstallResult.UnknownModel(fileName)
        if (!entry.isPinned) return ModelInstallResult.Unpinned(entry.id)
        if (expectedVersion != null && expectedVersion != entry.version) {
            return ModelInstallResult.VersionMismatch(expectedVersion, entry.version)
        }
        val writer = try {
            store.begin(entry)
        } catch (e: Exception) {
            return ModelInstallResult.IoError("begin")
        }
        val refused = try {
            copyAndCheck(entry, source, writer)
        } catch (e: Exception) {
            ModelInstallResult.IoError("copy")
        }
        if (refused != null) {
            runCatching { writer.abort() }
            return refused
        }
        val path = try {
            writer.commit()
        } catch (e: Exception) {
            runCatching { writer.abort() }
            return ModelInstallResult.IoError("commit")
        }
        record(entry, path)
        return ModelInstallResult.Installed(entry, path)
    }

    /** Returns a refusal, or null when size and SHA-256 match exactly. */
    private fun copyAndCheck(entry: PinnedModel, source: ModelByteSource, writer: ModelWriter): ModelInstallResult? {
        val md = SHA256()
        val buf = ByteArray(BUFFER)
        var total = 0L
        while (true) {
            val n = source.read(buf)
            if (n < 0) break
            if (n == 0) continue
            total += n
            if (total > entry.size) return ModelInstallResult.SizeMismatch(entry.size, total)
            md.update(buf, 0, n)
            writer.write(buf, n)
        }
        if (total != entry.size) return ModelInstallResult.SizeMismatch(entry.size, total)
        val actual = hex(md.digest())
        return if (actual == entry.sha256) null else ModelInstallResult.HashMismatch(entry.sha256, actual)
    }

    private fun record(entry: PinnedModel, path: String) {
        queries.transaction {
            for (old in queries.selectLocalModels().executeAsList()) {
                if (old.active == 1L && old.id.startsWith("${entry.id}@") && old.id != entry.localModelId) {
                    queries.upsertLocalModel(old.id, old.file_, old.sha256, old.size, old.version, old.installed_at, 0L)
                }
            }
            queries.upsertLocalModel(entry.localModelId, path, entry.sha256, entry.size, entry.version, clockNowMs(), 1L)
        }
    }

    /**
     * Cheap check (app start, Brain card): the active `local_models` row for [id] is exactly the
     * pinned version, size and hash, and its file is present with that size. Returns its path.
     */
    fun activePath(id: String): String? {
        val entry = manifest.entry(id) ?: return null
        if (!entry.isPinned) return null
        val row = queries.selectLocalModels().executeAsList().firstOrNull { it.active == 1L && it.id.startsWith("$id@") } ?: return null
        val ok = row.id == entry.localModelId && row.sha256 == entry.sha256 && row.size == entry.size &&
            store.sizeOf(row.file_) == entry.size
        return if (ok) row.file_ else null
    }

    fun state(id: String): InstalledModelState {
        val entry = manifest.entry(id) ?: return InstalledModelState.NOT_INSTALLED
        if (!entry.isPinned) return InstalledModelState.UNPINNED
        return if (activePath(id) != null) InstalledModelState.INSTALLED else InstalledModelState.NOT_INSTALLED
    }

    /** Inactive rows kept for rollback (same id, other versions). */
    fun previousVersions(id: String): List<String> =
        queries.selectLocalModels().executeAsList().filter { it.active == 0L && it.id.startsWith("$id@") }.map { it.version }

    companion object {
        private const val BUFFER = 1024 * 1024

        fun hex(digest: ByteArray): String {
            val chars = "0123456789abcdef"
            return buildString(digest.size * 2) {
                for (b in digest) {
                    val v = b.toInt() and 0xFF
                    append(chars[v ushr 4])
                    append(chars[v and 0x0F])
                }
            }
        }
    }
}
