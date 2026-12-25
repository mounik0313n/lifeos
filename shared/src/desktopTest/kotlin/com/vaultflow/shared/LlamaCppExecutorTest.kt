package com.vaultflow.shared

import com.vaultflow.shared.brain.desk.LlamaCppExecutor
import com.vaultflow.shared.brain.desk.Qwen3ChatMl
import com.vaultflow.shared.brain.llm.LlmError
import com.vaultflow.shared.brain.llm.LlmMessage
import com.vaultflow.shared.brain.llm.LlmRequest
import com.vaultflow.shared.brain.llm.LlmResult
import com.vaultflow.shared.brain.llm.LlmRole
import java.net.ServerSocket
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonPrimitive

class LlamaCppExecutorTest {
    private val req = LlmRequest(
        messages = listOf(LlmMessage(LlmRole.SYSTEM, "sys"), LlmMessage(LlmRole.USER, "SECRET-PROMPT-TEXT")),
        grammar = "root ::= \"{}\"",
        maxTokens = 64,
        timeoutMs = 5_000,
        requestId = "t1",
    )

    @Test
    fun refusesEveryNonLoopbackHost() {
        for (bad in listOf(
            "http://localhost:8080", "http://10.0.0.5:8080", "http://192.168.1.2", "https://127.0.0.1:8080",
            "http://127.0.0.1.evil.com:80", "http://user@127.0.0.1:80", "http://example.com", "ftp://127.0.0.1",
            "http://127.0.0.2:8080", "http://0.0.0.0:8080", "http://127.0.0.1:8080/proxy",
        )) {
            assertFailsWith<IllegalArgumentException>(bad) { LlamaCppExecutor(bad, "m") }
        }
        assertEquals("127.0.0.1", LlamaCppExecutor("http://127.0.0.1:18089", "m").baseUri.host)
        assertEquals("[::1]", LlamaCppExecutor("http://[::1]:18089/", "m").baseUri.host)
    }

    @Test
    fun qwenChatMlDisablesThinking() {
        val p = Qwen3ChatMl.render(req.messages)
        assertTrue(p.startsWith("<|im_start|>system\nsys<|im_end|>\n<|im_start|>user\nSECRET-PROMPT-TEXT<|im_end|>\n"))
        assertTrue(p.endsWith("<|im_start|>assistant\n<think>\n\n</think>\n\n"))
    }

    @Test
    fun postsCompletionWithGrammarAndParsesTimings() = runBlockingTest {
        FakeLlamaServer(respond = { "{\"steps\":[]}" }).use { srv ->
            val logs = mutableListOf<String>()
            val results = mutableListOf<LlmResult>()
            val exec = LlamaCppExecutor(srv.baseUrl, "qwen", onResult = { results += it }, log = { logs += it })
            assertTrue(exec.health())
            val r = assertIs<LlmResult.Success>(exec.generate(req))
            assertEquals("{\"steps\":[]}", r.text)
            assertEquals(420, r.promptTokens)
            assertEquals(17, r.completionTokens)
            assertEquals(31.5, r.tokensPerSecond)
            val body = srv.bodies.single()
            assertEquals("root ::= \"{}\"", body["grammar"]!!.jsonPrimitive.content)
            assertEquals(64, body["n_predict"]!!.jsonPrimitive.content.toInt())
            assertTrue(body["prompt"]!!.jsonPrimitive.content.endsWith("</think>\n\n"))
            assertTrue(body["stop"].toString().contains("<|im_end|>"))
            assertEquals(1, results.size)
            assertFalse(logs.any { it.contains("SECRET-PROMPT-TEXT") || it.contains("steps") }, "no content in logs")
        }
    }

    @Test
    fun generationCutByTheContextWindowIsAContextFullFailure() = runBlockingTest {
        FakeLlamaServer(respond = { "{\"steps\":[{\"id\"" }, stopType = "limit").use { srv ->
            val r = assertIs<LlmResult.Failure>(LlamaCppExecutor(srv.baseUrl, "qwen").generate(req))
            assertEquals(LlmError.BadOutput(LlamaCppExecutor.CONTEXT_FULL), r.error)
        }
        FakeLlamaServer(respond = { "{}" }, stopType = "eos").use { srv ->
            assertIs<LlmResult.Success>(LlamaCppExecutor(srv.baseUrl, "qwen").generate(req))
        }
    }

    @Test
    fun jsonSchemaIsSentAsObject() = runBlockingTest {
        FakeLlamaServer(respond = { "{}" }).use { srv ->
            LlamaCppExecutor(srv.baseUrl, "qwen").generate(req.copy(grammar = null, jsonSchema = """{"type":"object"}"""))
            assertEquals("""{"type":"object"}""", srv.bodies.single()["json_schema"].toString())
        }
    }

    @Test
    fun connectionRefusedIsUnavailable() = runBlockingTest {
        val port = ServerSocket(0).use { it.localPort }
        val exec = LlamaCppExecutor("http://127.0.0.1:$port", "qwen")
        assertFalse(exec.health())
        val r = assertIs<LlmResult.Failure>(exec.generate(req))
        assertIs<LlmError.Unavailable>(r.error)
    }

    @Test
    fun slowServerTimesOut() = runBlockingTest {
        FakeLlamaServer(delayMs = 1_500, respond = { "{}" }).use { srv ->
            val r = assertIs<LlmResult.Failure>(LlamaCppExecutor(srv.baseUrl, "qwen").generate(req.copy(timeoutMs = 300)))
            assertIs<LlmError.Timeout>(r.error)
        }
    }

    @Test
    fun loadingAndHttpErrorsAreTyped() = runBlockingTest {
        FakeLlamaServer(healthCode = 503, completionCode = 503).use { srv ->
            val exec = LlamaCppExecutor(srv.baseUrl, "qwen")
            assertFalse(exec.health())
            assertEquals(LlmError.Unavailable("loading"), assertIs<LlmResult.Failure>(exec.generate(req)).error)
            srv.completionCode = 500
            assertEquals(LlmError.BadOutput("http_500"), assertIs<LlmResult.Failure>(exec.generate(req)).error)
        }
    }
}
