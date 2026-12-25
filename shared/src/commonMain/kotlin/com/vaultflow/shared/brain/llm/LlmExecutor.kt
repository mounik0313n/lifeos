package com.vaultflow.shared.brain.llm

import kotlinx.coroutines.flow.StateFlow

/**
 * Our own small LLM boundary (ARCHITECTURE §1 "LLM executor note"). Implementations:
 * `LlamaCppExecutor` (Desk, `127.0.0.1` only, shared/desktopMain) and, later, `LiteRtLmExecutor`
 * (Android). This file is pure commonMain: no network, no `java.*`.
 *
 * Executors never log prompt or response content: IDs, codes, token counts and latencies only.
 */
interface LlmExecutor {
    /** Stable identifier of the backing model, e.g. `qwen3-8b-q4_k_m@llama.cpp`. */
    val modelName: String

    suspend fun generate(request: LlmRequest): LlmResult
}

enum class LlmRole { SYSTEM, USER, ASSISTANT }

data class LlmMessage(val role: LlmRole, val content: String)

/**
 * One generation request. Either [messages] (the executor applies its model's chat template) or
 * [rawPrompt] (sent verbatim) must be set. [grammar] is GBNF; [jsonSchema] is a JSON-schema
 * string; at most one should be set.
 */
data class LlmRequest(
    val messages: List<LlmMessage> = emptyList(),
    val rawPrompt: String? = null,
    val grammar: String? = null,
    val jsonSchema: String? = null,
    val maxTokens: Int = 512,
    val temperature: Double = DEFAULT_TEMPERATURE,
    val stop: List<String> = emptyList(),
    val timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    /** Opaque correlation id for logs (never content). */
    val requestId: String = "",
) {
    init {
        require(messages.isNotEmpty() || rawPrompt != null) { "LlmRequest needs messages or rawPrompt" }
        require(maxTokens > 0) { "maxTokens must be > 0" }
        require(timeoutMs > 0) { "timeoutMs must be > 0" }
    }

    companion object {
        /** ARCHITECTURE §21 `brain.temperature`. */
        const val DEFAULT_TEMPERATURE: Double = 0.2
        const val DEFAULT_TIMEOUT_MS: Long = 120_000L
    }
}

sealed interface LlmResult {
    data class Success(
        val text: String,
        val promptTokens: Int,
        val completionTokens: Int,
        val latencyMs: Long,
        val tokensPerSecond: Double? = null,
    ) : LlmResult

    data class Failure(val error: LlmError, val latencyMs: Long) : LlmResult
}

/** Typed failures. [code] is a short machine code that is safe to log and show. */
sealed interface LlmError {
    val code: String

    /** Server not reachable / not running / refused / non-loopback host. */
    data class Unavailable(override val code: String) : LlmError

    data class Timeout(override val code: String = "timeout") : LlmError

    /** Server answered but the output was unusable (bad HTTP status, malformed body). */
    data class BadOutput(override val code: String) : LlmError
}

// ---- Brain runtime status (shown in the Ask tab's "Brain" section) ----

enum class ModelStatus {
    /** Not checked yet. */
    UNKNOWN,
    CHECKING,
    /** SHA-256 and size match the pinned manifest. */
    VERIFIED,
    /** Model file missing. */
    MISSING,
    /** File present but hash/size does not match the pinned manifest. Refused. */
    MISMATCH,
    /** Pinned manifest still carries the placeholder hash; refused until the owner pins it. */
    UNPINNED,
}

enum class ServerStatus { OFFLINE, STARTING, READY, FAILED }

data class BrainStatus(
    val modelId: String = "",
    val model: ModelStatus = ModelStatus.UNKNOWN,
    val server: ServerStatus = ServerStatus.OFFLINE,
    /** `true` when we attached to a server we did not launch. */
    val attached: Boolean = false,
    val lastLatencyMs: Long? = null,
    val lastTokensPerSecond: Double? = null,
    /** Short machine code describing the last problem (never content). */
    val detail: String? = null,
)

/**
 * Platform brain lifecycle (Desk: model installer + `llama-server` manager). Android has none yet.
 * The runtime only reads [status] and forwards Start/Stop/Verify intents.
 */
interface BrainControl {
    val status: StateFlow<BrainStatus>

    suspend fun start(): BrainStatus

    suspend fun stop(): BrainStatus

    /** Re-checks the model file (full SHA-256) and probes server health. */
    suspend fun refresh(): BrainStatus
}
