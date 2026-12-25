package com.vaultflow.shared

import com.vaultflow.shared.brain.FakePlanner
import com.vaultflow.shared.brain.FakeReader
import com.vaultflow.shared.brain.Plan
import com.vaultflow.shared.brain.PlanStep
import com.vaultflow.shared.brain.embed.RetrievalWiring
import com.vaultflow.shared.brain.embed.VectorMath
import com.vaultflow.shared.brain.reflex.ReflexFeatures
import com.vaultflow.shared.brain.reflex.ReflexHeads
import com.vaultflow.shared.brain.reflex.ReflexLabelMiner
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.VaultFlowIntent
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import com.vaultflow.shared.ui.VaultFlowTab
import com.vaultflow.shared.ui.VaultIntent
import com.vaultflow.shared.ui.VaultMessages
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.encodeToString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Slice 9a END-TO-END through the real runtime: UI intent → runtime → CaptureHandler (+Reflex) →
 * EventStore → Projector → items / items_fts → EmbeddingIndexer → local_vec_map → HybridRetriever →
 * `uiState.vault`; and Ask → PlanInterpreter `search_vault` → result. Fakes only at the embedder and
 * planner (LLM) boundaries and the clock.
 */
class VaultFlowE2ETest {
    private var now = 1_798_000_000_000L

    private class H(val runtime: VaultFlowRuntime, val handler: VaultFlowIntentHandler, val db: VaultFlowDatabase)

    private suspend fun harness(embedder: FakeEmbedder?, prepare: (VaultFlowDatabase) -> Unit = {}): H {
        val db = createTestDatabase()
        prepare(db)
        val runtime = VaultFlowRuntime(
            nodeId = "phone_e2e",
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = { now },
            openDatabase = { db },
            retrieval = embedder?.let { RetrievalWiring(it, control = null, indexDebounceMs = 0) },
        )
        runtime.start()
        runtime.awaitReady()
        return H(runtime, VaultFlowIntentHandler(runtime, CoroutineScope(Dispatchers.Unconfined), nanoTime = { 0L }), db)
    }

    private suspend fun H.capture(text: String) {
        now += 60_000
        handler.handle(VaultFlowIntent.CaptureInputChanged(text))
        handler.handle(VaultFlowIntent.SubmitCapture())?.join()
    }

    private fun H.itemIdByTitle(t: String) = db.vaultFlowQueries.selectActiveItems().executeAsList().first { it.title == t }.id

    @Test
    fun captureIndexSemanticSearchLandsInVaultUiState() = runBlockingTest {
        val h = harness(FakeEmbedder(synonyms = mapOf("tooth" to "dentist")))
        h.handler.handle(VaultFlowIntent.SelectTab(VaultFlowTab.VAULT))
        h.capture("Book a dentist appointment")
        h.capture("Water the balcony plants")
        h.runtime.indexPending()
        assertEquals(2L, h.db.retrievalQueries.countVecForModel("item", "fake-embed@256").executeAsOne(), "vectors in local_vec_map")
        h.runtime.refreshStateAwait()
        assertEquals(VaultMessages.semanticOn(2, 2), h.runtime.uiState.value.vault.semanticStatus)
        assertEquals(2, h.runtime.uiState.value.vault.recent.size, "empty query → recent items")

        h.runtime.setVaultQuery("tooth")
        h.runtime.runVaultSearch()
        val v = h.runtime.uiState.value.vault
        assertTrue(v.semanticOn)
        val top = v.results.first()
        assertEquals("Book a dentist appointment", top.item.title)
        assertEquals(listOf("semantic"), top.reasons, "found by meaning only")
        assertTrue(top.trusted)

        // Explicit correction from the editor (kind / area pickers).
        h.handler.handle(VaultIntent.CorrectLabels(top.item.id, kind = "note", area = "health"))?.join()
        val row = h.db.vaultFlowQueries.selectItemById(top.item.id).executeAsOne()
        assertEquals(listOf("note", "health"), listOf(row.kind, row.area))
        assertEquals(VaultMessages.LABEL_SAVED, h.runtime.uiState.value.vault.message)
        val labels = ReflexLabelMiner(h.db).mine().filter { it.itemId == top.item.id }.map { it.head to it.label }.toSet()
        assertEquals(setOf("kind" to "note", "area" to "health"), labels, "explicit corrections become Reflex labels")
    }

    @Test
    fun withoutEmbedderVaultSaysSemanticOffAndKeywordStillWorks() = runBlockingTest {
        val h = harness(embedder = null)
        h.capture("Renew the passport")
        h.runtime.refreshStateAwait()
        assertEquals(VaultMessages.SEMANTIC_OFF, h.runtime.uiState.value.vault.semanticStatus)
        h.runtime.setVaultQuery("passport")
        h.runtime.runVaultSearch()
        val r = h.runtime.uiState.value.vault.results.single()
        assertEquals(listOf("keyword"), r.reasons)
        assertEquals(0, h.runtime.indexPending())
    }

    @Test
    fun askSearchVaultUsesHybridRetrieval() = runBlockingTest {
        val h = harness(FakeEmbedder(synonyms = mapOf("tooth" to "dentist")))
        h.capture("Book a dentist appointment")
        h.runtime.indexPending()
        val res = h.runtime.runAgentRequest(
            "copy my tooth thing",
            FakePlanner({ _, _ ->
                Plan(
                    listOf(
                        PlanStep("s1", "search_vault", mapOf("query" to "tooth")),
                        PlanStep("s2", "create_item", mapOf("kind" to "task", "title" to "\$s1.title")),
                    ),
                    null,
                )
            }),
            FakeReader { _, _ -> emptyMap() },
        )
        assertEquals("completed", res.outcome)
        val created = h.db.vaultFlowQueries.selectItemById(res.committedItemIds.single()).executeAsOne()
        assertEquals("Book a dentist appointment", created.title, "search_vault found the item by meaning (vector list)")
    }

    @Test
    fun clarifyCardFromCaptureIsAnsweredFromTheVaultTab() = runBlockingTest {
        val h = harness(embedder = null) { db ->
            // Controlled heads: kind/urgent fall back, area lands in the ask band (p(work) ≈ 0.53, τ_ask 0.5).
            fun head(name: String, bias: List<Double>, tauAsk: Double) {
                val classes = ReflexHeads.CLASSES.getValue(name)
                val w = FloatArray(classes.size * (ReflexFeatures.DIMS + 1))
                for ((c, b) in bias.withIndex()) w[c * (ReflexFeatures.DIMS + 1) + ReflexFeatures.DIMS] = b.toFloat()
                db.retrievalQueries.upsertReflexHead(name, ReflexFeatures.HASH_SPACE, 1L, EventCodec.json.encodeToString(classes), VectorMath.encodeF32Le(w), 1.0, 0.97, tauAsk, "{}", now)
            }
            head("kind", listOf(0.0, 0.0, 0.0), 0.7)
            head("area", listOf(2.0, 0.5, 0.0, 0.0, 0.0, 0.0, 0.0), 0.5)
            head("urgent", listOf(0.0, 0.0), 0.7)
        }
        h.capture("look at the quarterly numbers")
        val card = assertNotNull(h.runtime.uiState.value.vault.clarify.singleOrNull(), "one ClarifyCard shown")
        assertEquals("area", card.head)
        assertEquals("look at the quarterly numbers", card.itemTitle)
        assertTrue(card.options.size in 2..3)
        h.handler.handle(VaultIntent.AnswerClarify(card.id, "work"))?.join()
        assertTrue(h.runtime.uiState.value.vault.clarify.isEmpty(), "answered card disappears")
        val itemId = h.itemIdByTitle("look at the quarterly numbers")
        assertEquals("work", h.db.vaultFlowQueries.selectItemById(itemId).executeAsOne().area)
        assertEquals("answered", h.db.retrievalQueries.selectClarifyById(card.id).executeAsOne().status)
        assertTrue(ReflexLabelMiner(h.db).mine().any { it.itemId == itemId && it.head == "area" && it.label == "work" && !it.negative })
        // Retrain from the runtime (Night Mind "G" entry point): Slice 9c turns it into gated candidates.
        val report = h.runtime.trainReflex()
        assertEquals(3, report.heads.size)
        assertTrue(h.runtime.uiState.value.vault.reflexStatus.startsWith("Reflex: kind v"))
    }
}
