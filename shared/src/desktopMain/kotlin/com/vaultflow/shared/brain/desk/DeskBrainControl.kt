package com.vaultflow.shared.brain.desk

import com.vaultflow.shared.brain.BrainWiring
import com.vaultflow.shared.brain.ExternalActions
import com.vaultflow.shared.brain.LlmPlanner
import com.vaultflow.shared.brain.LlmReader
import com.vaultflow.shared.brain.NoExternalActions
import com.vaultflow.shared.brain.SkillRegistry
import com.vaultflow.shared.brain.llm.BrainControl
import com.vaultflow.shared.brain.llm.BrainStatus
import com.vaultflow.shared.brain.llm.LlmError
import com.vaultflow.shared.brain.llm.LlmResult
import com.vaultflow.shared.brain.llm.ModelStatus
import com.vaultflow.shared.brain.llm.ServerStatus
import com.vaultflow.shared.store.BrainQueries
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Desk composition of the local brain: [ModelInstaller] (pinned SHA-256) + [LlamaServerManager]
 * (127.0.0.1 child process) + [LlamaCppExecutor]. Refuses to launch a model that is not VERIFIED.
 * [brainQueries] is supplied lazily because the DB opens asynchronously in `VaultFlowRuntime`.
 */
class DeskBrainControl(
    private val settings: BrainSettings,
    private val manifest: ModelManifest,
    private val brainQueries: suspend () -> BrainQueries,
    clockNowMs: () -> Long = System::currentTimeMillis,
    log: (String) -> Unit = {},
    /** OS boundary of the llama-server child (real by default; tests fake the process, never the gates). */
    launchEnv: LlamaLaunchEnv = LlamaLaunchEnv(),
) : BrainControl {
    private val _status = MutableStateFlow(BrainStatus(modelId = settings.modelId))
    override val status: StateFlow<BrainStatus> = _status.asStateFlow()
    private val lock = Mutex()
    private val installer = ModelInstaller(manifest, clockNowMs)

    val executor: LlamaCppExecutor = LlamaCppExecutor(
        baseUrl = settings.baseUrl,
        modelName = "${settings.modelId}@llama.cpp",
        onResult = ::onLlmResult,
        log = log,
        apiKey = { manager.apiKey() },
    )
    val manager: LlamaServerManager = LlamaServerManager(settings, health = { executor.health() }, env = launchEnv)

    /** Wiring handed to `VaultFlowRuntime` (Flow B). */
    fun wiring(
        /** Slice 8d: EXTERNAL-local ids configured by the owner (Desk settings); shown to the planner only if any. */
        external: ExternalActions = NoExternalActions,
        clock: () -> Long = System::currentTimeMillis,
    ): BrainWiring {
        val planner = LlmPlanner(
            executor,
            clock,
            maxTokens = LlmPlanner.DESK_MAX_TOKENS,
            budgetMs = LlmPlanner.DESK_BUDGET_MS,
            skill = SkillRegistry.ASSISTANT_DESK,
            externalIds = {
                listOf(ProcessExternalActions.TOOL_RUN_SCRIPT, ProcessExternalActions.TOOL_OPEN_WORKSPACE)
                    .associateWith { external.allowlist(it).toList() }
            },
        )
        warmPlanner = planner
        return BrainWiring(
            planner = planner,
            reader = LlmReader(executor),
            control = this,
            skill = SkillRegistry.ASSISTANT_DESK,
        )
    }

    /** Planner whose prompt prefix is warmed after every start (the one handed to the runtime). */
    @Volatile
    private var warmPlanner: LlmPlanner? = null

    /** Last warm-up time in ms (null = not run or failed). Selftests and the perf audit read it. */
    @Volatile
    var lastWarmUpMs: Long? = null
        private set

    /** App start: cheap model check + health probe; optional auto-start. */
    suspend fun initialize() {
        checkModel(full = false)
        probe()
        if (settings.autoStart && _status.value.server != ServerStatus.READY) start()
    }

    override suspend fun start(): BrainStatus = lock.withLock {
        val model = if (_status.value.model == ModelStatus.VERIFIED) ModelStatus.VERIFIED else checkModel(full = false)
        if (model != ModelStatus.VERIFIED) {
            _status.update { it.copy(server = ServerStatus.FAILED, detail = "model_${model.name.lowercase()}") }
            return _status.value
        }
        _status.update { it.copy(server = ServerStatus.STARTING, detail = null) }
        when (val r = withContext(Dispatchers.IO) { manager.start() }) {
            is ServerStart.Started -> {
                // Overnight round: prime the planner prefix in llama-server's KV cache so the first Ask is warm.
                lastWarmUpMs = (warmPlanner ?: (wiring().planner as LlmPlanner)).warmUp()
                val warm = lastWarmUpMs?.let { ";warm_ms=$it" } ?: ""
                _status.update { it.copy(server = ServerStatus.READY, attached = false, detail = "load_ms=${r.loadMs}$warm") }
            }
            is ServerStart.Failed -> _status.update { it.copy(server = ServerStatus.FAILED, attached = false, detail = LlamaServerManager.describe(r.code)) }
        }
        _status.value
    }

    override suspend fun stop(): BrainStatus = lock.withLock {
        val stopped = withContext(Dispatchers.IO) { manager.stop() }
        if (stopped) {
            _status.update { it.copy(server = ServerStatus.OFFLINE, attached = false, detail = null) }
        } else {
            _status.update { it.copy(server = ServerStatus.OFFLINE, attached = false) }
        }
        _status.value
    }

    override suspend fun refresh(): BrainStatus = lock.withLock {
        checkModel(full = true)
        probe()
        _status.value
    }

    /** Stops an owned server synchronously (shutdown hook / window close). */
    fun shutdown() {
        manager.stop()
    }

    /** Health of OUR server only: the executor refuses to probe anything while we own no process (T19). */
    private suspend fun probe() {
        val ok = executor.health()
        _status.update {
            when {
                ok -> it.copy(server = ServerStatus.READY, attached = false)
                it.server == ServerStatus.STARTING -> it
                else -> it.copy(server = ServerStatus.OFFLINE, attached = false)
            }
        }
    }

    private suspend fun checkModel(full: Boolean): ModelStatus {
        _status.update { it.copy(model = ModelStatus.CHECKING) }
        val file = File(settings.modelPath)
        val queries = brainQueries()
        val check = withContext(Dispatchers.IO) {
            (if (full) null else installer.fastCheck(settings.modelId, file, queries))
                ?: installer.install(settings.modelId, file, queries)
        }
        val model = when (check) {
            is ModelCheck.Verified -> ModelStatus.VERIFIED
            is ModelCheck.Missing -> ModelStatus.MISSING
            is ModelCheck.SizeMismatch, is ModelCheck.HashMismatch, is ModelCheck.UnknownModel -> ModelStatus.MISMATCH
            is ModelCheck.Unpinned -> ModelStatus.UNPINNED
        }
        _status.update { it.copy(model = model, detail = if (model == ModelStatus.VERIFIED) it.detail else check::class.simpleName) }
        return model
    }

    private fun onLlmResult(r: LlmResult) {
        when (r) {
            is LlmResult.Success -> _status.update {
                it.copy(lastLatencyMs = r.latencyMs, lastTokensPerSecond = r.tokensPerSecond, server = ServerStatus.READY)
            }
            is LlmResult.Failure -> _status.update {
                if (r.error is LlmError.Unavailable) it.copy(server = ServerStatus.OFFLINE, detail = r.error.code) else it.copy(detail = r.error.code)
            }
        }
    }
}
