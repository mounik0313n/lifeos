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
    /** Wave 2: 16k (q8_0 KV cache keeps VRAM near the old 8k f16 size); 8k overflowed with Telugu few-shots. */
    val contextSize: Int = 16384,
    /** Wave 2 (heat): CPU threads for llama-server (`-t`). */
    val threads: Int = 6,
    /** Wave 2: KV cache type for K and V (`-ctk`/`-ctv`, needs flash attention); blank = llama.cpp default (f16). */
    val kvCacheType: String = "q8_0",
    /** Wave 2 (heat): stop llama-server after this many idle minutes; the next Ask restarts + warms it. 0 = never. */
    val idleUnloadMinutes: Int = 15,
    /**
     * Start (or attach to) llama-server when the Desk app opens (QA P0: default ON). [DeskBrainControl.start]
     * still refuses a model that is not VERIFIED, so a missing model only shows a status line.
     */
    val autoStart: Boolean = true,
    val startupTimeoutSec: Int = 180,
    val extraArgs: List<String> = emptyList(),
    /** 2 = autoStart default flipped to true (files written before carry no version and get migrated once). */
    val settingsVersion: Int = CURRENT_VERSION,
) {
    companion object {
        const val CURRENT_VERSION = 3

        /** v2 files carry the old 8k default context: v3 moves them to 16k once (custom sizes are kept). */
        const val OLD_DEFAULT_CONTEXT = 8192
    }

    val baseUrl: String get() = "http://127.0.0.1:$port"
}

object BrainSettingsStore {
    const val FILE_NAME = "brain.json"
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

    fun loadOrCreate(profileDir: File): BrainSettings {
        val f = File(profileDir, FILE_NAME)
        if (f.isFile) {
            runCatching {
                val text = f.readText(Charsets.UTF_8)
                val loaded = json.decodeFromString(BrainSettings.serializer(), text)
                // One-time migration: pre-v2 files were written with the old `autoStart: false` default.
                if (!text.contains("\"settingsVersion\"")) {
                    val migrated = loaded.copy(
                        autoStart = true,
                        contextSize = if (loaded.contextSize == BrainSettings.OLD_DEFAULT_CONTEXT) BrainSettings().contextSize else loaded.contextSize,
                        settingsVersion = BrainSettings.CURRENT_VERSION,
                    )
                    runCatching { f.writeText(json.encodeToString(BrainSettings.serializer(), migrated), Charsets.UTF_8) }
                    return migrated
                }
                if (loaded.settingsVersion < 3) {
                    val migrated = loaded.copy(
                        contextSize = if (loaded.contextSize == BrainSettings.OLD_DEFAULT_CONTEXT) BrainSettings().contextSize else loaded.contextSize,
                        settingsVersion = BrainSettings.CURRENT_VERSION,
                    )
                    runCatching { f.writeText(json.encodeToString(BrainSettings.serializer(), migrated), Charsets.UTF_8) }
                    return migrated
                }
                return loaded
            }
            // Corrupt file: keep it for the owner to inspect, fall back to defaults in memory.
            return BrainSettings()
        }
        val defaults = BrainSettings()
        profileDir.mkdirs()
        f.writeText(json.encodeToString(BrainSettings.serializer(), defaults), Charsets.UTF_8)
        return defaults
    }
}
