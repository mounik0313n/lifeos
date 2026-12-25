package com.vaultflow.shared

import com.vaultflow.shared.voice.Pcm
import com.vaultflow.shared.voice.SpeechToTextException
import com.vaultflow.shared.voice.Wav
import com.vaultflow.shared.voice.desk.VoiceFilesState
import com.vaultflow.shared.voice.desk.VoiceFilesVerifier
import com.vaultflow.shared.voice.desk.VoiceManifest
import com.vaultflow.shared.voice.desk.VoiceSettings
import com.vaultflow.shared.voice.desk.WhisperCppStt
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Slice 10: whisper.cpp adapter against a fake CLI process (true boundary) + pinned-file refusal. */
class WhisperCppSttTest {
    private val speech = ShortArray(32_000) { (kotlin.math.sin(it / 5.0) * 8_000).toInt().toShort() } // 2 s

    private fun fixture(
        mode: String = "ok",
        text: String = "remind me tomorrow at 5 p.m. to call the plumber",
        lang: String = "en",
        timeoutSec: Int = 30,
        argsOut: File? = null,
        launches: MutableList<List<String>> = mutableListOf(),
    ): Triple<WhisperCppStt, File, FakeVoiceInstall> {
        val root = createTempDirectory("vf-whisper-").toFile()
        val install = FakeVoiceInstall(root)
        val settings = install.settings(timeoutSec)
        val verifier = VoiceFilesVerifier({ settings }, install.manifest)
        val tmp = File(root, "profile/tmp/voice")
        val env = buildMap {
            put("FAKE_WHISPER_MODE", mode)
            put("FAKE_WHISPER_TEXT", text)
            put("FAKE_WHISPER_LANG", lang)
            argsOut?.let { put("FAKE_WHISPER_ARGS_OUT", it.absolutePath) }
        }
        val pb = FakeVoiceInstall.processBuilder(env)
        val stt = WhisperCppStt({ settings }, verifier, tmp, processBuilder = { cmd -> launches += cmd; pb(cmd) })
        return Triple(stt, tmp, install)
    }

    private fun tmpEmpty(tmp: File) = (tmp.listFiles() ?: emptyArray()).isEmpty()

    @Test
    fun transcribesViaJsonFileAndDeletesTempFiles() = runBlockingTest {
        val root = createTempDirectory("vf-args-").toFile()
        val argsOut = File(root, "args.txt")
        val (stt, tmp, install) = fixture(argsOut = argsOut, text = "kal subah doodh lana")
        val t = stt.transcribe(speech, Pcm.STT_SAMPLE_RATE)
        assertEquals("kal subah doodh lana", t.text) // [BLANK_AUDIO] marker removed
        assertEquals("en", t.language)
        assertEquals(0.7, assertNotNull(t.confidence), 1e-9) // mean of non-special token p
        assertEquals(2_000L, t.audioMs)
        assertTrue(tmpEmpty(tmp), "temp WAV/JSON must be deleted after success")
        val args = argsOut.readLines()
        for (flag in listOf("-ojf", "-np", "--vad", "-l")) assertTrue(flag in args, "missing $flag in $args")
        assertEquals(install.vad.absolutePath, args[args.indexOf("--vad-model") + 1])
        assertEquals(install.model.absolutePath, args[args.indexOf("-m") + 1])
        assertEquals("auto", args[args.indexOf("-l") + 1])
        assertEquals("384", args[args.indexOf("-ac") + 1]) // 2 s utterance → minimum audio context
    }

    @Test
    fun resamplesNon16kInput() = runBlockingTest {
        val (stt, _, _) = fixture()
        val t = stt.transcribe(ShortArray(48_000) { 100 }, 48_000)
        assertEquals(1_000L, t.audioMs)
    }

    @Test
    fun failureAndMissingJsonDeleteTempFilesToo() = runBlockingTest {
        val (failing, tmp, _) = fixture(mode = "fail")
        val e = assertFailsWith<SpeechToTextException> { failing.transcribe(speech, 16_000) }
        assertEquals("stt_failed", e.code)
        assertTrue(tmpEmpty(tmp))
        val (nojson, tmp2, _) = fixture(mode = "nojson")
        assertEquals("stt_failed", assertFailsWith<SpeechToTextException> { nojson.transcribe(speech, 16_000) }.code)
        assertTrue(tmpEmpty(tmp2))
    }

    @Test
    fun timeoutKillsTheProcessAndDeletesTempFiles() = runBlockingTest {
        val (stt, tmp, _) = fixture(mode = "hang", timeoutSec = 2)
        val t0 = System.nanoTime()
        val e = assertFailsWith<SpeechToTextException> { stt.transcribe(speech, 16_000) }
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertEquals("stt_timeout", e.code)
        assertTrue(ms < 20_000, "timeout must kill promptly (took $ms ms)")
        assertTrue(tmpEmpty(tmp), "temp WAV must be deleted after timeout")
    }

    @Test
    fun hashMismatchRefusesWithoutLaunching() = runBlockingTest {
        val launches = mutableListOf<List<String>>()
        val (stt, tmp, install) = fixture(launches = launches)
        val dll = File(install.binDir, "ggml.dll")
        dll.writeBytes(dll.readBytes().also { it[0] = (it[0] + 1).toByte() }) // same size, different bytes
        val e = assertFailsWith<SpeechToTextException> { stt.transcribe(speech, 16_000) }
        assertEquals("stt_not_ready:hash_mismatch", e.code)
        assertTrue(e.message!!.contains("ggml.dll"))
        assertTrue(launches.isEmpty(), "must never launch an unverified binary")
        assertTrue(tmpEmpty(tmp))
    }

    @Test
    fun verifierStates() = runBlockingTest {
        val root = createTempDirectory("vf-verify-").toFile()
        val install = FakeVoiceInstall(root)
        var s = install.settings()
        val v = VoiceFilesVerifier({ s }, install.manifest)
        assertEquals(VoiceFilesState.VERIFIED, v.ensure().state)
        // Cached: same files → no re-hash needed, still verified.
        assertEquals(VoiceFilesState.VERIFIED, v.ensure().state)
        // Foreign ggml backend DLL dropped into the folder → refused.
        File(install.binDir, "ggml-cuda.dll").writeBytes(byteArrayOf(1, 2, 3))
        assertEquals(VoiceFilesState.FOREIGN_DLL, v.ensure().state)
        File(install.binDir, "ggml-cuda.dll").delete()
        assertEquals(VoiceFilesState.VERIFIED, v.ensure().state)
        // Truncated model → size mismatch; missing model → missing.
        install.model.writeBytes(ByteArray(10))
        assertEquals(VoiceFilesState.SIZE_MISMATCH, v.ensure().state)
        s = s.copy(modelPath = File(root, "absent.bin").absolutePath)
        assertEquals(VoiceFilesState.MISSING, v.ensure().state)
        // Unknown model id → refused as unpinned.
        s = install.settings().copy(modelId = "some-other-model")
        assertEquals(VoiceFilesState.UNPINNED, v.recheck().state)
    }

    @Test
    fun bundledManifestPinsEveryWhisperFileAndLeavesPiperUnpinned() {
        val m = VoiceManifest.bundled()
        val bins = VoiceManifest.binaries(m)
        assertTrue(bins.size >= 13, "whisper-cli + 3 core DLLs + 9 CPU variants")
        assertTrue(bins.all { it.isPinned && it.size > 0 })
        for (id in VoiceManifest.REQUIRED_BINARIES) assertNotNull(m.entry(id))
        assertTrue(m.entry(VoiceManifest.MODEL_SMALL_Q5_1)!!.isPinned)
        assertTrue(m.entry(VoiceManifest.MODEL_SILERO_VAD)!!.isPinned)
        assertTrue(!m.entry(VoiceManifest.PIPER_EXE)!!.isPinned && !m.entry(VoiceManifest.PIPER_VOICE)!!.isPinned)
        assertEquals("5d6dfed3346283b7deda6059540903c9fcffb438bdb9691dbbef8703215e74ab", m.entry(VoiceManifest.CLI)!!.sha256)
    }

    @Test
    fun childStdoutAndStderrAreDiscarded() {
        val root = createTempDirectory("vf-pb-").toFile()
        val install = FakeVoiceInstall(root)
        val stt = WhisperCppStt({ install.settings() }, VoiceFilesVerifier({ install.settings() }, install.manifest), root)
        val pb = stt.configure(ProcessBuilder("x"))
        assertEquals(ProcessBuilder.Redirect.DISCARD, pb.redirectOutput())
        assertEquals(ProcessBuilder.Redirect.DISCARD, pb.redirectError())
    }

    @Test
    fun parserHandlesEmptyDevanagariAndGarbage() {
        val empty = WhisperCppStt.parse("""{"result":{"language":"en"},"transcription":[]}""")
        assertEquals("", empty.text)
        val hi = WhisperCppStt.parse("""{"result":{"language":"hi"},"transcription":[{"text":" कल सुबह दूध लाना","tokens":[]}]}""")
        assertEquals("कल सुबह दूध लाना", hi.text)
        assertEquals("hi", hi.language)
        assertEquals(null, hi.confidence)
        assertEquals("stt_bad_output", assertFailsWith<SpeechToTextException> { WhisperCppStt.parse("not json") }.code)
    }

    @Test
    fun sweepRemovesLeftoversOnly() {
        val dir = createTempDirectory("vf-sweep-").toFile()
        File(dir, "vf-voice-abc.wav").writeBytes(Wav.encode(ShortArray(10), 16_000))
        File(dir, "vf-voice-abc.json").writeText("{}")
        File(dir, "keep.txt").writeText("x")
        assertEquals(2, WhisperCppStt.sweep(dir))
        assertEquals(listOf("keep.txt"), dir.listFiles()!!.map { it.name })
    }

    @Test
    fun audioContextScalesWithUtteranceLength() {
        assertEquals(384, WhisperCppStt.audioContextFor(1_000))
        assertEquals(1500, WhisperCppStt.audioContextFor(30_000))
        assertEquals(640, WhisperCppStt.audioContextFor(10_000))
    }

    /** Real binary + real models (owner's machine only): `VF_REAL_WHISPER=1`. */
    @Test
    fun realWhisperGated() = runBlockingTest {
        if (System.getenv("VF_REAL_WHISPER") != "1") return@runBlockingTest
        val settings = VoiceSettings()
        val verifier = VoiceFilesVerifier({ settings })
        assertEquals(VoiceFilesState.VERIFIED, verifier.ensure().state, verifier.status.detail)
        val tmp = createTempDirectory("vf-real-whisper-").toFile()
        val t = WhisperCppStt({ settings }, verifier, tmp).transcribe(ShortArray(16_000), 16_000) // 1 s silence
        assertTrue(t.text.isBlank(), "silence must transcribe to nothing (VAD)")
        assertTrue(tmpEmpty(tmp))
    }
}
