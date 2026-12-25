package com.vaultflow.shared

import com.vaultflow.shared.brain.desk.ModelManifest
import com.vaultflow.shared.brain.desk.ModelManifestEntry
import com.vaultflow.shared.voice.desk.VoiceManifest
import com.vaultflow.shared.voice.desk.VoiceSettings
import java.io.File
import java.security.MessageDigest

/**
 * Stand-in for `whisper-cli.exe` (the process boundary), run as a separate JVM by tests:
 * parses the same flags, checks the WAV really is a RIFF/WAVE file, prints the transcript on
 * STDOUT (as the real binary does — the app must discard it) and writes whisper's `-ojf` JSON to
 * `<-of>.json`. Env: `FAKE_WHISPER_MODE` = ok | fail | hang | nojson, `FAKE_WHISPER_TEXT`,
 * `FAKE_WHISPER_LANG`, `FAKE_WHISPER_ARGS_OUT` (file to record argv for assertions).
 */
object FakeWhisperCli {
    @JvmStatic
    fun main(args: Array<String>) {
        val env = System.getenv()
        env["FAKE_WHISPER_ARGS_OUT"]?.let { File(it).writeText(args.joinToString("\n"), Charsets.UTF_8) }
        fun arg(flag: String): String? = args.indexOf(flag).takeIf { it >= 0 && it + 1 < args.size }?.let { args[it + 1] }
        val wav = File(arg("-f") ?: error("no -f"))
        val header = wav.inputStream().use { it.readNBytes(12) }
        if (header.size < 12 || String(header, 0, 4, Charsets.US_ASCII) != "RIFF") {
            System.err.println("not a wav")
            kotlin.system.exitProcess(2)
        }
        val text = env["FAKE_WHISPER_TEXT_FILE"]?.let { File(it).readText(Charsets.UTF_8) } ?: env["FAKE_WHISPER_TEXT"] ?: "hello"
        println("[00:00:00.000 --> 00:00:02.000]  $text") // the real CLI prints the transcript too
        when (env["FAKE_WHISPER_MODE"] ?: "ok") {
            "fail" -> kotlin.system.exitProcess(3)
            "hang" -> {
                Thread.sleep(120_000)
                kotlin.system.exitProcess(0)
            }
            "nojson" -> kotlin.system.exitProcess(0)
        }
        val lang = env["FAKE_WHISPER_LANG"] ?: "en"
        val escaped = text.replace("\\", "\\\\").replace("\"", "\\\"")
        val json = """
            {"systeminfo":"fake","params":{"language":"auto"},"result":{"language":"$lang"},
             "transcription":[{"offsets":{"from":0,"to":2000},"text":" $escaped",
               "tokens":[{"text":"[_BEG_]","p":0.99},{"text":" a","p":0.8},{"text":" b","p":0.6},{"text":"[_TT_100]","p":0.1}]},
              {"offsets":{"from":2000,"to":2500},"text":" [BLANK_AUDIO]","tokens":[]}]}
        """.trimIndent()
        File((arg("-of") ?: error("no -of")) + ".json").writeText(json, Charsets.UTF_8)
    }
}

/** Builds a fake whisper install (dummy exe/DLL/model bytes) plus a manifest pinning their real SHA-256. */
class FakeVoiceInstall(val root: File) {
    val binDir = File(root, "whisper").apply { mkdirs() }
    val model = File(root, "ggml-test.bin")
    val vad = File(root, "ggml-vad-test.bin")
    private val binFiles = listOf("whisper-cli.exe", "whisper.dll", "ggml.dll", "ggml-base.dll", "ggml-cpu-x64.dll")

    init {
        binFiles.forEachIndexed { i, n -> File(binDir, n).writeBytes(ByteArray(1_000 + i) { (it * (i + 3)).toByte() }) }
        model.writeBytes(ByteArray(64 * 1024) { (it % 97).toByte() })
        vad.writeBytes(ByteArray(4 * 1024) { (it % 13).toByte() })
    }

    val manifest: ModelManifest = ModelManifest(
        listOf(
            entry(VoiceManifest.MODEL_SMALL_Q5_1, model),
            entry(VoiceManifest.MODEL_SILERO_VAD, vad),
        ) + binFiles.map { n -> entry("${VoiceManifest.BIN_PREFIX}$n", File(binDir, n)) } + listOf(
            ModelManifestEntry(VoiceManifest.PIPER_EXE, "piper.exe", 0, "UNPINNED", "unpinned"),
            ModelManifestEntry(VoiceManifest.PIPER_VOICE, "voice.onnx", 0, "UNPINNED", "unpinned"),
        ),
    )

    fun settings(timeoutSec: Int = 30) = VoiceSettings(
        whisperDir = binDir.absolutePath,
        modelPath = model.absolutePath,
        vadModelPath = vad.absolutePath,
        timeoutSec = timeoutSec,
    )

    private fun entry(id: String, f: File) = ModelManifestEntry(id, f.name, f.length(), sha256(f.readBytes()), "test")

    companion object {
        fun sha256(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

        /**
         * Process builder that runs [FakeWhisperCli] in a child JVM instead of the (verified) exe.
         * The classpath is just the test classes + Kotlin stdlib (keeps the command line short).
         */
        fun processBuilder(env: Map<String, String>): (List<String>) -> ProcessBuilder = { cmd ->
            val java = File(System.getProperty("java.home"), "bin/java").absolutePath
            val cp = listOf(FakeWhisperCli::class.java, Unit::class.java)
                .map { File(it.protectionDomain.codeSource.location.toURI()).absolutePath }
                .distinct().joinToString(File.pathSeparator)
            val pb = ProcessBuilder(listOf(java, "-cp", cp, FakeWhisperCli::class.java.name) + cmd.drop(1))
            pb.environment().putAll(env)
            pb
        }
    }
}
