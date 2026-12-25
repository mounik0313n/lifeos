package com.vaultflow.desk

import com.vaultflow.shared.brain.desk.BrainSettingsStore
import com.vaultflow.shared.brain.desk.DeskBrainControl
import com.vaultflow.shared.brain.desk.DeskEmbedderControl
import com.vaultflow.shared.brain.desk.EmbedderSettingsStore
import com.vaultflow.shared.brain.desk.ModelManifest
import com.vaultflow.shared.brain.embed.EmbedderState
import com.vaultflow.shared.brain.embed.RetrievalWiring
import com.vaultflow.shared.brain.llm.ServerStatus
import com.vaultflow.shared.retrieval.HybridRetriever
import com.vaultflow.shared.retrieval.RetrievalCaller
import com.vaultflow.shared.retrieval.RetrievalEval
import com.vaultflow.shared.retrieval.VectorIndex
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking

/**
 * `--selftest --phase vault --profile <temp dir> [--with-chat]` (Slice 9a). REAL path, synthetic data only:
 * pinned EmbeddingGemma verify → second llama-server on 127.0.0.1 → runtime capture → EmbeddingIndexer →
 * local_vec_map → hybrid retrieval → Vault uiState; RetrievalEval FTS-only vs hybrid; Reflex trainAll
 * calibration. `--with-chat` also starts the chat model to report VRAM with both loaded.
 * Every server this run starts is stopped by its own process handle. Prints ids, counts and timings only.
 */
fun runVaultSelfTest(profileDir: File, db: VaultFlowDatabase, nodeId: String, withChat: Boolean): Int = runBlocking {
    val settings = EmbedderSettingsStore.loadOrCreate(profileDir).copy(autoStart = false)
    val control = DeskEmbedderControl(settings, ModelManifest.bundled(), brainQueries = { db.brainQueries })
    var chat: DeskBrainControl? = null
    try {
        val t0 = System.nanoTime()
        val started = control.start()
        println("VAULT_EMBEDDER state=${started.state} detail=${started.detail} pid=${control.manager.ownedPid} start_ms=${(System.nanoTime() - t0) / 1_000_000}")
        val semantic = started.state == EmbedderState.READY
        println("VAULT_VRAM embedder_only=${nvidiaUsedMiB()} embedder_rss=${control.manager.ownedPid?.let(::rssOf)}")
        if (withChat && semantic) {
            val c = DeskBrainControl(BrainSettingsStore.loadOrCreate(profileDir), ModelManifest.bundled(), brainQueries = { db.brainQueries })
            chat = c
            val s = c.start()
            println("VAULT_CHAT server=${s.server} detail=${s.detail} pid=${c.manager.ownedPid}")
            if (s.server == ServerStatus.READY) println("VAULT_VRAM embedder_plus_chat=${nvidiaUsedMiB()} chat_rss=${c.manager.ownedPid?.let(::rssOf)}")
        }

        val runtime = VaultFlowRuntime(
            nodeId = nodeId,
            ioDispatcher = Dispatchers.IO,
            clockNowMs = { System.currentTimeMillis() },
            openDatabase = { db },
            appLabel = "DESK",
            deviceAffinity = "desk",
            // control = null: no status collector re-triggering background indexing mid-measurement.
            retrieval = if (semantic) RetrievalWiring(control.embedder, control = null, indexDebounceMs = 60_000) else null,
        )
        runtime.start()
        val ready = runtime.awaitReady()
        runtime.trainReflex() // cold-start heads first, so the captures below are classified + logged
        RetrievalEval.seed(ready.eventStore)
        // Plus three captures through the real capture path (Reflex + debounced indexing hook).
        for (t in listOf("vf vault selftest: call the plumber", "vf vault selftest: renew bike insurance", "note: vf vault selftest idea")) {
            runtime.submitCapture(t, source = "desk_selftest")
        }

        val total = db.retrievalQueries.selectIndexableItems().executeAsList().size
        if (semantic) {
            // First call after load pays CUDA warm-up; measure it separately from steady-state indexing.
            val tw = System.nanoTime()
            control.embedder.embed(listOf(com.vaultflow.shared.brain.embed.EmbedInput.Query("synthetic warm-up")))
            println("VAULT_EMBED_WARMUP ms=${(System.nanoTime() - tw) / 1_000_000}")
        }
        // The runtime's own startup job (cold Reflex train → index) may already have embedded some items.
        val before = db.retrievalQueries.countVecForModel("item", control.embedder.modelId).executeAsOne()
        val tIdx = System.nanoTime()
        val report = runtime.indexReport()
        val idxMs = (System.nanoTime() - tIdx) / 1_000_000
        val perItem = if (report.embedded > 0) idxMs.toDouble() / report.embedded else 0.0
        val vecRows = db.retrievalQueries.countVecForModel("item", control.embedder.modelId).executeAsOne()
        println("VAULT_INDEX items=$total already_by_background=$before embedded_now=${report.embedded} vec_rows=$vecRows failure=${report.failure} total_ms=$idxMs per_item_ms=${"%.1f".format(perItem)} (includes refresh; clean number in VAULT_EMBED_LATENCY)")
        val again = runtime.indexPending()
        println("VAULT_INDEX_IDEMPOTENT second_run_embedded=$again")

        val ftsOnly = HybridRetriever(db, VectorIndex(db.retrievalQueries)) { null }
        val ftsLat = mutableListOf<Long>()
        val ftsM = RetrievalEval.evaluate { q ->
            val ts = System.nanoTime()
            val r = ftsOnly.search(q, RetrievalCaller.VAULT_UI).hits.map { it.itemId }
            ftsLat += (System.nanoTime() - ts) / 1_000_000
            r
        }
        println("VAULT_FTS_LATENCY mean_ms=${ftsLat.average().toLong()} max_ms=${ftsLat.maxOrNull()}")
        println(ftsM.line("VAULT_EVAL fts_only"))
        if (semantic) {
            val eLat = RetrievalEval.queries.map { q ->
                val ts = System.nanoTime()
                control.embedder.embed(listOf(com.vaultflow.shared.brain.embed.EmbedInput.Query(q.text)))
                (System.nanoTime() - ts) / 1_000_000
            }
            println("VAULT_QUERY_EMBED_LATENCY mean_ms=${eLat.average().toLong()} max_ms=${eLat.maxOrNull()}")
        }
        val lat = mutableListOf<Long>()
        val hybM = RetrievalEval.evaluate { q ->
            val ts = System.nanoTime()
            val r = runtime.searchVault(q).hits.map { it.itemId }
            lat += (System.nanoTime() - ts) / 1_000_000
            r
        }
        println(hybM.line(if (semantic) "VAULT_EVAL hybrid(EmbeddingGemma-300M Q8_0, 256d)" else "VAULT_EVAL hybrid(embedder OFF)"))
        println("VAULT_QUERY_LATENCY mean_ms=${lat.average().toLong()} max_ms=${lat.maxOrNull()} n=${lat.size}")

        runtime.setVaultQuery("tooth check up")
        runtime.runVaultSearch()
        val v = runtime.uiState.value.vault
        val top = v.results.firstOrNull()
        val uiOk = top != null && top.item.id == "e26" && "semantic" in top.reasons
        println("VAULT_UI semantic_status=\"${v.semanticStatus}\" results=${v.results.size} top_is_target=${top?.item?.id == "e26"} top_reasons=${top?.reasons}")

        val reflex = runtime.trainReflex()
        for (h in reflex.heads) {
            val m = h.metrics
            println(
                "VAULT_REFLEX head=${h.head} v=${h.version} val=${m.validation} acc=${"%.3f".format(m.validationAccuracy)} T=${"%.2f".format(m.temperature)} " +
                    "tau_auto=${"%.3f".format(m.tauAuto)} p@auto=${m.precisionAtAuto?.let { "%.3f".format(it) }} cov@auto=${"%.3f".format(m.coverageAtAuto)} " +
                    "tau_ask=${"%.3f".format(m.tauAsk)} p@ask=${m.precisionAtAsk?.let { "%.3f".format(it) }} cov@ask=${"%.3f".format(m.coverageAtAsk)}",
            )
        }
        val logRows = db.retrievalQueries.countReflexLog().executeAsOne()
        println("VAULT_REFLEX_LOG rows=$logRows")

        // Clean latency: the same documents through the embedder directly (batches of ${settings.batchSize}).
        if (semantic) {
            val docs = db.retrievalQueries.selectIndexableItems().executeAsList().map { com.vaultflow.shared.brain.embed.EmbedInput.Document(it.title, it.body) }
            val tb = System.nanoTime()
            val r = control.embedder.embed(docs)
            val ms = (System.nanoTime() - tb) / 1_000_000
            val tq = System.nanoTime()
            repeat(10) { i -> control.embedder.embed(listOf(com.vaultflow.shared.brain.embed.EmbedInput.Query("synthetic latency probe $i"))) }
            val qms = (System.nanoTime() - tq) / 1_000_000 / 10.0
            println("VAULT_EMBED_LATENCY docs=${docs.size} ok=${r is com.vaultflow.shared.brain.embed.EmbedResult.Success} total_ms=$ms per_item_ms=${"%.1f".format(ms.toDouble() / docs.size)} single_query_ms=${"%.1f".format(qms)}")
        }
        val ok = if (semantic) {
            again == 0 && vecRows == total.toLong() && hybM.recallAt8 >= ftsM.recallAt8 && uiOk && logRows >= 3
        } else {
            ftsM.byGroup[RetrievalEval.GROUP_KEYWORD]!!.first >= 0.99 && logRows >= 3
        }
        println("DESK_SELFTEST_VAULT=${if (ok) "PASS" else "FAIL"} mode=${if (semantic) "hybrid" else "fts_only"}")
        if (ok) 0 else 1
    } finally {
        chat?.shutdown()
        control.shutdown()
        println("VAULT_SERVERS_STOPPED embedder_alive=${control.manager.isOwnedAlive} chat_alive=${chat?.manager?.isOwnedAlive ?: false}")
    }
}
