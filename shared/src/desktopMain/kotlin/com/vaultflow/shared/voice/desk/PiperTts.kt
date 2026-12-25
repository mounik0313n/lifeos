package com.vaultflow.shared.voice.desk

import com.vaultflow.shared.brain.desk.ModelCheck
import com.vaultflow.shared.brain.desk.ModelInstaller
import com.vaultflow.shared.brain.desk.ModelManifest
import com.vaultflow.shared.voice.SpeechToTextException
import com.vaultflow.shared.voice.TextToSpeech
import java.io.File
import java.util.concurrent.TimeUnit
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.SourceDataLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * OPTIONAL Piper adapter (only used when the owner installs Piper and sets `ttsEngine = "piper"`).
 * Not installed today, and nothing here downloads anything. Refuses to run unless BOTH
 * `piper.exe` and the voice `.onnx` match pinned entries in `voice/voice-models.json` (the entries
 * ship UNPINNED, so this adapter refuses until a developer pins the owner's files).
 * Runs `piper --model <voice> --output_raw` with the text on stdin and plays the raw 16-bit mono
 * PCM through `javax.sound` (sample rate from `<voice>.json`, default 22050). stderr is discarded.
 */
class PiperTts(
    private val settings: () -> VoiceSettings,
    manifest: ModelManifest = VoiceManifest.bundled(),
    private val launcher: (List<String>) -> Process = { cmd ->
        ProcessBuilder(cmd).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    },
) : TextToSpeech {
    private val installer = ModelInstaller(manifest)
    @Volatile private var current: Process? = null
    @Volatile private var line: SourceDataLine? = null

    /** Null when ready; otherwise a content-free refusal code. */
    fun check(): String? {
        val s = settings()
        val exe = installer.verify(VoiceManifest.PIPER_EXE, File(s.piperPath))
        if (exe !is ModelCheck.Verified) return "piper_not_ready:${exe::class.simpleName}"
        val voice = installer.verify(VoiceManifest.PIPER_VOICE, File(s.piperVoicePath))
        if (voice !is ModelCheck.Verified) return "piper_not_ready:${voice::class.simpleName}"
        return null
    }

    override suspend fun speak(text: String, rate: Int) = withContext(Dispatchers.IO) {
        if (text.isBlank()) return@withContext
        check()?.let { throw SpeechToTextException(it) }
        val s = settings()
        val sampleRate = sampleRateOf(File(s.piperVoicePath + ".json"))
        val lengthScale = (1.0 - rate.coerceIn(-10, 10) * 0.05).coerceIn(0.5, 1.5)
        val p = launcher(listOf(s.piperPath, "--model", s.piperVoicePath, "--output_raw", "--length_scale", "%.2f".format(lengthScale)))
        current = p
        try {
            p.outputStream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            val fmt = AudioFormat(sampleRate.toFloat(), 16, 1, true, false)
            val out = AudioSystem.getSourceDataLine(fmt).also { it.open(fmt); it.start() }
            line = out
            val buf = ByteArray(4096)
            p.inputStream.use { input ->
                while (currentCoroutineContext().isActive && current === p) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n - (n and 1))
                }
            }
            if (current === p) out.drain()
            out.close()
        } finally {
            if (p.isAlive) p.destroyForcibly()
            p.waitFor(2, TimeUnit.SECONDS)
            line = null
            if (current === p) current = null
        }
    }

    override fun stop() {
        val p = current
        current = null
        p?.destroyForcibly()
        line?.let { runCatching { it.stop(); it.flush() } }
    }

    private fun sampleRateOf(config: File): Int = runCatching {
        Json.parseToJsonElement(config.readText()).jsonObject["audio"]?.jsonObject?.get("sample_rate")?.jsonPrimitive?.intOrNull
    }.getOrNull() ?: 22_050
}
