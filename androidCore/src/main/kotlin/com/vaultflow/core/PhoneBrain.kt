package com.vaultflow.core

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import android.util.Log
import android.widget.Toast
import com.vaultflow.shared.brain.BrainWiring
import com.vaultflow.shared.brain.UnconfiguredPlanner
import com.vaultflow.shared.brain.UnconfiguredReader
import com.vaultflow.shared.brain.install.InstalledModelState
import com.vaultflow.shared.brain.install.ModelByteSource
import com.vaultflow.shared.brain.install.ModelFileStore
import com.vaultflow.shared.brain.install.ModelWriter
import com.vaultflow.shared.brain.install.PhoneModelText
import com.vaultflow.shared.brain.install.PinnedModel
import com.vaultflow.shared.brain.install.PinnedModelInstaller
import com.vaultflow.shared.brain.install.PinnedModelManifest
import com.vaultflow.shared.brain.llm.BrainControl
import com.vaultflow.shared.brain.llm.BrainStatus
import com.vaultflow.shared.brain.llm.ModelStatus
import com.vaultflow.shared.brain.llm.ServerStatus
import com.vaultflow.shared.store.VaultFlowDatabase
import java.io.File
import java.io.FileOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** `filesDir/models/<id@version>/<file>`: written as `.part`, renamed on commit. App-private, no backup. */
class AndroidModelFileStore(private val root: File) : ModelFileStore {
    override fun begin(entry: PinnedModel): ModelWriter {
        val dir = File(root, entry.localModelId.map { if (it.isLetterOrDigit() || it in "._-@") it else '_' }.joinToString(""))
        check(dir.isDirectory || dir.mkdirs()) { "mkdir" }
        val part = File(dir, entry.file + ".part")
        val target = File(dir, entry.file)
        val out = FileOutputStream(part)
        return object : ModelWriter {
            override fun write(buf: ByteArray, len: Int) = out.write(buf, 0, len)

            override fun commit(): String {
                out.fd.sync()
                out.close()
                if (target.exists()) target.delete()
                check(part.renameTo(target)) { "rename" }
                return target.absolutePath
            }

            override fun abort() {
                runCatching { out.close() }
                part.delete()
            }
        }
    }

    override fun sizeOf(path: String): Long? = File(path).takeIf { it.isFile }?.length()
}

/**
 * Phone [BrainControl] (§3.1): no on-device LLM runtime yet (LiteRT-LM is not a dependency), so Ask
 * stays `planner_unavailable` and shows "AI model not installed — Install / Use Desk". Start opens the
 * SAF picker ([ModelInstallActivity]); the picked file is verified and copied by [PinnedModelInstaller].
 */
class PhoneBrainControl(
    private val app: Context,
    private val database: suspend () -> VaultFlowDatabase,
    private val clock: () -> Long = System::currentTimeMillis,
) : BrainControl {
    private val manifest = runCatching { app.assets.open(MANIFEST).use { PinnedModelManifest.parse(it.readBytes().decodeToString()) } }
        .getOrElse { PinnedModelManifest(emptyList()) }
    private val modelId = manifest.models.firstOrNull()?.id ?: "phone-model"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var installer: PinnedModelInstaller? = null
    private val _status = MutableStateFlow(BrainStatus(modelId = modelId, detail = PhoneModelText.initialDetail(manifest.models.any { it.isPinned })))
    override val status: StateFlow<BrainStatus> = _status.asStateFlow()

    private suspend fun installer(): PinnedModelInstaller = installer
        ?: PinnedModelInstaller(manifest, AndroidModelFileStore(File(app.filesDir, "models")), database().brainQueries, clock).also { installer = it }

    override suspend fun start(): BrainStatus {
        val s = refresh()
        if (s.model != ModelStatus.VERIFIED && s.model != ModelStatus.UNPINNED) { // unpinned: no picker dead end
            app.startActivity(Intent(app, ModelInstallActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        return s
    }

    override suspend fun stop(): BrainStatus = refresh()

    /**
     * Runtime wiring: no phone planner/reader yet. Ask relay (proposed): each Ask becomes `ask.requested`, answered
     * by the paired laptop over sync through the laptop's own gates (approvals come back as phone approval cards).
     */
    fun wiring() = BrainWiring(UnconfiguredPlanner(), UnconfiguredReader(), this, relayToPeer = true)

    override suspend fun refresh(): BrainStatus = lock.withLock {
        val s = when (installer().state(modelId)) {
            InstalledModelState.INSTALLED -> BrainStatus(modelId, ModelStatus.VERIFIED, ServerStatus.OFFLINE, detail = PhoneModelText.INSTALLED_NO_RUNTIME)
            InstalledModelState.UNPINNED -> BrainStatus(modelId, ModelStatus.UNPINNED, ServerStatus.OFFLINE, detail = PhoneModelText.UNPINNED)
            InstalledModelState.NOT_INSTALLED -> BrainStatus(modelId, ModelStatus.MISSING, ServerStatus.OFFLINE, detail = PhoneModelText.NOT_INSTALLED)
        }
        _status.value = s
        s
    }

    /** Verifies + copies a SAF-picked file in the background; result code goes to the Brain card, log and a toast. */
    fun installFrom(uri: Uri) {
        _status.value = _status.value.copy(model = ModelStatus.CHECKING, detail = PhoneModelText.INSTALLING)
        scope.launch {
            val code = lock.withLock {
                runCatching {
                    val name = displayName(uri) ?: return@runCatching "unknown_model"
                    val input = app.contentResolver.openInputStream(uri) ?: return@runCatching "io_error:open"
                    input.use { s -> installer().install(name, ModelByteSource { buf -> s.read(buf) }).code }
                }.getOrElse { "io_error:copy" }
            }
            Log.i(TAG, "MODEL_INSTALL result=$code") // code only, never a name or path
            refresh()
            if (code != "installed") _status.value = _status.value.copy(detail = PhoneModelText.refused(code))
            Handler(Looper.getMainLooper()).post { Toast.makeText(app, app.getString(R.string.model_install_result, code), Toast.LENGTH_LONG).show() }
        }
    }

    /** Content-free status line for the debug harness. */
    suspend fun statusLine(): String {
        val s = refresh()
        return "model=${s.modelId} state=${s.model.name} previous=${installer().previousVersions(modelId).size}"
    }

    private fun displayName(uri: Uri): String? =
        app.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    private companion object {
        const val MANIFEST = "brain/phone-models.json"
        const val TAG = "VF_BRAIN"
    }
}
