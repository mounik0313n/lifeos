package com.vaultflow.shared

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Fake llama-server `--embedding` (true network boundary) on 127.0.0.1:<ephemeral>: `/health` and the
 * OpenAI-shaped `POST /v1/embeddings` that the real b13368 server returns (`data[i] = {index, embedding}`).
 * [vector] maps each input string to a full-width (768-d by default) vector; [reverse] shuffles the
 * `data` order to prove the client sorts by `index`.
 */
class FakeEmbeddingServer(
    var healthCode: Int = 200,
    var code: Int = 200,
    var dims: Int = 768,
    var reverse: Boolean = false,
    var rawBody: String? = null,
    var vector: (String, Int) -> List<Double> = { text, d -> List(d) { i -> ((text.hashCode() xor (i * 2654435761L).toInt()) % 1000) / 1000.0 } },
) : AutoCloseable {
    val inputs = CopyOnWriteArrayList<String>()
    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)

    init {
        server.createContext("/health") { ex ->
            val b = """{"status":"ok"}""".toByteArray()
            ex.sendResponseHeaders(healthCode, b.size.toLong())
            ex.responseBody.use { it.write(b) }
        }
        server.createContext("/v1/embeddings") { ex ->
            val body = Json.parseToJsonElement(ex.requestBody.readBytes().decodeToString()).jsonObject
            val texts = body["input"]!!.jsonArray.map { it.jsonPrimitive.content }
            inputs += texts
            val items = texts.mapIndexed { i, t -> """{"object":"embedding","index":$i,"embedding":[${vector(t, dims).joinToString(",")}]}""" }
            val data = if (reverse) items.reversed() else items
            val out = (rawBody ?: """{"model":"fake","object":"list","usage":{"prompt_tokens":1,"total_tokens":1},"data":[${data.joinToString(",")}]}""").toByteArray()
            ex.sendResponseHeaders(code, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        server.start()
    }

    val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

    override fun close() = server.stop(0)

    companion object {
        /** The parsed request (exposed for assertions). */
        fun parse(body: String): JsonObject = Json.parseToJsonElement(body).jsonObject
    }
}
