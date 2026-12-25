package com.vaultflow.shared.brain.embed

import kotlin.math.sqrt
import kotlinx.coroutines.flow.StateFlow

/**
 * Text-embedding boundary (ARCHITECTURE §12, §13). Pure commonMain: no network, no `java.*`.
 * Desk: `LlamaCppEmbedder` (second llama-server with `--embedding`, 127.0.0.1 only).
 * Android: none yet → retrieval degrades to FTS only and Reflex uses hashed n-gram features.
 *
 * Implementations never log input text or vectors (ids, counts, codes and timings only).
 * Every returned vector is [dims] long and L2-normalised AFTER truncation (Matryoshka).
 */
interface Embedder {
    /** Stable id of the embedding space, e.g. `embeddinggemma-300m-q8@256`. Rows of other models never mix. */
    val modelId: String
    val dims: Int

    suspend fun embed(inputs: List<EmbedInput>): EmbedResult
}

/** What a text is, so the embedder can apply its model's task prefixes. */
sealed interface EmbedInput {
    data class Query(val text: String) : EmbedInput

    data class Document(val title: String, val text: String) : EmbedInput
}

sealed interface EmbedResult {
    data class Success(val vectors: List<FloatArray>, val latencyMs: Long) : EmbedResult

    /** [code] is short and safe to log/show (`unavailable:connection_refused`, `timeout`, `bad_output:...`). */
    data class Failure(val code: String, val latencyMs: Long = 0L) : EmbedResult
}

/**
 * EmbeddingGemma prompt format (model card "Prompt instructions"):
 * query → `task: search result | query: {text}`, document → `title: {title|none} | text: {text}`.
 */
object EmbeddingGemmaFormat {
    fun render(input: EmbedInput): String = when (input) {
        is EmbedInput.Query -> "task: search result | query: ${input.text.trim()}"
        is EmbedInput.Document -> {
            val title = input.title.trim().ifEmpty { "none" }
            "title: $title | text: ${input.text.trim().ifEmpty { input.title.trim() }}"
        }
    }
}

object VectorMath {
    /** Matryoshka: keep the first [dims] components, then L2-normalise. Throws if too short or all-zero. */
    fun truncateNormalize(v: FloatArray, dims: Int): FloatArray {
        require(v.size >= dims) { "embedding has ${v.size} dims, need $dims" }
        val out = v.copyOf(dims)
        var s = 0.0
        for (x in out) s += x.toDouble() * x
        val n = sqrt(s)
        require(n > 1e-12 && !n.isNaN()) { "zero or NaN embedding" }
        for (i in out.indices) out[i] = (out[i] / n).toFloat()
        return out
    }

    /** Both inputs are unit vectors of equal length → cosine == dot. */
    fun dot(a: FloatArray, b: FloatArray): Float {
        require(a.size == b.size) { "dims differ" }
        var s = 0f
        for (i in a.indices) s += a[i] * b[i]
        return s
    }

    /** float32 little-endian (ARCHITECTURE §2.2 vec_map). */
    fun encodeF32Le(v: FloatArray): ByteArray {
        val out = ByteArray(v.size * 4)
        for (i in v.indices) {
            val bits = v[i].toRawBits()
            out[i * 4] = bits.toByte()
            out[i * 4 + 1] = (bits ushr 8).toByte()
            out[i * 4 + 2] = (bits ushr 16).toByte()
            out[i * 4 + 3] = (bits ushr 24).toByte()
        }
        return out
    }

    fun decodeF32Le(bytes: ByteArray): FloatArray {
        require(bytes.size % 4 == 0) { "blob length not a multiple of 4" }
        return FloatArray(bytes.size / 4) { i ->
            val b = i * 4
            val bits = (bytes[b].toInt() and 0xFF) or
                ((bytes[b + 1].toInt() and 0xFF) shl 8) or
                ((bytes[b + 2].toInt() and 0xFF) shl 16) or
                ((bytes[b + 3].toInt() and 0xFF) shl 24)
            Float.fromBits(bits)
        }
    }
}

enum class EmbedderState { OFF, MODEL_MISSING, STARTING, READY, FAILED }

data class EmbedderStatus(
    val modelId: String = "",
    val state: EmbedderState = EmbedderState.OFF,
    val lastLatencyMs: Long? = null,
    /** Short machine code (never content). */
    val detail: String? = null,
)

/** Platform lifecycle of the embedder (Desk: model check + second llama-server). */
interface EmbedderControl {
    val status: StateFlow<EmbedderStatus>

    suspend fun start(): EmbedderStatus

    suspend fun stop(): EmbedderStatus
}

/** What a composition root hands to `VaultFlowRuntime` for Slice 9a. Null embedder = FTS only. */
class RetrievalWiring(
    val embedder: Embedder?,
    val control: EmbedderControl? = null,
    /** Debounce between a write and background indexing (Flow A step 7). */
    val indexDebounceMs: Long = 2_000L,
)
