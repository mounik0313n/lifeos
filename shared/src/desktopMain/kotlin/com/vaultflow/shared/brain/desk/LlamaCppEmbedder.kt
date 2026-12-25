package com.vaultflow.shared.brain.desk

import com.vaultflow.shared.brain.embed.EmbedInput
import com.vaultflow.shared.brain.embed.EmbedResult
import com.vaultflow.shared.brain.embed.Embedder
import com.vaultflow.shared.brain.embed.EmbedderControl
import com.vaultflow.shared.brain.embed.EmbedderState
import com.vaultflow.shared.brain.embed.EmbedderStatus
import com.vaultflow.shared.brain.embed.EmbeddingGemmaFormat
import com.vaultflow.shared.brain.embed.VectorMath
import com.vaultflow.shared.store.BrainQueries
import java.io.File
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Desk device-local embedder settings (`<profile>/embedder.json`, NOT synced). A SECOND llama-server
 * (`--embedding`) on its own loopback port, separate from the chat model's `brain.json`.
 */
@Serializable
data class EmbedderSettings(
    val llamaServerPath: String = "C:\\Dev\\lifeos-models\\llama\\llama-server.exe",
    val modelPath: String = "C:\\Dev\\lifeos-models\\embeddinggemma-300M-Q8_0.gguf",
    /** Manifest entry id in the bundled `brain/models.json`. */
    val modelId: String = "embeddinggemma-300m-q8",
    val port: Int = 18090,
    val gpuLayers: Int = 99,
    val contextSize: Int = 2048,
    /** Matryoshka truncation (ARCHITECTURE §13/§21 `embed_dims: 256`). */
    val dims: Int = 256,
    /** EmbeddingGemma is small (~0.5 GB VRAM): start it with the Desk app when the file is verified. */
    val autoStart: Boolean = true,
    val startupTimeoutSec: Int = 120,
    val batchSize: Int = 16,
) {
    val baseUrl: String get() = "http://127.0.0.1:$port"

    /** Reuses [LlamaServerManager] unchanged: same loopback-only launch, plus the embedding flags. */
    fun asServerSettings(): BrainSettings = BrainSettings(
        llamaServerPath = llamaServerPath,
        modelPath = modelPath,
        modelId = modelId,
        port = port,
        gpuLayers = gpuLayers,
        contextSize = contextSize,
        autoStart = autoStart,
        startupTimeoutSec = startupTimeoutSec,
        extraArgs = listOf("--embedding", "--pooling", "mean", "-ub", contextSize.toString(), "-b", contextSize.toString()),
    )
}

object EmbedderSettingsStore {
    const val FILE_NAME = "embedder.json"
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

    fun loadOrCreate(profileDir: File): EmbedderSettings {
        val f = File(profileDir, FILE_NAME)
        if (f.isFile) {
            runCatching { return json.decodeFromString(EmbedderSettings.serializer(), f.readText(Charsets.UTF_8)) }
            return EmbedderSettings()
        }
        val defaults = EmbedderSettings()
        profileDir.mkdirs()
        f.writeText(json.encodeToString(EmbedderSettings.serializer(), defaults), Charsets.UTF_8)
        return defaults
    }
}

/**
 * [Embedder] over llama.cpp `POST /v1/embeddings` (verified on b13368: `{"data":[{"index","embedding"}]}`,
 * 768-d for EmbeddingGemma-300M). Each vector is truncated to [dims] and re-L2-normalised (Matryoshka).
 * Loopback only (reuses [LlamaCppExecutor.requireLoopback]), no proxy, no redirects. Never logs text or vectors.
 */
class LlamaCppEmbedder(
    baseUrl: String,
    override val modelId: String,
    override val dims: Int = 256,
    private val batchSize: Int = 16,
    private val timeoutMs: Long = 30_000L,
    private val onResult: (EmbedResult) -> Unit = {},
    private val nanoTime: () -> Long = System::nanoTime,
    /** T19/T20: Bearer key of OUR embedding server; while it returns null nothing is sent (see [LlamaCppExecutor]). */
    private val apiKey: (() -> String?)? = null,
) : Embedder {
    private val base: URI = LlamaCppExecutor.requireLoopback(baseUrl)
    private val client: HttpClient = HttpClient.newBuilder()
        .proxy(HttpClient.Builder.NO_PROXY)
        .followRedirects(HttpClient.Redirect.NEVER)
        .connectTimeout(Duration.ofSeconds(3))
        .version(HttpClient.Version.HTTP_1_1)
        .build()
    private val json = Json { ignoreUnknownKeys = true }

    val baseUri: URI get() = base

    suspend fun health(timeoutMs: Long = 2_000L): Boolean = try {
        val auth = authHeader()
        if (auth == LlamaCppExecutor.NOT_OWNED) {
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

    override suspend fun embed(inputs: List<EmbedInput>): EmbedResult {
        val start = nanoTime()
        if (inputs.isEmpty()) return EmbedResult.Success(emptyList(), 0)
        val out = ArrayList<FloatArray>(inputs.size)
        val result = try {
            var failure: EmbedResult.Failure? = null
            for (chunk in inputs.chunked(batchSize.coerceAtLeast(1))) {
                when (val r = sendBatch(chunk, start)) {
                    is EmbedResult.Success -> out += r.vectors
                    is EmbedResult.Failure -> {
                        failure = r
                        break
                    }
                }
            }
            failure ?: EmbedResult.Success(out, elapsed(start))
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpConnectTimeoutException) {
            EmbedResult.Failure("unavailable:connect_timeout", elapsed(start))
        } catch (e: HttpTimeoutException) {
            EmbedResult.Failure("timeout", elapsed(start))
        } catch (e: ConnectException) {
            EmbedResult.Failure("unavailable:connection_refused", elapsed(start))
        } catch (e: IOException) {
            val code = if (e.cause is ConnectException) "unavailable:connection_refused" else "unavailable:io_${e::class.simpleName}"
            EmbedResult.Failure(code, elapsed(start))
        }
        onResult(result)
        return result
    }

    /** Request body (exposed for tests). Contains item text: never log it. */
    fun buildBody(chunk: List<EmbedInput>): String = buildJsonObject {
        put("input", JsonArray(chunk.map { JsonPrimitive(EmbeddingGemmaFormat.render(it)) }))
        put("encoding_format", "float")
    }.toString()

    private fun authHeader(): String? {
        val supplier = apiKey ?: return null
        return supplier()?.let { "Bearer $it" } ?: LlamaCppExecutor.NOT_OWNED
    }

    private fun HttpRequest.Builder.withAuth(auth: String?): HttpRequest.Builder =
        if (auth != null && auth != LlamaCppExecutor.NOT_OWNED) header("Authorization", auth) else this

    private suspend fun sendBatch(chunk: List<EmbedInput>, start: Long): EmbedResult {
        val auth = authHeader()
        if (auth == LlamaCppExecutor.NOT_OWNED) return EmbedResult.Failure("unavailable:${LlamaCppExecutor.SERVER_NOT_OWNED}", elapsed(start))
        val http = HttpRequest.newBuilder(base.resolve("/v1/embeddings"))
            .timeout(Duration.ofMillis(timeoutMs))
            .header("Content-Type", "application/json")
            .withAuth(auth)
            .POST(HttpRequest.BodyPublishers.ofString(buildBody(chunk)))
            .build()
        val resp = client.sendAsync(http, HttpResponse.BodyHandlers.ofString()).await()
        return when (resp.statusCode()) {
            200 -> parse(resp.body(), chunk.size, elapsed(start))
            401, 403 -> EmbedResult.Failure("unavailable:unauthorized", elapsed(start))
            503 -> EmbedResult.Failure("unavailable:loading", elapsed(start))
            else -> EmbedResult.Failure("bad_output:http_${resp.statusCode()}", elapsed(start))
        }
    }

    private fun parse(body: String, expected: Int, ms: Long): EmbedResult {
        val obj: JsonObject = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull()
            ?: return EmbedResult.Failure("bad_output:body_not_json", ms)
        val data = runCatching { obj["data"]!!.jsonArray }.getOrNull() ?: return EmbedResult.Failure("bad_output:no_data", ms)
        if (data.size != expected) return EmbedResult.Failure("bad_output:count", ms)
        val byIndex = arrayOfNulls<FloatArray>(expected)
        for ((pos, el) in data.withIndex()) {
            val o = el as? JsonObject ?: return EmbedResult.Failure("bad_output:item", ms)
            val idx = o["index"]?.jsonPrimitive?.intOrNull ?: pos
            if (idx !in 0 until expected || byIndex[idx] != null) return EmbedResult.Failure("bad_output:index", ms)
            val arr = (o["embedding"] as? JsonArray) ?: return EmbedResult.Failure("bad_output:embedding", ms)
            if (arr.size < dims) return EmbedResult.Failure("bad_output:dims", ms)
            val v = FloatArray(arr.size)
            for (i in arr.indices) {
                v[i] = (arr[i] as? JsonPrimitive)?.doubleOrNull?.toFloat() ?: return EmbedResult.Failure("bad_output:value", ms)
            }
            byIndex[idx] = runCatching { VectorMath.truncateNormalize(v, dims) }.getOrNull()
                ?: return EmbedResult.Failure("bad_output:zero_vector", ms)
        }
        return EmbedResult.Success(byIndex.map { it!! }, ms)
    }

    private fun elapsed(start: Long): Long = (nanoTime() - start) / 1_000_000L
}

/**
 * Desk composition of the embedder: [ModelInstaller] (pinned SHA-256, per-model activation) +
 * [LlamaServerManager] (second 127.0.0.1 child process, stopped only by its own handle) + [LlamaCppEmbedder].
 * Refuses to launch a model that is not VERIFIED.
 */
class DeskEmbedderControl(
    private val settings: EmbedderSettings,
    manifest: ModelManifest,
    private val brainQueries: suspend () -> BrainQueries,
    clockNowMs: () -> Long = System::currentTimeMillis,
    launchEnv: LlamaLaunchEnv = LlamaLaunchEnv(),
) : EmbedderControl {
    private val _status = MutableStateFlow(EmbedderStatus(modelId = settings.modelId, state = EmbedderState.OFF))
    override val status: StateFlow<EmbedderStatus> = _status.asStateFlow()
    private val lock = Mutex()
    private val installer = ModelInstaller(manifest, clockNowMs)

    val embedder: LlamaCppEmbedder = LlamaCppEmbedder(
        baseUrl = settings.baseUrl,
        modelId = "${settings.modelId}@${settings.dims}",
        dims = settings.dims,
        batchSize = settings.batchSize,
        onResult = ::onResult,
        apiKey = { manager.apiKey() },
    )
    val manager: LlamaServerManager = LlamaServerManager(settings.asServerSettings(), health = { embedder.health() }, env = launchEnv)

    /** T19: never attaches to a server already on the port; starts our own (pinned, keyed) one if enabled. */
    suspend fun initialize() {
        if (settings.autoStart) start()
    }

    override suspend fun start(): EmbedderStatus = lock.withLock {
        if (!checkModel()) return _status.value
        _status.update { it.copy(state = EmbedderState.STARTING, detail = null) }
        when (val r = withContext(Dispatchers.IO) { manager.start() }) {
            is ServerStart.Started -> _status.update { it.copy(state = EmbedderState.READY, detail = "load_ms=${r.loadMs}") }
            is ServerStart.Failed -> _status.update { it.copy(state = EmbedderState.FAILED, detail = LlamaServerManager.describe(r.code)) }
        }
        _status.value
    }

    override suspend fun stop(): EmbedderStatus = lock.withLock {
        withContext(Dispatchers.IO) { manager.stop() }
        _status.update { it.copy(state = EmbedderState.OFF, detail = null) }
        _status.value
    }

    /** Stops an owned server synchronously (shutdown hook / window close). */
    fun shutdown() {
        manager.stop()
    }

    private suspend fun checkModel(): Boolean {
        val file = File(settings.modelPath)
        val q = brainQueries()
        val check = withContext(Dispatchers.IO) {
            installer.fastCheck(settings.modelId, file, q) ?: installer.install(settings.modelId, file, q)
        }
        if (check is ModelCheck.Verified) return true
        val state = if (check is ModelCheck.Missing) EmbedderState.MODEL_MISSING else EmbedderState.FAILED
        _status.update { it.copy(state = state, detail = check::class.simpleName) }
        return false
    }

    private fun onResult(r: EmbedResult) {
        when (r) {
            is EmbedResult.Success -> _status.update { it.copy(lastLatencyMs = r.latencyMs) }
            is EmbedResult.Failure -> if (r.code == "unavailable:connection_refused" || r.code == "unavailable:${LlamaCppExecutor.SERVER_NOT_OWNED}") {
                _status.update { it.copy(state = EmbedderState.FAILED, detail = r.code) }
            }
        }
    }
}
