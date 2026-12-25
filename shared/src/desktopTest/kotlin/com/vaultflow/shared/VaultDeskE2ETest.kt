package com.vaultflow.shared

import com.vaultflow.shared.brain.desk.LlamaCppEmbedder
import com.vaultflow.shared.brain.embed.RetrievalWiring
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.VaultFlowIntent
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import com.vaultflow.shared.ui.VaultIntent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Slice 9a Desk END-TO-END with the REAL [LlamaCppEmbedder] HTTP client over a fake loopback embedding
 * server (the only fake: the network boundary): UI capture intent → runtime → EventStore → items →
 * debounced indexer → `/v1/embeddings` → local_vec_map → HybridRetriever → `uiState.vault`.
 * The fake server returns one-hot-ish vectors keyed by a word so "meaning" is explicit.
 */
class VaultDeskE2ETest {
    private fun conceptVector(text: String, d: Int): List<Double> {
        val t = text.lowercase()
        val slot = when {
            "dentist" in t || "tooth" in t -> 0
            "plant" in t || "garden" in t -> 1
            else -> 2
        }
        return List(d) { i -> if (i == slot) 1.0 else if (i < 256) 0.01 else 0.5 }
    }

    @Test
    fun captureIndexesOverHttpAndSemanticHitShowsInVault() = runBlockingTest {
        FakeEmbeddingServer(vector = ::conceptVector).use { srv ->
            val db = createTestDatabase()
            val runtime = VaultFlowRuntime(
                nodeId = "desk_e2e",
                ioDispatcher = Dispatchers.Unconfined,
                clockNowMs = { 1_798_000_000_000L },
                openDatabase = { db },
                deviceAffinity = "desk",
                retrieval = RetrievalWiring(LlamaCppEmbedder(srv.baseUrl, "fake-gemma@256"), control = null, indexDebounceMs = 0),
            )
            runtime.start()
            runtime.awaitReady()
            val h = VaultFlowIntentHandler(runtime, CoroutineScope(Dispatchers.Unconfined), nanoTime = { 0L })
            for (t in listOf("Book a dentist appointment", "Water the balcony plants", "Pay rent")) {
                h.handle(VaultFlowIntent.CaptureInputChanged(t))
                h.handle(VaultFlowIntent.SubmitCapture(source = "desk"))?.join()
            }
            runtime.indexPending()
            assertEquals(3L, db.retrievalQueries.countVecForModel("item", "fake-gemma@256").executeAsOne())
            assertTrue(srv.inputs.any { it.startsWith("title: Book a dentist appointment | text: ") })
            h.handle(VaultIntent.QueryChanged("tooth ache"))
            runtime.runVaultSearch()
            val top = runtime.uiState.value.vault.results.first()
            assertEquals("Book a dentist appointment", top.item.title)
            assertEquals(listOf("semantic"), top.reasons)
            assertTrue(srv.inputs.contains("task: search result | query: tooth ache"))
        }
    }
}
