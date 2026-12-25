package com.vaultflow.shared

import com.vaultflow.shared.brain.llm.LlmError
import com.vaultflow.shared.brain.llm.LlmExecutor
import com.vaultflow.shared.brain.llm.LlmRequest
import com.vaultflow.shared.brain.llm.LlmResult

/** Test boundary fake for the LLM: scripted responses, captures every request. */
class FakeLlmExecutor(
    private val respond: (LlmRequest) -> LlmResult,
) : LlmExecutor {
    override val modelName: String = "fake-llm"
    val requests = mutableListOf<LlmRequest>()

    override suspend fun generate(request: LlmRequest): LlmResult {
        requests += request
        return respond(request)
    }

    /** Everything the model was shown across all calls (system + user + assistant). */
    fun allPromptText(): String = requests.joinToString("\n") { r ->
        (r.rawPrompt ?: "") + r.messages.joinToString("\n") { it.content }
    }

    companion object {
        fun ok(text: String) = LlmResult.Success(text, promptTokens = 10, completionTokens = 5, latencyMs = 3)

        fun scripted(vararg outputs: String): FakeLlmExecutor {
            var i = 0
            return FakeLlmExecutor { ok(outputs[minOf(i++, outputs.size - 1)]) }
        }

        fun failing(error: LlmError) = FakeLlmExecutor { LlmResult.Failure(error, 1) }
    }
}
