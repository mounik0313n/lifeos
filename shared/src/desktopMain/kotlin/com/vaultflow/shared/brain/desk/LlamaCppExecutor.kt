package com.vaultflow.shared.brain.desk

import com.vaultflow.shared.brain.llm.LlmError
import com.vaultflow.shared.brain.llm.LlmExecutor
import com.vaultflow.shared.brain.llm.LlmMessage
import com.vaultflow.shared.brain.llm.LlmRequest
import com.vaultflow.shared.brain.llm.LlmResult
import com.vaultflow.shared.brain.llm.LlmRole
import java.io.IOException
import java.net.ConnectException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpConnectTimeoutException
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.net.http.HttpTimeoutException
import java.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** Chat template applied by the executor (llama-server `/completion` takes a raw prompt). */
fun interface PromptTemplate {
    fun render(messages: List<LlmMessage>): String
}

/**
 * Qwen3 ChatML with thinking DISABLED: the assistant turn is pre-filled with an empty
 * `<think>\n\n</think>\n\n` block (same as the official template with `enable_thinking=false`).
 */
object Qwen3ChatMl : PromptTemplate {
    val STOP = listOf("<|im_end|>", "<|endoftext|>")

    override fun render(messages: List<LlmMessage>): String = buildString {
        for (m in messages) {
            val role = when (m.role) {
                LlmRole.SYSTEM -> "system"
                LlmRole.USER -> "user"
                LlmRole.ASSISTANT -> "assistant"
            }
            append("<|im_start|>").append(role).append('\n').append(m.content).append("<|im_end|>\n")
        }
        append("<|im_start|>assistant\n<think>\n\n</think>\n\n")
    }
}

/**
 * Desk [LlmExecutor] over llama.cpp `llama-server` (ARCHITECTURE §19: bound to 127.0.0.1).
 * - Refuses any base URL whose host is not a loopback IP literal (`127.0.0.1` / `[::1]`);
 *   `localhost` is refused too (hosts-file remapping), and no proxy / no redirects are used.
 * - POST `/completion` with the raw templated prompt plus `grammar` (GBNF) or `json_schema`.
 * - Never logs prompt or response content: [log] receives request ids, codes and timings only.
 * - T19/T20: when [apiKey] is supplied (Desk composition), every request carries `Authorization: Bearer <key>`
 *   and NO request is sent while it returns null (no server of ours is running: never talk to a squatter).
 */
class LlamaCppExecutor(
    baseUrl: String,
    override val modelName: String,
    private val template: PromptTemplate = Qwen3ChatMl,
    private val onResult: (LlmResult) -> Unit = {},
    private val log: (String) -> Unit = {},
    private val nanoTime: () -> Long = System::nanoTime,
    private val apiKey: (() -> String?)? = null,
) : LlmExecutor {
    private val base: URI = requireLoopback(baseUrl)
    private val client: HttpClient = HttpClient.newBuilder()
        .proxy(HttpClient.Builder.NO_PROXY)
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(3))
        .version(HttpClient.Version.HTTP_1_1)
        .build()
    private val json = Json { ignoreUnknownKeys = true }

    val baseUri: URI get() = base

    /** `GET /health` → true only on HTTP 200 (`503` while the model is loading). */
    suspend fun health(timeoutMs: Long = 2_000L): Boolean = try {
        val auth = authHeader()
        if (auth == NOT_OWNED) {
            false
        } else {
            val req = HttpRequest.newBuilder(base.resolve("/health")).timeout(Duration.ofMillis(timeoutMs)).GET().withAuth(auth).build()
            client.sendAsync(req, HttpResponse.BodyHandlers.discarding()).await().statusCode() == 200
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    /** null = no auth configured; [NOT_OWNED] = auth required but no server of ours is running. */
    private fun authHeader(): String? {
        val supplier = apiKey ?: return null
        return supplier()?.let { "Bearer $it" } ?: NOT_OWNED
    }

    private fun HttpRequest.Builder.withAuth(auth: String?): HttpRequest.Builder =
        if (auth != null && auth != NOT_OWNED) header("Authorization", auth) else this

    override suspend fun generate(request: LlmRequest): LlmResult {
        val start = nanoTime()
        val result = try {
            send(request, start)
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpConnectTimeoutException) {
            LlmResult.Failure(LlmError.Unavailable("connect_timeout"), elapsed(start))
        } catch (e: HttpTimeoutException) {
            LlmResult.Failure(LlmError.Timeout(), elapsed(start))
        } catch (e: ConnectException) {
            LlmResult.Failure(LlmError.Unavailable("connection_refused"), elapsed(start))
        } catch (e: IOException) {
            val cause = e.cause
            if (cause is ConnectException) {
                LlmResult.Failure(LlmError.Unavailable("connection_refused"), elapsed(start))
            } else {
                LlmResult.Failure(LlmError.Unavailable("io_${e::class.simpleName}"), elapsed(start))
            }
        }
        when (result) {
            is LlmResult.Success -> log(
                "llm id=${request.requestId} ok ms=${result.latencyMs} prompt_tok=${result.promptTokens} " +
                    "gen_tok=${result.completionTokens} tps=${result.tokensPerSecond}",
            )
            is LlmResult.Failure -> log("llm id=${request.requestId} fail code=${result.error.code} ms=${result.latencyMs}")
        }
        onResult(result)
        return result
    }

    /** Request body (exposed for tests). Contains the prompt: never log it. */
    fun buildBody(request: LlmRequest): String {
        val prompt = request.rawPrompt ?: template.render(request.messages)
        val stops = (request.stop + if (request.rawPrompt == null) Qwen3ChatMl.STOP else emptyList()).distinct()
        val body = buildJsonObject {
            put("prompt", prompt)
            put("n_predict", request.maxTokens)
            put("temperature", request.temperature)
            put("seed", SEED)
            put("cache_prompt", true)
            put("stream", false)
            put("stop", JsonArray(stops.map(::JsonPrimitive)))
            request.grammar?.let { put("grammar", it) }
            request.jsonSchema?.let { put("json_schema", json.parseToJsonElement(it)) }
        }
        return body.toString()
    }

    private suspend fun send(request: LlmRequest, start: Long): LlmResult {
        val auth = authHeader()
        if (auth == NOT_OWNED) return LlmResult.Failure(LlmError.Unavailable(SERVER_NOT_OWNED), elapsed(start))
        val http = HttpRequest.newBuilder(base.resolve("/completion"))
            .timeout(Duration.ofMillis(request.timeoutMs))
            .header("Content-Type", "application/json")
            .withAuth(auth)
            .POST(HttpRequest.BodyPublishers.ofString(buildBody(request)))
            .build()
        val resp = client.sendAsync(http, HttpResponse.BodyHandlers.ofString()).await()
        val ms = elapsed(start)
        return when (resp.statusCode()) {
            200 -> parse(resp.body(), ms, request.maxTokens)
            401, 403 -> LlmResult.Failure(LlmError.Unavailable("unauthorized"), ms)
            503 -> LlmResult.Failure(LlmError.Unavailable("loading"), ms)
            else -> LlmResult.Failure(LlmError.BadOutput("http_${resp.statusCode()}"), ms)
        }
    }

    private fun parse(body: String, ms: Long, maxTokens: Int): LlmResult {
        val obj: JsonObject = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: return LlmResult.Failure(LlmError.BadOutput("body_not_json"), ms)
        // Overnight round (real-model QA): a generation cut by the context window (stop_type "limit" before n_predict,
        // or a truncated prompt) is not a model answer; the planner shrinks its prompt and retries.
        val stopType = (obj["stop_type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val predicted = obj["tokens_predicted"]?.jsonPrimitive?.intOrNull ?: 0
        val truncated = (obj["truncated"] as? JsonPrimitive)?.content == "true"
        if (truncated || (stopType == "limit" && predicted < maxTokens)) return LlmResult.Failure(LlmError.BadOutput(CONTEXT_FULL), ms)
        val content = (obj["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return LlmResult.Failure(LlmError.BadOutput("no_content"), ms)
        val timings = obj["timings"] as? JsonObject
        return LlmResult.Success(
            text = content,
            promptTokens = obj["tokens_evaluated"]?.jsonPrimitive?.intOrNull ?: 0,
            completionTokens = obj["tokens_predicted"]?.jsonPrimitive?.intOrNull ?: 0,
            latencyMs = ms,
            tokensPerSecond = timings?.get("predicted_per_second")?.jsonPrimitive?.doubleOrNull,
        )
    }

    private fun elapsed(start: Long): Long = (nanoTime() - start) / 1_000_000L

    companion object {
        const val SEED = 42

        /** Failure code when the Desk composition has no server of its own running (never sent anywhere). */
        const val SERVER_NOT_OWNED = "server_not_owned"

        /** Failure code: the prompt filled the context window (treated like HTTP 400 by the planner: shrink + retry). */
        const val CONTEXT_FULL = "context_full"
        internal const val NOT_OWNED = "\u0000not-owned"

        /** Throws [IllegalArgumentException] unless [url] is `http://127.0.0.1[:port]` or `http://[::1][:port]`. */
        fun requireLoopback(url: String): URI {
            val uri = try {
                URI(url.trim())
            } catch (e: Exception) {
                throw IllegalArgumentException("invalid llama-server URL")
            }
            require(uri.scheme == "http") { "llama-server URL must be http on loopback" }
            require(uri.rawUserInfo == null) { "llama-server URL must not carry user info" }
            require(uri.host == "127.0.0.1" || uri.host == "[::1]") { "llama-server host must be 127.0.0.1 or [::1]" }
            require(uri.rawPath.isNullOrEmpty() || uri.rawPath == "/") { "llama-server URL must not carry a path" }
            return URI("http", null, uri.host, uri.port, "/", null, null)
        }
    }
}
