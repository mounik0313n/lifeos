package com.vaultflow.shared.brain.desk

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Desk device-local brain settings (`<profile>/brain.json`, NOT synced, separate from any other
 * Desk settings file). Created with defaults on first run.
 */
@Serializable
data class BrainSettings(
    val llamaServerPath: String = "C:\\Dev\\lifeos-models\\llama\\llama-server.exe",
    val modelPath: String = "C:\\Dev\\lifeos-models\\Qwen3-8B-Q4_K_M.gguf",
    /** Manifest entry id in the bundled `brain/models.json`. */
    val modelId: String = "qwen3-8b-q4",
    val port: Int = 18089,
    val gpuLayers: Int = 99,
    val contextSize: Int = 8192,
    /** Start (or attach to) llama-server when the Desk app opens. */
    val autoStart: Boolean = false,
    val startupTimeoutSec: Int = 180,
    val extraArgs: List<String> = emptyList(),
) {
    val baseUrl: String get() = "http://127.0.0.1:$port"
}

object BrainSettingsStore {
    const val FILE_NAME = "brain.json"
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

    fun loadOrCreate(profileDir: File): BrainSettings {
        val f = File(profileDir, FILE_NAME)
        if (f.isFile) {
            runCatching { return json.decodeFromString(BrainSettings.serializer(), f.readText(Charsets.UTF_8)) }
            // Corrupt file: keep it for the owner to inspect, fall back to defaults in memory.
            return BrainSettings()
        }
        val defaults = BrainSettings()
        profileDir.mkdirs()
        f.writeText(json.encodeToString(BrainSettings.serializer(), defaults), Charsets.UTF_8)
        return defaults
    }
}
