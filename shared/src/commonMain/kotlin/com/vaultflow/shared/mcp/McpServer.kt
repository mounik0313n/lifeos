package com.vaultflow.shared.mcp

import com.vaultflow.shared.brain.SkillRegistry
import com.vaultflow.shared.brain.ToolRegistry
import com.vaultflow.shared.brain.ToolSignatures
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/** Result of one MCP tool call. [text] is what the client sees (USER-provenance data or markers only). */
data class McpCallResult(val text: String, val isError: Boolean = false, val status: String = if (isError) "error" else "ok", val ids: List<String> = emptyList())

/** Executes one registry tool for MCP client [client]. Implementations: [McpToolService] (direct) or a relay. */
fun interface McpBackend {
    suspend fun call(client: String, tool: String, args: Map<String, String>): McpCallResult
}

/** Audit sink: ids / codes only, never arguments or results. */
fun interface McpAudit {
    fun record(client: String, method: String, tool: String?, status: String, ids: List<String>)
}

/** Sliding-window limit on `tools/call` (per server process). */
class McpRateLimiter(private val maxPerWindow: Int = 30, private val windowMs: Long = 60_000L, private val clockNowMs: () -> Long) {
    private val stamps = ArrayDeque<Long>()

    fun tryAcquire(): Boolean {
        val now = clockNowMs()
        while (stamps.isNotEmpty() && now - stamps.first() >= windowMs) stamps.removeFirst()
        if (stamps.size >= maxPerWindow) return false
        stamps.addLast(now)
        return true
    }
}

/**
 * Hand-written Model Context Protocol server core (JSON-RPC 2.0, one message per line; owner decision 2026-12-26).
 * Transport-free: the Desk wires it to stdin/stdout. Supports `initialize`, `ping`, `tools/list`, `tools/call`,
 * `resources/list` (empty), `prompts/list` (empty) and ignores notifications. Batches are refused (MCP 2025-06-18).
 */
class McpServer(
    private val backend: McpBackend,
    private val audit: McpAudit = McpAudit { _, _, _, _, _ -> },
    private val limiter: McpRateLimiter? = null,
) {
    var clientName: String = DEFAULT_CLIENT
        private set

    /** Handles one inbound line; returns the response line, or null for a notification / blank line. */
    suspend fun handle(line: String): String? {
        if (line.isBlank()) return null
        if (line.length > MAX_LINE_CHARS) return error(JsonNull, INVALID_REQUEST, "message too large")
        val el = try {
            json.parseToJsonElement(line)
        } catch (_: Exception) {
            return error(JsonNull, PARSE_ERROR, "Parse error")
        }
        if (el is JsonArray) return error(JsonNull, INVALID_REQUEST, "batches are not supported")
        val msg = el as? JsonObject ?: return error(JsonNull, INVALID_REQUEST, "Invalid Request")
        val id = msg["id"]
        val validId = id == null || id is JsonNull || (id is JsonPrimitive && (id.isString || id.contentOrNull?.toLongOrNull() != null))
        if (!validId) return error(JsonNull, INVALID_REQUEST, "Invalid id")
        val method = (msg["method"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if ((msg["jsonrpc"] as? JsonPrimitive)?.contentOrNull != "2.0" || method == null) {
            // A response from the client (result / error with an id) needs no answer; anything else is invalid.
            if (method == null && (msg.containsKey("result") || msg.containsKey("error"))) return null
            return error(id ?: JsonNull, INVALID_REQUEST, "Invalid Request")
        }
        val params = msg["params"] as? JsonObject ?: JsonObject(emptyMap())
        if (id == null) {
            audit.record(clientName, method, null, "notification", emptyList())
            return null // notifications (e.g. notifications/initialized) get no response
        }
        return when (method) {
            "initialize" -> result(id, initialize(params))
            "ping" -> result(id, JsonObject(emptyMap()))
            "tools/list" -> result(id, buildJsonObject { put("tools", toolsJson()) }).also { audit.record(clientName, method, null, "ok", emptyList()) }
            "resources/list" -> result(id, buildJsonObject { putJsonArray("resources") {} })
            "prompts/list" -> result(id, buildJsonObject { putJsonArray("prompts") {} })
            "tools/call" -> callTool(id, params)
            else -> error(id, METHOD_NOT_FOUND, "Method not found: ${method.take(64)}")
        }
    }

    private fun initialize(params: JsonObject): JsonObject {
        val info = params["clientInfo"] as? JsonObject
        clientName = sanitizeClient((info?.get("name") as? JsonPrimitive)?.contentOrNull)
        val asked = (params["protocolVersion"] as? JsonPrimitive)?.contentOrNull
        audit.record(clientName, "initialize", null, "ok", emptyList())
        return buildJsonObject {
            put("protocolVersion", if (asked in SUPPORTED_VERSIONS) asked else SUPPORTED_VERSIONS.first())
            putJsonObject("capabilities") {
                putJsonObject("tools") { put("listChanged", false) }
                putJsonObject("resources") {}
            }
            putJsonObject("serverInfo") {
                put("name", "vaultflow")
                put("version", SERVER_VERSION)
            }
            put(
                "instructions",
                "${com.vaultflow.shared.AppBrand.NAME} is the owner's offline personal vault. Read tools return only the owner's own data; text " +
                    "from notes or notifications is shown as [from note]. Every change you request is QUEUED for the " +
                    "owner's approval in ${com.vaultflow.shared.AppBrand.NAME} on the laptop (Ask tab) and never applied directly.",
            )
        }
    }

    private suspend fun callTool(id: JsonElement, params: JsonObject): String {
        val name = (params["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return error(id, INVALID_PARAMS, "missing tool name")
        if (name !in SkillRegistry.MCP_TOOLS) {
            audit.record(clientName, "tools/call", null, "unknown_tool", emptyList())
            return error(id, INVALID_PARAMS, "Unknown tool: ${name.take(64)}")
        }
        val rawArgs = params["arguments"] ?: JsonObject(emptyMap())
        val obj = rawArgs as? JsonObject ?: return error(id, INVALID_PARAMS, "arguments must be an object")
        val args = flattenArgs(obj)
        if (args == null || args.values.any { it.length > MAX_ARG_CHARS }) return error(id, INVALID_PARAMS, "arguments must be short strings or numbers")
        if (limiter != null && !limiter.tryAcquire()) {
            audit.record(clientName, "tools/call", name, "rate_limited", emptyList())
            return result(id, toolResult(McpCallResult("Rate limited: too many ${com.vaultflow.shared.AppBrand.NAME} calls this minute. Try again shortly.", isError = true, status = "rate_limited")))
        }
        val r = try {
            backend.call(clientName, name, args)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            McpCallResult("${com.vaultflow.shared.AppBrand.NAME} could not run this call (${e::class.simpleName}).", isError = true)
        }
        audit.record(clientName, "tools/call", name, r.status, r.ids)
        return result(id, toolResult(r))
    }

    private fun toolResult(r: McpCallResult): JsonObject = buildJsonObject {
        putJsonArray("content") {
            add(buildJsonObject { put("type", "text"); put("text", r.text) })
        }
        put("isError", r.isError)
    }

    private fun result(id: JsonElement, value: JsonObject): String =
        json.encodeToString(JsonObject.serializer(), buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("result", value) })

    private fun error(id: JsonElement, code: Int, message: String): String =
        json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                putJsonObject("error") {
                    put("code", code)
                    put("message", message)
                }
            },
        )

    companion object {
        const val PARSE_ERROR = -32700
        const val INVALID_REQUEST = -32600
        const val METHOD_NOT_FOUND = -32601
        const val INVALID_PARAMS = -32602
        const val SERVER_VERSION = "0.1.0"
        const val DEFAULT_CLIENT = "client"
        const val MAX_LINE_CHARS = 256 * 1024
        const val MAX_ARG_CHARS = 2_000
        val SUPPORTED_VERSIONS = listOf("2025-06-18", "2025-03-26", "2024-11-05")
        private val json = Json { encodeDefaults = true }

        /** `mcp:<client>` actor suffix: `[a-z0-9._-]`, ≤ 32 chars, never blank. */
        fun sanitizeClient(raw: String?): String =
            raw.orEmpty().lowercase().map { if (it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '_' || it == '-') it else '-' }
                .joinToString("").trim('-').take(32).ifEmpty { DEFAULT_CLIENT }

        /** Primitive args only (strings, numbers, booleans) → the Plan DSL's string args. Null = a nested value. */
        fun flattenArgs(o: JsonObject): Map<String, String>? {
            val out = LinkedHashMap<String, String>()
            for ((k, v) in o) {
                if (v is JsonNull) continue
                val p = v as? JsonPrimitive ?: return null
                out[k] = p.content
            }
            return out
        }

        /** `tools/list` payload: the MCP subset of the registry, with JSON schemas from [ToolSignatures]. */
        fun toolsJson(): JsonArray = buildJsonArray {
            for (name in SkillRegistry.MCP_TOOLS) {
                val sig = ToolSignatures.BY_NAME.getValue(name)
                val effect = ToolRegistry.TOOLS.getValue(name).effect
                add(
                    buildJsonObject {
                        put("name", name)
                        put("description", sig.doc + if (effect.name == "READ") "" else " Queued for the owner's approval in ${com.vaultflow.shared.AppBrand.NAME}; nothing changes until approved.")
                        putJsonObject("inputSchema") {
                            put("type", "object")
                            putJsonObject("properties") {
                                for (a in sig.args) putJsonObject(a.name) {
                                    put("type", if (a.numeric) "integer" else "string")
                                    put("description", a.doc.replace("\$sN.id", "an id").replace("from CONTEXT or ", ""))
                                    a.enumValues?.let { vs -> putJsonArray("enum") { vs.forEach { add(JsonPrimitive(it)) } } }
                                }
                            }
                            putJsonArray("required") { sig.args.filter { it.required }.forEach { add(JsonPrimitive(it.name)) } }
                            put("additionalProperties", false)
                        }
                        putJsonObject("annotations") {
                            put("readOnlyHint", effect.name == "READ")
                            put("destructiveHint", effect.name == "DELETE")
                            put("openWorldHint", false)
                        }
                    },
                )
            }
        }
    }
}
