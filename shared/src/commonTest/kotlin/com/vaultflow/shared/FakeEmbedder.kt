package com.vaultflow.shared

import com.vaultflow.shared.brain.embed.EmbedInput
import com.vaultflow.shared.brain.embed.EmbedResult
import com.vaultflow.shared.brain.embed.Embedder
import com.vaultflow.shared.brain.embed.EmbeddingGemmaFormat
import com.vaultflow.shared.brain.embed.VectorMath
import com.vaultflow.shared.brain.reflex.ReflexFeatures

/**
 * Deterministic test [Embedder] (true boundary fake). Vectors = hashed char-3-grams of the rendered
 * EmbeddingGemma prompt with the task prefixes stripped, plus an optional synonym map so tests can
 * model "meaning" explicitly. NOT a quality proxy: numbers from it are labelled as such.
 */
class FakeEmbedder(
    override val modelId: String = "fake-embed@256",
    override val dims: Int = 256,
    private val synonyms: Map<String, String> = emptyMap(),
) : Embedder {
    var calls = 0
        private set
    var embedded = 0
        private set
    var failWith: String? = null

    override suspend fun embed(inputs: List<EmbedInput>): EmbedResult {
        calls++
        failWith?.let { return EmbedResult.Failure(it) }
        embedded += inputs.size
        return EmbedResult.Success(inputs.map { vector(it) }, 1)
    }

    fun vector(input: EmbedInput): FloatArray {
        val rendered = EmbeddingGemmaFormat.render(input)
            .removePrefix("task: search result | query: ")
            .replace(Regex("^title: "), "")
            .replace(" | text: ", " ")
        var text = rendered.lowercase()
        for ((k, v) in synonyms) text = text.replace(k, v)
        val h = ReflexFeatures.hashText(text)
        val v = FloatArray(dims)
        for (i in h.indices) v[i % dims] += h[i]
        v[dims - 1] += 0.05f // never all-zero
        return VectorMath.truncateNormalize(v, dims)
    }
}
