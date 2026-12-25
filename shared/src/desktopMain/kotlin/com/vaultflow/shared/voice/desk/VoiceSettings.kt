package com.vaultflow.shared.voice.desk

import com.vaultflow.shared.voice.VoiceConfig
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Desk device-local voice settings (`<profile>/voice.json`, NOT synced, NOT event-sourced; same
 * pattern as `brain.json` / `embedder.json`). Every field has a default so older files still load.
 */
@Serializable
data class VoiceSettings(
    /** Folder holding the pinned whisper.cpp CPU build (`whisper-cli.exe` + its DLLs). */
    val whisperDir: String = "C:\\Dev\\lifeos-models\\voice\\whisper\\Release",
    val modelPath: String = "C:\\Dev\\lifeos-models\\voice\\ggml-small-q5_1.bin",
    val vadModelPath: String = "C:\\Dev\\lifeos-models\\voice\\ggml-silero-v5.1.2.bin",
    /** Manifest ids in the bundled `voice/voice-models.json`. */
    val modelId: String = VoiceManifest.MODEL_SMALL_Q5_1,
    val vadModelId: String = VoiceManifest.MODEL_SILERO_VAD,
    /** whisper `-l` value: `auto` detects English / Hindi (Hinglish) per utterance. */
    val language: String = "auto",
    val threads: Int = 6, // wave 2 (heat): was 8; WhisperCppStt caps at 6
    /** Shrink whisper's 30 s encoder window to the utterance length (`-ac`); big latency win for short speech. */
    val adaptiveAudioCtx: Boolean = true,
    val timeoutSec: Int = 60,
    /** Mixer name substring for the microphone; blank = system default input. */
    val micDevice: String = "",
    /** Mic button behaviour: `push` (hold) or `toggle` (click start/stop, 30 s max). */
    val micMode: String = MODE_TOGGLE,
    /** Speak replies/confirmations for VOICE-initiated runs (typed /ask never speaks). */
    val speakReplies: Boolean = true,
    /** SAPI rate -10..10. */
    val ttsRate: Int = 0,
    /** `sapi` (built-in Windows voice), `piper` (only if installed AND pinned), or `off`. */
    val ttsEngine: String = TTS_SAPI,
    /** Substring of a SAPI voice description; blank = Windows default voice. */
    val sapiVoice: String = "",
    val piperPath: String = "",
    val piperVoicePath: String = "",
    val confirmMs: Long = 1_500L,
    val maxToggleSec: Int = 30,
    /** Hold the hotkey this long (ms) to start push-to-talk instead of just opening the bar. */
    val holdToTalkMs: Long = 350L,
) {
    fun config(): VoiceConfig = VoiceConfig(
        speakReplies = speakReplies && ttsEngine != TTS_OFF,
        ttsRate = ttsRate.coerceIn(-10, 10),
        confirmMs = confirmMs.coerceIn(0L, 10_000L),
        maxToggleMs = maxToggleSec.coerceIn(1, 120) * 1000L,
    )

    companion object {
        const val MODE_PUSH = "push"
        const val MODE_TOGGLE = "toggle"
        const val TTS_SAPI = "sapi"
        const val TTS_PIPER = "piper"
        const val TTS_OFF = "off"
    }
}

object VoiceSettingsStore {
    const val FILE_NAME = "voice.json"
    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true; encodeDefaults = true }

    fun loadOrCreate(profileDir: File): VoiceSettings {
        val f = File(profileDir, FILE_NAME)
        if (f.isFile) {
            // Corrupt file: kept for the owner to inspect; defaults in memory.
            return runCatching { json.decodeFromString(VoiceSettings.serializer(), f.readText(Charsets.UTF_8)) }
                .getOrDefault(VoiceSettings())
        }
        val defaults = VoiceSettings()
        save(profileDir, defaults)
        return defaults
    }

    fun save(profileDir: File, settings: VoiceSettings) {
        profileDir.mkdirs()
        File(profileDir, FILE_NAME).writeText(json.encodeToString(VoiceSettings.serializer(), settings), Charsets.UTF_8)
    }

    fun encode(settings: VoiceSettings): String = json.encodeToString(VoiceSettings.serializer(), settings)

    fun decode(text: String): VoiceSettings = json.decodeFromString(VoiceSettings.serializer(), text)
}
