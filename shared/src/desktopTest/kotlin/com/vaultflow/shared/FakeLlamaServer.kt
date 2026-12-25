package com.vaultflow.shared

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import com.vaultflow.shared.brain.desk.LlamaBinaryStatus
import com.vaultflow.shared.brain.desk.LlamaLaunchEnv
import com.vaultflow.shared.brain.desk.LlamaServerManager
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit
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
 * Like the real server started with `--api-key`, `/completion` answers 401 unless the request carries
 * `Authorization: Bearer <requiredKey>` once [requiredKey] is set (by [launchEnv]'s fake launch).
 */
class FakeLlamaServer(
    var healthCode: Int = 200,
    var completionCode: Int = 200,
    var delayMs: Long = 0,
    var respond: (JsonObject) -> String = { "{}" },
    /** llama-server `stop_type` to report (null = field absent, like older builds). */
    var stopType: String? = null,
) : AutoCloseable {
    val bodies = CopyOnWriteArrayList<JsonObject>()
    @Volatile var requiredKey: String? = null
    val authHeaders = CopyOnWriteArrayList<String>()
    @Volatile var launches = 0

    /**
     * Desk OS boundary for `DeskBrainControl`: "launching" llama-server = arming this fake with the per-launch
     * key from the child environment (the real manager still runs: binary check seam, port probe seam, argv, key,
     * health polling, stop). Binary pinning itself is covered by `LlamaBinaryVerifierTest`.
     */
    fun launchEnv(): LlamaLaunchEnv = LlamaLaunchEnv(
        launcher = { _, env ->
            launches++
            requiredKey = env.getValue(LlamaServerManager.API_KEY_ENV)
            FakeLlamaProcess()
        },
        portInUse = { false },
        verifyBinaries = { LlamaBinaryStatus.VERIFIED_FOR_TESTS },
    )

    private fun authorized(ex: HttpExchange): Boolean {
        val h = ex.requestHeaders.getFirst("Authorization").orEmpty()
        authHeaders += h
        val key = requiredKey ?: return true
        return h == "Bearer $key"
    }
    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)

    init {
        server.createContext("/health") { ex ->
            val bytes = (if (healthCode == 200) """{"status":"ok"}""" else """{"error":"loading"}""").toByteArray()
            ex.sendResponseHeaders(healthCode, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.createContext("/completion") { ex ->
            if (!authorized(ex)) {
                ex.sendResponseHeaders(401, -1)
                ex.close()
                return@createContext
            }
            val body = Json.parseToJsonElement(ex.requestBody.readBytes().decodeToString()).jsonObject
            bodies += body
            if (delayMs > 0) Thread.sleep(delayMs)
            val content = respond(body)
            val out = buildString {
                append("{\"content\":")
                append(Json.encodeToString(String.serializer(), content))
                stopType?.let { append(",\"stop_type\":\"").append(it).append('"') }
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

/** A child process handle for fake launches: alive until destroyed. */
class FakeLlamaProcess(exitAfterStart: Boolean = false, private val exitCode: Int = 3) : Process() {
    @Volatile var alive = !exitAfterStart
    @Volatile var destroyed = false
    override fun getOutputStream(): OutputStream = OutputStream.nullOutputStream()
    override fun getInputStream(): InputStream = ByteArrayInputStream(ByteArray(0))
    override fun getErrorStream(): InputStream = ByteArrayInputStream(ByteArray(0))
    override fun waitFor(): Int = 0
    override fun waitFor(timeout: Long, unit: TimeUnit): Boolean = !alive
    override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else exitCode
    override fun destroy() { destroyed = true; alive = false }
    override fun isAlive(): Boolean = alive
    override fun pid(): Long = 4242L
}
