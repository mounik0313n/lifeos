package com.vaultflow.shared.mcp

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** JSON codecs for the Desk side of the Local MCP server (settings file, relay files, selftest parsing). */
object McpCodec {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    @Serializable
    private data class Settings(val enabled: Boolean = false)

    @Serializable
    data class RelayRequest(val client: String, val tool: String, val args: Map<String, String>)

    @Serializable
    private data class RelayResponse(val text: String, val isError: Boolean, val status: String, val ids: List<String> = emptyList())

    /** `mcp.json`: anything unreadable means OFF. */
    fun decodeEnabled(text: String?): Boolean = text?.let { runCatching { json.decodeFromString(Settings.serializer(), it).enabled }.getOrNull() } ?: false
    fun encodeEnabled(enabled: Boolean): String = json.encodeToString(Settings.serializer(), Settings(enabled))

    fun encodeRequest(r: RelayRequest): String = json.encodeToString(RelayRequest.serializer(), r)
    fun decodeRequest(text: String): RelayRequest? = runCatching { json.decodeFromString(RelayRequest.serializer(), text) }.getOrNull()

    fun encodeResponse(r: McpCallResult): String = json.encodeToString(RelayResponse.serializer(), RelayResponse(r.text, r.isError, r.status, r.ids))
    fun decodeResponse(text: String): McpCallResult? = runCatching {
        json.decodeFromString(RelayResponse.serializer(), text).let { McpCallResult(it.text, it.isError, it.status, it.ids) }
    }.getOrNull()

    private fun obj(line: String?): JsonObject? = line?.let { runCatching { json.parseToJsonElement(it).jsonObject }.getOrNull() }

    /** Text of a `tools/call` response (empty when it is not one). */
    fun resultText(line: String?): String = runCatching {
        obj(line)!!["result"]!!.jsonObject["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content
    }.getOrDefault("")

    fun errorCode(line: String?): Int? = runCatching { obj(line)!!["error"]!!.jsonObject["code"]!!.jsonPrimitive.intOrNull }.getOrNull()

    fun toolNames(line: String?): List<String>? = runCatching {
        obj(line)!!["result"]!!.jsonObject["tools"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
    }.getOrNull()

    fun serverName(line: String?): String? = runCatching {
        obj(line)!!["result"]!!.jsonObject["serverInfo"]!!.jsonObject["name"]!!.jsonPrimitive.contentOrNull
    }.getOrNull()
}
