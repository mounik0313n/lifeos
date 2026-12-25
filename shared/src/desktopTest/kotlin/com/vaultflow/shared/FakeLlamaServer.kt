package com.vaultflow.shared

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/**
 * Fake `llama-server` (true network boundary) on 127.0.0.1:<ephemeral> using the JDK HTTP server.
 * [respond] receives the parsed `/completion` body and returns the generated `content`.
 */
class FakeLlamaServer(
    var healthCode: Int = 200,
    var completionCode: Int = 200,
    var delayMs: Long = 0,
    var respond: (JsonObject) -> String = { "{}" },
) : AutoCloseable {
    val bodies = CopyOnWriteArrayList<JsonObject>()
    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)

    init {
        server.createContext("/health") { ex ->
            val bytes = (if (healthCode == 200) """{"status":"ok"}""" else """{"error":"loading"}""").toByteArray()
            ex.sendResponseHeaders(healthCode, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/completion") { ex ->
            val body = Json.parseToJsonElement(ex.requestBody.readBytes().decodeToString()).jsonObject
            bodies += body
            if (delayMs > 0) Thread.sleep(delayMs)
            val content = respond(body)
            val out = buildString {
                append("{\"content\":")
                append(Json.encodeToString(String.serializer(), content))
                append(",\"tokens_predicted\":17,\"tokens_evaluated\":420,\"timings\":{\"predicted_per_second\":31.5}}")
            }.toByteArray()
            ex.sendResponseHeaders(completionCode, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        server.start()
    }

    val port: Int get() = server.address.port
    val baseUrl: String get() = "http://127.0.0.1:$port"

    override fun close() = server.stop(0)
}
