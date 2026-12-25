package com.vaultflow.shared

import com.vaultflow.shared.brain.embed.EmbedInput
import com.vaultflow.shared.brain.embed.EmbeddingGemmaFormat
import com.vaultflow.shared.brain.embed.VectorMath
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ProjectSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.retrieval.EmbeddingIndexer
import com.vaultflow.shared.retrieval.FtsQuery
import com.vaultflow.shared.retrieval.HybridRetriever
import com.vaultflow.shared.retrieval.MatchReason
import com.vaultflow.shared.retrieval.RetrievalCaller
import com.vaultflow.shared.retrieval.RetrievalEval
import com.vaultflow.shared.retrieval.SemanticState
import com.vaultflow.shared.retrieval.VectorIndex
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.GoalsCommand
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.serialization.json.JsonPrimitive
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Slice 9a: vectors, indexer, hybrid retrieval (FTS5 + vectors + graph, RRF) and caller filters. */
class HybridRetrievalTest {
    private var clock = 1_798_000_000_000L

    private class Env(val db: VaultFlowDatabase, val store: EventStore, val emb: FakeEmbedder?, val index: VectorIndex, val indexer: EmbeddingIndexer, val retriever: HybridRetriever)

    private fun env(emb: FakeEmbedder? = FakeEmbedder()): Env {
        val db = createTestDatabase()
        val store = EventStore(db, node = "desk01", clockNowMs = { clock })
        val index = VectorIndex(db.retrievalQueries)
        return Env(db, store, emb, index, EmbeddingIndexer(db.retrievalQueries, index, { emb }, { clock }), HybridRetriever(db, index) { emb })
    }

    private suspend fun Env.item(id: String, title: String, body: String = "", caps: List<CapSource> = listOf(CapSource.USER), project: String? = null, sensitivity: String = "normal") {
        clock += 1000
        store.append(listOf(Command.CreateItem(Id(id), ItemSnapshot("task", title, body, projectId = project, sensitivity = sensitivity), caps)), Actor.USER)
    }

    @Test
    fun vectorMathTruncatesNormalisesAndRoundTripsF32Le() {
        val v = FloatArray(768) { (it % 7) - 3f }
        val t = VectorMath.truncateNormalize(v, 256)
        assertEquals(256, t.size)
        assertTrue(abs(sqrt(t.sumOf { it.toDouble() * it }) - 1.0) < 1e-5)
        assertTrue(VectorMath.decodeF32Le(VectorMath.encodeF32Le(t)).contentEquals(t))
        assertEquals(4 * 256, VectorMath.encodeF32Le(t).size)
        // Little-endian: 1.0f = 0x3F800000 → 00 00 80 3F.
        assertEquals(listOf(0, 0, 0x80, 0x3F), VectorMath.encodeF32Le(floatArrayOf(1f)).map { it.toInt() and 0xFF })
        assertFalse(runCatching { VectorMath.truncateNormalize(FloatArray(10), 256) }.isSuccess)
        assertFalse(runCatching { VectorMath.truncateNormalize(FloatArray(300), 256) }.isSuccess, "all-zero refused")
    }

    @Test
    fun embeddingGemmaPromptFormat() {
        assertEquals("task: search result | query: tooth pain", EmbeddingGemmaFormat.render(EmbedInput.Query(" tooth pain ")))
        assertEquals("title: Book dentist | text: call at 9", EmbeddingGemmaFormat.render(EmbedInput.Document("Book dentist", "call at 9")))
        assertEquals("title: none | text: x", EmbeddingGemmaFormat.render(EmbedInput.Document("", "x")))
        assertEquals("title: Only title | text: Only title", EmbeddingGemmaFormat.render(EmbedInput.Document("Only title", "")))
    }

    @Test
    fun indexerIsIdempotentReembedsOnChangeAndDropsDeleted() = runBlockingTest {
        val e = env()
        e.item("a", "Pay rent")
        e.item("b", "Call plumber")
        e.item("c", "Buy milk")
        assertEquals(2, e.indexer.indexPending(2), "maxItems respected")
        assertEquals(1, e.indexer.indexPending())
        assertEquals(0, e.indexer.indexPending(), "idempotent: nothing pending")
        assertEquals(3L, e.db.retrievalQueries.countVecForModel("item", e.emb!!.modelId).executeAsOne())
        val callsBefore = e.emb.embedded
        e.store.append(listOf(Command.UpdateItem(Id("b"), mapOf("title" to FieldChange(JsonPrimitive("Call plumber"), JsonPrimitive("Call electrician"))))), Actor.USER)
        assertEquals(1, e.indexer.indexPending(), "title change → re-embed exactly that item")
        assertEquals(callsBefore + 1, e.emb.embedded)
        e.store.append(listOf(Command.UpdateItem(Id("b"), mapOf("priority" to FieldChange(JsonPrimitive(0), JsonPrimitive(3))))), Actor.USER)
        assertEquals(0, e.indexer.indexPending(), "non-text change → no re-embed")
        val del = e.store.readAllRawEvents().first { it.entityId == "a" && it.type == "item.created" }
        e.store.append(listOf(Command.Undo(Id(del.id))), Actor.USER)
        val r = e.indexer.run()
        assertEquals(1, r.removed, "deleted item's vector dropped")
        assertEquals(2L, e.db.retrievalQueries.countVecForModel("item", e.emb.modelId).executeAsOne())
        assertEquals(2, e.index.size(e.emb.modelId))
        // Blob is float32 LE of the right length.
        val row = e.db.retrievalQueries.selectVecRowsForModel("item", e.emb.modelId).executeAsList().first()
        assertEquals(256L, row.dims)
        assertEquals(1024, row.embedding.size)
    }

    @Test
    fun indexerWithoutEmbedderOrFailingEmbedderWritesNothing() = runBlockingTest {
        val off = env(emb = null)
        off.item("a", "Pay rent")
        val r = off.indexer.run()
        assertEquals(0, r.embedded)
        assertEquals("no_embedder", r.failure)
        val failing = env()
        failing.item("a", "Pay rent")
        failing.emb!!.failWith = "unavailable:connection_refused"
        val f = failing.indexer.run()
        assertEquals(0, f.embedded)
        assertEquals("unavailable:connection_refused", f.failure)
        assertEquals(1, f.pending)
        failing.emb.failWith = null
        assertEquals(1, failing.indexer.indexPending(), "recovers on the next run")
    }

    @Test
    fun keywordOnlyWhenNoEmbedderAndStateIsOff() = runBlockingTest {
        val e = env(emb = null)
        e.item("a", "Renew passport", "expires in March")
        e.item("b", "Buy groceries")
        val r = e.retriever.search("passport", RetrievalCaller.VAULT_UI)
        assertEquals(SemanticState.OFF, r.semantic)
        assertEquals(listOf("a"), r.hits.map { it.itemId })
        assertEquals(setOf(MatchReason.KEYWORD), r.hits.single().reasons)
        // Prefix + light stemming: "renewing" → "renew"*.
        assertEquals(listOf("a"), e.retriever.search("renewing passports", RetrievalCaller.VAULT_UI).hits.map { it.itemId })
    }

    @Test
    fun ftsQueryIsInjectionSafe() = runBlockingTest {
        val e = env(emb = null)
        e.item("a", "Quote \"marks\" and stars")
        for (q in listOf("\"", "*", "a\" OR \"b", "NEAR(a b)", "title:x", "-", "()", "^start", "marks\" *", "x AND", "日本語")) {
            e.retriever.search(q, RetrievalCaller.VAULT_UI) // must not throw
        }
        assertEquals(listOf("mark"), FtsQuery.stems("\"marks\""))
        assertEquals("\"mark\"* OR \"star\"*", FtsQuery.matchExpression(FtsQuery.stems("marks AND stars")))
        assertTrue(FtsQuery.stems("the a to").isEmpty())
    }

    @Test
    fun semanticListFindsParaphraseAndRrfFusesReasons() = runBlockingTest {
        // The fake embedder maps "tooth" to "dentist" so the paraphrase is reachable only via vectors.
        val e = env(FakeEmbedder(synonyms = mapOf("tooth" to "dentist")))
        e.item("d", "Book a dentist appointment")
        e.item("x", "Water the plants")
        e.indexer.indexPending()
        val kw = e.retriever.search("dentist", RetrievalCaller.VAULT_UI)
        assertEquals("d", kw.hits.first().itemId)
        assertEquals(setOf(MatchReason.KEYWORD, MatchReason.SEMANTIC), kw.hits.first().reasons)
        val para = e.retriever.search("tooth", RetrievalCaller.VAULT_UI)
        assertEquals(SemanticState.ON, para.semantic)
        assertEquals("d", para.hits.first().itemId)
        assertEquals(setOf(MatchReason.SEMANTIC), para.hits.first().reasons)
        assertEquals(0, para.keywordCount)
        // RRF score = Σ 1/(60 + rank): two lists at rank 1 beat one.
        assertTrue(kw.hits.first().score > 1.0 / 61 + 1e-9)
    }

    @Test
    fun embedderFailureFallsBackToKeywordAndReportsError() = runBlockingTest {
        val e = env()
        e.item("a", "Renew passport")
        e.emb!!.failWith = "timeout"
        val r = e.retriever.search("passport", RetrievalCaller.VAULT_UI)
        assertEquals(SemanticState.ERROR, r.semantic)
        assertEquals("timeout", r.semanticCode)
        assertEquals(listOf("a"), r.hits.map { it.itemId })
    }

    @Test
    fun entityGraphLinksProjectSiblingsAndProjectTitles() = runBlockingTest {
        val e = env(emb = null)
        e.store.append(listOf(GoalsCommand.CreateProject(Id("p1"), ProjectSnapshot("Kitchen renovation", area = "home"))), Actor.USER)
        e.item("t1", "Choose tiles", project = "p1")
        e.item("t2", "Call the electrician", project = "p1")
        e.item("t3", "Unrelated errand")
        val byProject = e.retriever.search("kitchen renovation", RetrievalCaller.VAULT_UI)
        assertEquals(setOf("t1", "t2"), byProject.hits.map { it.itemId }.toSet())
        assertTrue(byProject.hits.all { MatchReason.LINKED in it.reasons })
        assertEquals("Kitchen renovation", byProject.hits.first().linkedVia)
        val sibling = e.retriever.search("tiles", RetrievalCaller.VAULT_UI)
        assertEquals("t1", sibling.hits.first().itemId)
        assertTrue(sibling.hits.any { it.itemId == "t2" && it.reasons == setOf(MatchReason.LINKED) }, "sibling via shared project")
        assertFalse(sibling.hits.any { it.itemId == "t3" })
    }

    @Test
    fun callerFiltersSensitivityProvenanceAndDays() = runBlockingTest {
        val e = env(emb = null)
        e.item("u", "Invoice from vendor (mine)")
        e.item("n", "Invoice from vendor (note)", caps = listOf(CapSource.note("n1")))
        e.item("h", "Invoice for the clinic", sensitivity = "health")
        val ui = e.retriever.search("invoice", RetrievalCaller.VAULT_UI).hits.map { it.itemId }.toSet()
        assertEquals(setOf("u", "n", "h"), ui, "owner's Vault sees everything")
        val skill = e.retriever.search("invoice", RetrievalCaller.skill("general")).hits
        assertEquals(setOf("u", "n"), skill.map { it.itemId }.toSet(), "skills see normal sensitivity only")
        assertEquals(listOf(CapSource.note("n1")), skill.first { it.itemId == "n" }.caps, "untrusted caps travel with the hit")
        val planner = e.retriever.search("invoice", RetrievalCaller.PLANNER_CONTEXT).hits
        assertEquals(listOf("u"), planner.map { it.itemId }, "planner context: USER provenance only")
        val since = clock - 1500
        assertEquals(setOf("n", "h"), e.retriever.search("invoice", RetrievalCaller.VAULT_UI, sinceMs = since).hits.map { it.itemId }.toSet())
        assertEquals(8, (1..12).map { "inv$it" }.also { ids -> ids.forEach { e.item(it, "Invoice $it") } }.let { e.retriever.search("invoice", RetrievalCaller.VAULT_UI).hits.size })
    }

    @Test
    fun graphSeedFromUntrustedItemTaintsLinkedUserItems() = runBlockingTest {
        // Provenance laundering guard: a NOTE item in a USER project must not hand out USER-clean siblings.
        val e = env(emb = null)
        e.store.append(listOf(GoalsCommand.CreateProject(Id("p1"), ProjectSnapshot("Errands"))), Actor.USER)
        e.item("evil", "zzqx payload", caps = listOf(CapSource.note("n9")), project = "p1")
        e.item("mine", "Buy stamps", project = "p1")
        val hits = e.retriever.search("zzqx", RetrievalCaller.skill("general")).hits
        val mine = hits.first { it.itemId == "mine" }
        assertEquals(setOf(MatchReason.LINKED), mine.reasons)
        assertTrue(CapSource.note("n9") in mine.caps, "linked via an untrusted seed → untrusted")
        assertTrue(e.retriever.search("zzqx", RetrievalCaller.PLANNER_CONTEXT).hits.isEmpty(), "planner never gets it")
    }

    @Test
    fun recentShowsNewestFirstWithFilters() = runBlockingTest {
        val e = env(emb = null)
        e.item("a", "First")
        e.item("b", "Second", sensitivity = "money")
        e.item("c", "Third")
        assertEquals(listOf("c", "b", "a"), e.retriever.recent(RetrievalCaller.VAULT_UI).map { it.itemId })
        assertEquals(listOf("c", "a"), e.retriever.recent(RetrievalCaller.skill("x")).map { it.itemId })
    }

    @Test
    fun syntheticCorpusQualityFtsOnlyVsHybridWithFakeEmbedder() = runBlockingTest {
        // NOT a quality number: the fake embedder is a hashed bag of n-grams. The real numbers come from
        // `--selftest --phase vault` with EmbeddingGemma. This guards the plumbing + the FTS/graph floor.
        val fts = env(emb = null)
        RetrievalEval.seed(fts.store)
        val ftsM = RetrievalEval.evaluate { q -> fts.retriever.search(q, RetrievalCaller.VAULT_UI).hits.map { it.itemId } }
        println(ftsM.line("RETRIEVAL_EVAL fts_only(fake-free)"))
        val hyb = env(FakeEmbedder())
        RetrievalEval.seed(hyb.store)
        assertEquals(RetrievalEval.itemCount, hyb.indexer.indexPending())
        val hybM = RetrievalEval.evaluate { q -> hyb.retriever.search(q, RetrievalCaller.VAULT_UI).hits.map { it.itemId } }
        println(hybM.line("RETRIEVAL_EVAL hybrid(FAKE embedder, not real quality)"))
        assertTrue(RetrievalEval.queries.size >= 30)
        val kw = assertNotNull(ftsM.byGroup[RetrievalEval.GROUP_KEYWORD])
        assertTrue(kw.first >= 0.99 && kw.second >= 0.9, "keyword group must be (near) perfect with FTS: $kw")
        val linked = assertNotNull(ftsM.byGroup[RetrievalEval.GROUP_LINKED])
        assertTrue(linked.first >= 0.9, "linked group needs the entity graph: $linked")
        assertTrue(hybM.recallAt8 >= ftsM.recallAt8 - 0.05, "adding vectors must not wreck recall")
    }
}
