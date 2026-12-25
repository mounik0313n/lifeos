package com.vaultflow.shared.retrieval

import com.vaultflow.shared.brain.embed.EmbedInput
import com.vaultflow.shared.brain.embed.EmbedResult
import com.vaultflow.shared.brain.embed.Embedder
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.store.Items
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.CancellationException

enum class MatchReason { KEYWORD, SEMANTIC, LINKED }

/**
 * Who is asking (ARCHITECTURE §12 "filter by sensitivity + caller skill permission + caps provenance").
 * - [VAULT_UI]: the owner's own Vault screen: every sensitivity, every provenance (untrusted rows are badged).
 * - [skill]: `search_vault` inside a plan: `normal` sensitivity only; untrusted rows allowed but their caps
 *   travel with the value (only reachable as data, never as planner context).
 * - [PLANNER_CONTEXT]: rows that may enter the privileged planner prompt: USER provenance only, `normal` only.
 */
data class RetrievalCaller(
    val name: String,
    /** null = all sensitivities. */
    val allowedSensitivities: Set<String>?,
    val userProvenanceOnly: Boolean,
) {
    companion object {
        val VAULT_UI = RetrievalCaller("vault_ui", null, userProvenanceOnly = false)
        val PLANNER_CONTEXT = RetrievalCaller("planner_context", setOf(SENSITIVITY_NORMAL), userProvenanceOnly = true)

        fun skill(skill: String) = RetrievalCaller("skill:$skill", setOf(SENSITIVITY_NORMAL), userProvenanceOnly = false)

        const val SENSITIVITY_NORMAL = "normal"
    }
}

data class RetrievalHit(
    val row: Items,
    val score: Double,
    val reasons: Set<MatchReason>,
    /** Own caps ∪ caps of every row that pulled this one in through the entity graph (conservative). */
    val caps: List<CapSource>,
    /** Title of the project / goal / item this hit was linked through (display only). */
    val linkedVia: String? = null,
) {
    val itemId: String get() = row.id
}

enum class SemanticState { ON, OFF, ERROR }

data class RetrievalResult(
    val hits: List<RetrievalHit>,
    val semantic: SemanticState,
    val semanticCode: String? = null,
    val keywordCount: Int = 0,
    val semanticCount: Int = 0,
    val linkedCount: Int = 0,
)

/**
 * Hybrid retrieval (ARCHITECTURE §12): (a) standalone FTS5 `items_fts` BM25 top 30, (b) brute-force
 * cosine over `local_vec_map` top 30, (c) entity graph 1 hop (item ↔ project ↔ goal), fused by
 * Reciprocal Rank Fusion `Σ 1/(60 + rank)`, filtered by [RetrievalCaller], top k = 8.
 * With no embedder (or the embedder failing) it runs (a)+(c) and reports [SemanticState] honestly.
 */
class HybridRetriever(
    private val database: VaultFlowDatabase,
    private val vectors: VectorIndex,
    private val embedder: () -> Embedder?,
) {
    private val q = database.retrievalQueries
    private val goals = database.goalsQueries

    /** One-entry cache of the last query vector (Vault refreshes re-run the same query). Memory only. */
    private var lastQuery: Pair<String, FloatArray>? = null

    suspend fun search(
        query: String,
        caller: RetrievalCaller,
        k: Int = DEFAULT_K,
        sinceMs: Long? = null,
    ): RetrievalResult {
        val text = query.trim()
        if (text.isEmpty()) return RetrievalResult(emptyList(), if (embedder() == null) SemanticState.OFF else SemanticState.ON)
        val tokens = FtsQuery.stems(text)

        // (a) keyword runs inside the read transaction below (after the suspend embed call).

        // (b) semantic
        var semanticState = SemanticState.OFF
        var semanticCode: String? = null
        var semantic: List<String> = emptyList()
        val emb = embedder()
        if (emb != null) {
            val cached = lastQuery?.takeIf { it.first == "${emb.modelId}\u0000$text" }?.second
            val res = if (cached != null) EmbedResult.Success(listOf(cached), 0) else try {
                emb.embed(listOf(EmbedInput.Query(text)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                EmbedResult.Failure("error:${e::class.simpleName}")
            }
            if (cached == null && res is EmbedResult.Success) res.vectors.singleOrNull()?.let { lastQuery = "${emb.modelId}\u0000$text" to it }
            when (res) {
                is EmbedResult.Success -> {
                    semanticState = SemanticState.ON
                    val v = res.vectors.singleOrNull()
                    if (v != null && v.size == emb.dims) {
                        semantic = vectors.topK(emb.modelId, v, LIST_LIMIT).filter { it.second >= MIN_COSINE }.map { it.first }
                    }
                }
                is EmbedResult.Failure -> {
                    semanticState = SemanticState.ERROR
                    semanticCode = res.code
                }
            }
        }

        // (c) entity graph, one hop + row load: ONE read transaction. On Desk every statement outside a
        // transaction opens a fresh SQLCipher connection (key derivation ~100 ms), so batching matters.
        return database.transactionWithResult {
            val keyword: List<String> = if (tokens.isEmpty()) emptyList() else runCatching {
                q.searchItemsFtsRanked(FtsQuery.matchExpression(tokens), LIST_LIMIT.toLong()).executeAsList().mapNotNull { it.id }
            }.getOrDefault(emptyList())
            fuseAndFilter(tokens, keyword, semantic, semanticState, semanticCode, caller, k, sinceMs)
        }
    }

    private fun fuseAndFilter(
        tokens: List<String>,
        keyword: List<String>,
        semantic: List<String>,
        semanticState: SemanticState,
        semanticCode: String?,
        caller: RetrievalCaller,
        k: Int,
        sinceMs: Long?,
    ): RetrievalResult {
        val linked = graphExpand(tokens, keyword, semantic)

        // RRF
        val scores = HashMap<String, Double>()
        val reasons = HashMap<String, MutableSet<MatchReason>>()
        fun fuse(ranked: List<Pair<String, Int>>, reason: MatchReason) {
            for ((id, rank) in ranked) {
                scores[id] = (scores[id] ?: 0.0) + 1.0 / (RRF_K + rank)
                reasons.getOrPut(id) { mutableSetOf() }.add(reason)
            }
        }
        fuse(keyword.mapIndexed { i, id -> id to i + 1 }, MatchReason.KEYWORD)
        fuse(semantic.mapIndexed { i, id -> id to i + 1 }, MatchReason.SEMANTIC)
        fuse(linked.map { it.itemId to it.rank }, MatchReason.LINKED)
        if (scores.isEmpty()) return RetrievalResult(emptyList(), semanticState, semanticCode)

        val rows = q.selectItemsByIds(scores.keys).executeAsList().associateBy { it.id }
        val linkByItem = linked.groupBy { it.itemId }
        val hits = scores.entries.mapNotNull { (id, score) ->
            val row = rows[id] ?: return@mapNotNull null
            if (row.deleted != 0L) return@mapNotNull null
            val own = EventCodec.decodeCaps(row.caps)
            val via = linkByItem[id].orEmpty()
            val caps = CapSource.merge(own, via.flatMap { it.seedCaps })
            RetrievalHit(row, score, reasons.getValue(id), caps, via.firstOrNull()?.viaTitle)
        }.filter { h -> allowed(h, caller, sinceMs) }
            .sortedWith(compareByDescending<RetrievalHit> { it.score }.thenByDescending { it.row.updated_at }.thenBy { it.itemId })
            .take(k)
        return RetrievalResult(hits, semanticState, semanticCode, keyword.size, semantic.size, linked.size)
    }

    /** Most recently touched items for the empty-query Vault view (same caller filters). */
    fun recent(caller: RetrievalCaller, limit: Int = RECENT_LIMIT): List<RetrievalHit> =
        q.selectRecentActiveItems((limit * 3).toLong()).executeAsList()
            .map { RetrievalHit(it, 0.0, emptySet(), EventCodec.decodeCaps(it.caps)) }
            .filter { allowed(it, caller, null) }
            .take(limit)

    private fun allowed(h: RetrievalHit, caller: RetrievalCaller, sinceMs: Long?): Boolean {
        val sens = caller.allowedSensitivities
        if (sens != null && h.row.sensitivity !in sens) return false
        if (caller.userProvenanceOnly && !CapSource.isTrustedOnly(h.caps)) return false
        if (sinceMs != null && h.row.updated_at < sinceMs) return false
        return true
    }

    /**
     * One graph-expanded item; [seedCaps] accumulates the caps of EVERY seed that linked to it.
     * [rank] is its 1-based rank in the graph list: items of a matching project/goal rank 1, 2, …;
     * a sibling of a seed at rank r in the keyword/semantic list ranks r + 1 + j, so a neighbour never
     * ties or beats the item that pulled it in.
     */
    private class Linked(val itemId: String, val seedCaps: MutableList<CapSource>, val viaTitle: String, var rank: Int)

    private fun graphExpand(tokens: List<String>, keyword: List<String>, semantic: List<String>): List<Linked> {
        val out = LinkedHashMap<String, Linked>()
        fun add(id: String, caps: List<CapSource>, via: String, rank: Int) {
            val existing = out[id]
            if (existing == null) {
                out[id] = Linked(id, caps.toMutableList(), via, rank)
            } else {
                existing.seedCaps += caps
                if (rank < existing.rank) existing.rank = rank
            }
        }
        var titleRank = 0
        // Projects / goals whose title matches the query → their items.
        if (tokens.isNotEmpty()) {
            val projects = goals.selectVisibleProjects().executeAsList()
            val goalRows = goals.selectVisibleGoals().executeAsList()
            data class Match(val strength: Int, val caps: List<CapSource>, val title: String, val projectIds: List<String>)
            val matches = mutableListOf<Match>()
            for (p in projects) {
                val s = FtsQuery.titleMatch(tokens, p.title)
                if (s > 0) matches += Match(s, EventCodec.decodeCaps(p.caps), p.title, listOf(p.id))
            }
            for (g in goalRows) {
                val s = FtsQuery.titleMatch(tokens, g.title)
                if (s > 0) {
                    val pids = projects.filter { it.goal_id == g.id }.map { it.id }
                    matches += Match(s, EventCodec.decodeCaps(g.caps) + pids.flatMap { pid -> EventCodec.decodeCaps(projects.first { it.id == pid }.caps) }, g.title, pids)
                }
            }
            for (m in matches.sortedWith(compareByDescending<Match> { it.strength }.thenBy { it.title })) {
                for (pid in m.projectIds) {
                    for (id in q.selectActiveItemIdsByProject(pid).executeAsList()) add(id, m.caps, m.title, ++titleRank)
                }
            }
        }
        // Top item seeds → siblings in the same project.
        val seedRank = LinkedHashMap<String, Int>()
        for ((i, id) in keyword.take(SEED_ITEMS).withIndex()) seedRank[id] = i + 1
        for ((i, id) in semantic.take(SEED_ITEMS).withIndex()) seedRank[id] = minOf(seedRank[id] ?: Int.MAX_VALUE, i + 1)
        if (seedRank.isNotEmpty()) {
            val seedRows = q.selectItemsByIds(seedRank.keys).executeAsList().associateBy { it.id }
            for ((sid, r) in seedRank) {
                val s = seedRows[sid] ?: continue
                val pid = s.project_id ?: continue
                var j = 0
                for (id in q.selectActiveItemIdsByProject(pid).executeAsList()) {
                    if (id != sid) add(id, EventCodec.decodeCaps(s.caps), s.title, r + 1 + j++)
                }
            }
        }
        return out.values.sortedWith(compareBy<Linked> { it.rank }.thenBy { it.itemId }).take(LIST_LIMIT)
    }

    companion object {
        const val DEFAULT_K = 8
        const val LIST_LIMIT = 30
        const val RRF_K = 60
        const val SEED_ITEMS = 3
        const val RECENT_LIMIT = 20

        /** Vectors below this cosine are noise for EmbeddingGemma-256 (tuned on the synthetic corpus). */
        const val MIN_COSINE = 0.30f
    }
}

/** Builds safe FTS5 MATCH expressions: alphanumeric stems only, each as a quoted prefix term, OR-joined. */
object FtsQuery {
    private val STOP = setOf(
        "a", "an", "the", "to", "for", "of", "and", "or", "my", "me", "in", "on", "at", "is", "it", "with",
        "about", "what", "did", "do", "i", "find", "show", "any", "all", "that", "this", "be", "from", "by", "was",
        "up", "out", "off", "into", "onto", "over", "are", "am", "has", "have", "had", "can", "will", "should",
    )

    fun tokens(text: String): List<String> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        for (c in text.lowercase()) {
            if (c.isLetterOrDigit()) sb.append(c) else if (sb.isNotEmpty()) {
                out += sb.toString()
                sb.clear()
            }
        }
        if (sb.isNotEmpty()) out += sb.toString()
        return out
    }

    /** Query stems: stop words and 1-char tokens dropped, light English suffix stripping, de-duplicated. */
    fun stems(text: String): List<String> =
        tokens(text).filter { it.length >= 2 && it !in STOP }.map(::stem).distinct().take(MAX_TERMS)

    fun stem(t: String): String {
        for (suffix in listOf("ies", "ing", "es", "ed", "s")) {
            if (t.endsWith(suffix) && t.length - suffix.length >= 3) return t.dropLast(suffix.length)
        }
        return t
    }

    /** 3+ char stems match as prefixes (`"renew"*`); 2-char ones only as whole tokens, so "pm" ≠ "pmt…". */
    fun matchExpression(stems: List<String>): String = stems.joinToString(" OR ") { if (it.length >= 3) "\"$it\"*" else "\"$it\"" }

    /** Number of query stems that prefix-match a word of [title]; 0 unless at least half of the stems match. */
    fun titleMatch(stems: List<String>, title: String): Int {
        if (stems.isEmpty()) return 0
        val words = tokens(title)
        val n = stems.count { s -> words.any { it.startsWith(s) } }
        return if (n >= 1 && n * 2 >= stems.size) n else 0
    }

    const val MAX_TERMS = 12
}
