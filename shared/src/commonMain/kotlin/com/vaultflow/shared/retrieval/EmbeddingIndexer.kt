package com.vaultflow.shared.retrieval

import com.vaultflow.shared.brain.embed.EmbedInput
import com.vaultflow.shared.brain.embed.EmbedResult
import com.vaultflow.shared.brain.embed.Embedder
import com.vaultflow.shared.brain.embed.VectorMath
import com.vaultflow.shared.store.RetrievalQueries
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.kotlincrypto.hash.sha2.SHA256

/**
 * Phase-1 vector store (ARCHITECTURE §12): float32 LE BLOBs in device-local `local_vec_map`, brute-force
 * cosine in Kotlin over an in-memory cache of the current model's vectors (loaded once, kept in step by
 * [EmbeddingIndexer]). Vectors are unit length, so cosine == dot.
 */
class VectorIndex(private val queries: RetrievalQueries) {
    private val lock = Mutex()
    private var cacheModel: String? = null
    private val cache = LinkedHashMap<String, FloatArray>()

    suspend fun topK(model: String, query: FloatArray, k: Int, allowed: (String) -> Boolean = { true }): List<Pair<String, Float>> =
        lock.withLock {
            ensureLoaded(model)
            val scored = ArrayList<Pair<String, Float>>(cache.size)
            for ((id, v) in cache) {
                if (v.size != query.size || !allowed(id)) continue
                scored += id to VectorMath.dot(query, v)
            }
            scored.sortWith(compareByDescending<Pair<String, Float>> { it.second }.thenBy { it.first })
            scored.take(k)
        }

    suspend fun size(model: String): Int = lock.withLock {
        ensureLoaded(model)
        cache.size
    }

    internal suspend fun put(model: String, id: String, v: FloatArray) = lock.withLock {
        ensureLoaded(model)
        cache[id] = v
    }

    internal suspend fun remove(model: String, id: String) = lock.withLock {
        ensureLoaded(model)
        cache.remove(id)
    }

    private fun ensureLoaded(model: String) {
        if (cacheModel == model) return
        cache.clear()
        for (r in queries.selectVecRowsForModel(REF_ITEM, model).executeAsList()) {
            val v = VectorMath.decodeF32Le(r.embedding)
            if (v.size.toLong() == r.dims) cache[r.ref_id] = v
        }
        cacheModel = model
    }

    companion object {
        const val REF_ITEM = "item"
    }
}

data class IndexReport(val embedded: Int, val removed: Int, val pending: Int, val failure: String? = null)

/**
 * Flow A step 7 / Night Mind step "C embed new items". Idempotent: an item is (re-)embedded only when no
 * row exists for (item, model) or its title/body content hash changed; rows of deleted / missing items
 * are dropped. Never touches synced read models (local_vec_map is device-local, rebuildable).
 * Never logs item text or vectors.
 */
class EmbeddingIndexer(
    private val queries: RetrievalQueries,
    private val index: VectorIndex,
    private val embedder: () -> Embedder?,
    private val clockNowMs: () -> Long,
    private val batchSize: Int = 16,
) {
    private val runLock = Mutex()

    /** Embeds at most [maxItems] pending items; returns how many were embedded (0 when no embedder). */
    suspend fun indexPending(maxItems: Int = Int.MAX_VALUE): Int = run(maxItems).embedded

    suspend fun run(maxItems: Int = Int.MAX_VALUE): IndexReport = runLock.withLock {
        val emb = embedder() ?: return@withLock IndexReport(0, 0, pendingCount(null), "no_embedder")
        val model = emb.modelId
        // Reads + stale-vector deletes in one transaction (one connection; see HybridRetriever note).
        val (items, existing, stale) = queries.transactionWithResult {
            val items = queries.selectIndexableItems().executeAsList()
            val existing = queries.selectVecHashesForModel(VectorIndex.REF_ITEM, model).executeAsList()
                .associate { it.ref_id to it.content_hash }
            val liveIds = items.mapTo(HashSet()) { it.id }
            val stale = existing.keys.filter { it !in liveIds }
            for (id in stale) queries.deleteVec(VectorIndex.REF_ITEM, id, model)
            Triple(items, existing, stale)
        }
        for (id in stale) index.remove(model, id)
        val removed = stale.size

        val pending = items.mapNotNull { r ->
            val h = contentHash(model, r.title, r.body)
            if (existing[r.id] == h) null else Triple(r.id, h, EmbedInput.Document(r.title, r.body))
        }
        var embedded = 0
        var failure: String? = null
        for (chunk in pending.take(maxItems.coerceAtLeast(0)).chunked(batchSize.coerceAtLeast(1))) {
            when (val res = emb.embed(chunk.map { it.third })) {
                is EmbedResult.Failure -> {
                    failure = res.code
                    break
                }
                is EmbedResult.Success -> {
                    if (res.vectors.size != chunk.size) {
                        failure = "bad_output:count"
                        break
                    }
                    val now = clockNowMs()
                    val ok = chunk.indices.filter { res.vectors[it].size == emb.dims }
                    if (ok.size != chunk.size) failure = "bad_output:dims"
                    // One transaction per batch: per-row autocommit costs an fsync each on a file DB.
                    queries.transaction {
                        for (i in ok) {
                            val row = chunk[i]
                            queries.upsertVec(VectorIndex.REF_ITEM, row.first, model, emb.dims.toLong(), row.second, VectorMath.encodeF32Le(res.vectors[i]), now)
                        }
                    }
                    for (i in ok) index.put(model, chunk[i].first, res.vectors[i])
                    embedded += ok.size
                }
            }
        }
        IndexReport(embedded, removed, pending.size - embedded, failure)
    }

    /** Items without an up-to-date vector for the current model (all items when no embedder). */
    suspend fun pendingCount(): Int = pendingCount(embedder()?.modelId)

    private fun pendingCount(model: String?): Int {
        val items = queries.selectIndexableItems().executeAsList()
        if (model == null) return items.size
        val existing = queries.selectVecHashesForModel(VectorIndex.REF_ITEM, model).executeAsList().associate { it.ref_id to it.content_hash }
        return items.count { existing[it.id] != contentHash(model, it.title, it.body) }
    }

    companion object {
        fun contentHash(model: String, title: String, body: String): String {
            val d = SHA256().digest("$model\u0000$title\u0000$body".encodeToByteArray())
            val hex = "0123456789abcdef"
            return buildString(32) {
                for (i in 0 until 16) {
                    val b = d[i].toInt() and 0xFF
                    append(hex[b ushr 4]).append(hex[b and 0x0F])
                }
            }
        }
    }
}
