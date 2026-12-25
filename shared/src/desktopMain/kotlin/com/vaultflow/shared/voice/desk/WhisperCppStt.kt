package com.vaultflow.shared.voice.desk

import com.vaultflow.shared.voice.Pcm
import com.vaultflow.shared.voice.SpeechToText
import com.vaultflow.shared.voice.SpeechToTextException
import com.vaultflow.shared.voice.Transcript
import com.vaultflow.shared.voice.VoiceLog
import com.vaultflow.shared.voice.Wav
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Desk STT: runs the pinned `whisper-cli.exe` (whisper.cpp b5907, CPU) as a short-lived child
 * process on a temp WAV. No network, no server socket (`whisper-server` is never used).
 *
 * - Verifies binary + DLLs + models via [VoiceFilesVerifier] before every run (cached hash) and
 *   refuses with `stt_not_ready:<state>` on any mismatch.
 * - Silero VAD inside whisper (`--vad --vad-model`) trims silence; `-l auto` detects en / hi.
 * - Output is read from whisper's **JSON file** (`-ojf` → `<tmp>.json`, UTF-8, includes per-token
 *   probabilities for [Transcript.confidence]), NOT stdout: stdout/stderr carry the transcript, so
 *   both are DISCARDED and nothing user-spoken can reach a log. `-np` suppresses prints anyway.
 * - The temp WAV + JSON live in `<profile>/tmp/voice/` and are deleted in `finally` on success,
 *   failure, timeout and cancellation; [sweep] removes leftovers at start-up (crash safety).
 * - A timeout (or coroutine cancellation) force-kills the process.
 */
class WhisperCppStt(
    private val settings: () -> VoiceSettings,
    private val verifier: VoiceFilesVerifier,
    private val tmpDir: File,
    private val log: VoiceLog = VoiceLog { },
    /** Builds the child process (tests swap the executable for a fake CLI; production = as is). */
    private val processBuilder: (List<String>) -> ProcessBuilder = { cmd -> ProcessBuilder(cmd) },
    private val nowMs: () -> Long = System::currentTimeMillis,
) : SpeechToText {

    fun command(wav: File, outBase: File, audioMs: Long = 30_000L): List<String> {
        val s = settings()
        val ctx = if (s.adaptiveAudioCtx) listOf("-ac", audioContextFor(audioMs).toString()) else emptyList()
        return listOf(
            verifier.cliFile().absolutePath,
            "-m", s.modelPath,
            "-f", wav.absolutePath,
            "-l", s.language.ifBlank { "auto" },
            "-t", s.threads.coerceIn(1, MAX_WHISPER_THREADS).toString(),
            "-ojf",
            "-of", outBase.absolutePath,
            "-np",
            "--vad",
            "--vad-model", s.vadModelPath,
        ) + ctx
    }

    override suspend fun transcribe(pcm16: ShortArray, sampleRate: Int): Transcript = withContext(Dispatchers.IO) {
        val status = verifier.ensure()
        if (!status.ok) throw SpeechToTextException(status.code, status.detail)
        val pcm = Pcm.resample(pcm16, sampleRate, Pcm.STT_SAMPLE_RATE)
        val audioMs = Pcm.durationMs(pcm.size, Pcm.STT_SAMPLE_RATE)
        val runId = UUID.randomUUID().toString().take(8)
        tmpDir.mkdirs()
        val base = File(tmpDir, "$PREFIX$runId")
        val wav = File(tmpDir, "$PREFIX$runId.wav")
        val json = File(tmpDir, "$PREFIX$runId.json")
        val t0 = nowMs()
        var process: Process? = null
        try {
            wav.writeBytes(Wav.encode(pcm, Pcm.STT_SAMPLE_RATE))
            val p = try {
                configure(processBuilder(command(wav, base, audioMs))).start()
            } catch (e: Exception) {
                throw SpeechToTextException("stt_launch_failed", e::class.simpleName ?: "launch")
            }
            process = p
            val deadline = t0 + settings().timeoutSec.coerceIn(1, 600) * 1000L
            while (!p.waitFor(POLL_MS, TimeUnit.MILLISECONDS)) {
                if (!currentCoroutineContext().isActive) break
                if (nowMs() >= deadline) {
                    kill(p)
                    log.log("VF_VOICE stt run=$runId timeout ms=${nowMs() - t0}")
                    throw SpeechToTextException("stt_timeout")
                }
            }
            if (!currentCoroutineContext().isActive) {
                kill(p)
                throw kotlinx.coroutines.CancellationException("stt cancelled")
            }
            val exit = p.exitValue()
            if (exit != 0) {
                log.log("VF_VOICE stt run=$runId exit=$exit ms=${nowMs() - t0}")
                throw SpeechToTextException("stt_failed", "whisper exit $exit")
            }
            if (!json.isFile) throw SpeechToTextException("stt_failed", "no JSON output")
            val parsed = parse(json.readText(Charsets.UTF_8))
            val ms = nowMs() - t0
            log.log("VF_VOICE stt run=$runId ok ms=$ms audio_ms=$audioMs chars=${parsed.text.length} lang=${parsed.language}")
            parsed.copy(audioMs = audioMs, processingMs = ms)
        } finally {
            process?.let { if (it.isAlive) kill(it) }
            deleteQuietly(wav)
            deleteQuietly(json)
        }
    }

    /** whisper prints the transcript on stdout: both streams are always discarded, never logged. */
    fun configure(pb: ProcessBuilder): ProcessBuilder = pb
        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .redirectError(ProcessBuilder.Redirect.DISCARD)
        .redirectInput(ProcessBuilder.Redirect.from(nullDevice()))

    private fun kill(p: Process) {
        p.destroyForcibly()
        p.waitFor(5, TimeUnit.SECONDS)
    }

    companion object {
        /** Wave 2 (heat): whisper-cli CPU threads cap. */
        const val MAX_WHISPER_THREADS = 6
        const val PREFIX = "vf-voice-"

        /**
         * whisper `-ac` (encoder audio context; 1500 frames = 30 s, 20 ms each). Short utterances
         * do not need the full 30 s window: measured on this laptop it cuts a 3.7 s utterance
         * from ~4.5 s to ~2.7 s with an identical transcript. Floor 384 (≈7.7 s), 25 % headroom.
         */
        fun audioContextFor(audioMs: Long): Int {
            val frames = (audioMs / 20.0 * 1.25).toInt()
            val rounded = ((frames + 63) / 64) * 64
            return rounded.coerceIn(384, 1500)
        }
        private const val POLL_MS = 50L
        private val json = Json { ignoreUnknownKeys = true }
        private val markers = Regex("\\[[^\\]]*]|\\([^)]*(?:music|noise|silence|applause)[^)]*\\)", RegexOption.IGNORE_CASE)

        /**
         * Parses whisper.cpp `-oj`/`-ojf` output: `result.language`, `transcription[].text`
         * (joined), and the mean of non-special `tokens[].p` as confidence. Bracketed non-speech
         * markers such as `[BLANK_AUDIO]` are removed.
         */
        fun parse(text: String): Transcript {
            val root = try {
                json.parseToJsonElement(text).jsonObject
            } catch (e: Exception) {
                throw SpeechToTextException("stt_bad_output", e::class.simpleName ?: "json")
            }
            val language = (root["result"] as? JsonObject)?.get("language")?.jsonPrimitive?.contentOrNull.orEmpty()
            val segments = (root["transcription"] as? JsonArray).orEmpty()
            val sb = StringBuilder()
            var pSum = 0.0
            var pN = 0
            for (seg in segments) {
                val o = seg as? JsonObject ?: continue
                o["text"]?.jsonPrimitive?.contentOrNull?.let { sb.append(it) }
                val tokens = (o["tokens"] as? JsonArray)?.map { it.jsonObject }.orEmpty()
                for (t in tokens) {
                    val tt = t["text"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    if (tt.startsWith("[_") || tt.startsWith("<|")) continue
                    val p = t["p"]?.jsonPrimitive?.doubleOrNull ?: continue
                    pSum += p
                    pN++
                }
            }
            val clean = sb.toString().replace(markers, " ").replace(Regex("\\s+"), " ").trim()
            return Transcript(text = clean, language = language, confidence = if (pN > 0) pSum / pN else null)
        }

        /** Start-up sweep: removes temp audio/JSON left behind by a crash. Returns the count. */
        fun sweep(tmpDir: File): Int {
            val leftovers = tmpDir.listFiles()?.filter { it.isFile && it.name.startsWith(PREFIX) }.orEmpty()
            leftovers.forEach { deleteQuietly(it) }
            return leftovers.count { !it.exists() }
        }

        /** Deletes with a short retry (Windows releases a killed process's handles asynchronously). */
        private fun nullDevice(): File = File(if (System.getProperty("os.name").lowercase().contains("win")) "NUL" else "/dev/null")

        fun deleteQuietly(f: File) {
            repeat(40) {
                if (!f.exists() || f.delete()) return
                Thread.sleep(50)
            }
        }

        private fun JsonArray?.orEmpty(): List<kotlinx.serialization.json.JsonElement> = this ?: emptyList()
    }
}
