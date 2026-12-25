package com.vaultflow.shared

import com.vaultflow.shared.brain.desk.EmbedderSettings
import com.vaultflow.shared.brain.desk.EmbedderSettingsStore
import com.vaultflow.shared.brain.desk.LlamaCppEmbedder
import com.vaultflow.shared.brain.desk.LlamaServerManager
import com.vaultflow.shared.brain.desk.ModelInstaller
import com.vaultflow.shared.brain.desk.ModelManifest
import com.vaultflow.shared.brain.desk.ModelManifestEntry
import com.vaultflow.shared.brain.desk.ModelCheck
import com.vaultflow.shared.brain.embed.EmbedInput
import com.vaultflow.shared.brain.embed.EmbedResult
import java.io.File
import java.net.ServerSocket
import java.security.MessageDigest
import kotlin.io.path.createTempDirectory
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Slice 9a Desk embedder: loopback guard, request shape, Matryoshka 256 + L2, failure codes, installer. */
class LlamaCppEmbedderTest {
    @Test
    fun refusesNonLoopbackUrls() {
        for (bad in listOf("http://localhost:18090", "http://10.0.0.2:18090", "https://127.0.0.1:18090", "http://127.0.0.1:18090/v1", "http://u@127.0.0.1:1", "http://example.com")) {
            assertFailsWith<IllegalArgumentException>(bad) { LlamaCppEmbedder(bad, "m@256") }
        }
        assertEquals("127.0.0.1", LlamaCppEmbedder("http://127.0.0.1:18090", "m@256").baseUri.host)
        assertEquals("[::1]", LlamaCppEmbedder("http://[::1]:18090", "m@256").baseUri.host)
    }

    @Test
    fun embedsWithTaskPrefixesTruncatesTo256AndNormalises() = runBlockingTest {
        FakeEmbeddingServer(reverse = true).use { srv ->
            val e = LlamaCppEmbedder(srv.baseUrl, "fake@256", dims = 256, batchSize = 2)
            assertTrue(e.health())
            val r = e.embed(listOf(EmbedInput.Query("tooth pain"), EmbedInput.Document("Book dentist", ""), EmbedInput.Document("Pay rent", "on the 1st")))
            assertIs<EmbedResult.Success>(r)
            assertEquals(3, r.vectors.size)
            for (v in r.vectors) {
                assertEquals(256, v.size)
                assertTrue(abs(sqrt(v.sumOf { it.toDouble() * it }) - 1.0) < 1e-5)
            }
            assertEquals(
                listOf("task: search result | query: tooth pain", "title: Book dentist | text: Book dentist", "title: Pay rent | text: on the 1st"),
                srv.inputs.toList(),
                "EmbeddingGemma prompt format, batched 2 + 1",
            )
            // Order follows `index`, not array position (server reversed it): the first vector is the query's.
            val expected = srv.vector("task: search result | query: tooth pain", 768).take(256)
            val n = sqrt(expected.sumOf { it * it })
            assertTrue(abs(r.vectors[0][0] - expected[0] / n) < 1e-5)
        }
    }

    @Test
    fun failureCodesAreShortAndContentFree() = runBlockingTest {
        FakeEmbeddingServer(code = 503).use { s ->
            assertEquals("unavailable:loading", (LlamaCppEmbedder(s.baseUrl, "m").embed(listOf(EmbedInput.Query("x"))) as EmbedResult.Failure).code)
        }
        FakeEmbeddingServer(code = 500).use { s ->
            assertEquals("bad_output:http_500", (LlamaCppEmbedder(s.baseUrl, "m").embed(listOf(EmbedInput.Query("x"))) as EmbedResult.Failure).code)
        }
        FakeEmbeddingServer(dims = 128).use { s ->
            assertEquals("bad_output:dims", (LlamaCppEmbedder(s.baseUrl, "m").embed(listOf(EmbedInput.Query("x"))) as EmbedResult.Failure).code)
        }
        FakeEmbeddingServer(rawBody = "not json").use { s ->
            assertEquals("bad_output:body_not_json", (LlamaCppEmbedder(s.baseUrl, "m").embed(listOf(EmbedInput.Query("x"))) as EmbedResult.Failure).code)
        }
        FakeEmbeddingServer(vector = { _, d -> List(d) { 0.0 } }).use { s ->
            assertEquals("bad_output:zero_vector", (LlamaCppEmbedder(s.baseUrl, "m").embed(listOf(EmbedInput.Query("x"))) as EmbedResult.Failure).code)
        }
        val freePort = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        val refused = LlamaCppEmbedder("http://127.0.0.1:$freePort", "m").embed(listOf(EmbedInput.Query("secret text")))
        assertIs<EmbedResult.Failure>(refused)
        assertTrue(refused.code.startsWith("unavailable"), refused.code)
        assertTrue("secret" !in refused.code)
    }

    @Test
    fun embedderSettingsLaunchASecondLoopbackServerWithEmbeddingFlags() {
        val s = EmbedderSettings()
        assertEquals("http://127.0.0.1:18090", s.baseUrl)
        val cmd = LlamaServerManager(s.asServerSettings(), health = { false }).command()
        assertEquals(listOf("--host", "127.0.0.1"), cmd.subList(1, 3))
        assertTrue(cmd.containsAll(listOf("--embedding", "--pooling", "mean", "--port", "18090")))
        val dir = createTempDirectory("vf-emb-settings-").toFile()
        try {
            assertEquals(EmbedderSettings(), EmbedderSettingsStore.loadOrCreate(dir))
            File(dir, EmbedderSettingsStore.FILE_NAME).writeText("""{"port":19090,"autoStart":false}""")
            assertEquals(19090, EmbedderSettingsStore.loadOrCreate(dir).port)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bundledManifestPinsEmbeddingGemma() {
        val e = ModelManifest.bundled().entry(EmbedderSettings().modelId)!!
        assertTrue(e.isPinned)
        assertEquals(333_590_944L, e.size)
        assertEquals("b5ce9d77a3fc4b3b39ccb5643c36777911cc4eb46a66962eadfa3f5f60490d63", e.sha256)
    }

    @Test
    fun chatModelAndEmbedderStayActiveTogether() = runBlockingTest {
        // Before Slice 9a install() deactivated EVERY model, so the embedder would have switched off the chat model.
        val db = createTestDatabase()
        val a = ByteArray(1000) { it.toByte() }
        val b = ByteArray(2000) { (it * 3).toByte() }
        fun sha(x: ByteArray) = MessageDigest.getInstance("SHA-256").digest(x).joinToString("") { "%02x".format(it) }
        val m = ModelManifest(listOf(ModelManifestEntry("chat", "c.gguf", 1000, sha(a), "v1"), ModelManifestEntry("embed", "e.gguf", 2000, sha(b), "v1")))
        val dir = createTempDirectory("vf-two-models-").toFile()
        try {
            val fa = File(dir, "c.gguf").apply { writeBytes(a) }
            val fb = File(dir, "e.gguf").apply { writeBytes(b) }
            val inst = ModelInstaller(m, { 1L })
            assertIs<ModelCheck.Verified>(inst.install("chat", fa, db.brainQueries))
            assertIs<ModelCheck.Verified>(inst.install("embed", fb, db.brainQueries))
            assertEquals(setOf("chat@v1", "embed@v1"), db.brainQueries.selectLocalModels().executeAsList().filter { it.active == 1L }.map { it.id }.toSet())
            assertIs<ModelCheck.Verified>(inst.fastCheck("chat", fa, db.brainQueries), "chat still verified without re-hash")
            assertIs<ModelCheck.Verified>(inst.fastCheck("embed", fb, db.brainQueries))
        } finally {
            dir.deleteRecursively()
        }
    }
}
