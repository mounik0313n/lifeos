package com.vaultflow.desk

import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.voice.AudioSource
import com.vaultflow.shared.voice.Pcm
import com.vaultflow.shared.voice.VoiceConfig
import com.vaultflow.shared.voice.VoiceLog
import com.vaultflow.shared.voice.VoiceMode
import com.vaultflow.shared.voice.VoiceRoute
import com.vaultflow.shared.voice.VoiceRouter
import com.vaultflow.shared.voice.VoiceRuntimeFlows
import com.vaultflow.shared.voice.VoiceSession
import com.vaultflow.shared.voice.VoiceState
import com.vaultflow.shared.voice.Wav
import com.vaultflow.shared.voice.desk.VoiceFilesVerifier
import com.vaultflow.shared.voice.desk.VoiceSettingsStore
import com.vaultflow.shared.voice.desk.WhisperCppStt
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/** Synthetic routing set (no personal data). */
private val ROUTE_CASES = listOf(
    "remind me tomorrow at 5 pm to call the plumber" to VoiceRoute.CAPTURE,
    "buy milk and bread" to VoiceRoute.CAPTURE,
    "note: idea for a weekend trek" to VoiceRoute.CAPTURE,
    "what is on my list today" to VoiceRoute.ASK,
    "should I move the dentist to friday?" to VoiceRoute.ASK,
    "kal ka plan kya hai" to VoiceRoute.ASK,
    "kal subah doodh lana" to VoiceRoute.CAPTURE,
    "क्या आज कोई मीटिंग है" to VoiceRoute.ASK,
)

/** Synthetic phrases spoken by SAPI into a WAV and fed back through whisper (id → text). */
private val STT_PHRASES = listOf(
    "en" to "Remind me tomorrow at five pm to call the plumber.",
    "hinglish" to "Remind me kal shaam chhe baje mummy ko call karna.",
)

/**
 * `--selftest --phase voice --profile <temp dir>` (Slice 10). Always: routing set + REAL SAPI TTS
 * (speaks one short synthetic phrase) + pinned-file verification. With verified whisper files:
 * SAPI → 16 kHz WAV → real whisper-cli (cold, then warm) with latency / real-time factor / word
 * match for English and one Hinglish phrase, then a REAL end-to-end voice capture and ask through
 * [VoiceSession] → runtime → EventStore → read model, with the reply spoken by SAPI. Without the
 * files STT is reported DEVICE-PENDING (never PASS). Only metrics are printed, never transcripts.
 */
fun runVoiceSelfTest(profileDir: File, db: VaultFlowDatabase, nodeId: String): Int = runBlocking {
    var ok = true

    // 1) Routing (deterministic).
    val routed = ROUTE_CASES.count { (t, want) -> VoiceRouter.route(t).route == want }
    println("VOICE_ROUTER cases=${ROUTE_CASES.size} correct=$routed")
    ok = ok && routed == ROUTE_CASES.size

    // 2) Real SAPI TTS.
    val sapi = SapiTts()
    try {
        val voices = runCatching { sapi.voices() }.getOrElse { emptyList() }
        val t0 = System.nanoTime()
        val spoke = runCatching { sapi.speak("VaultFlow voice self test.", 0) }
        val ttsMs = (System.nanoTime() - t0) / 1_000_000
        val ttsOk = spoke.isSuccess && ttsMs > 200
        println("VOICE_TTS_SAPI=${if (ttsOk) "PASS" else "FAIL"} voices=${voices.size} speak_ms=$ttsMs err=${spoke.exceptionOrNull()?.let { it::class.simpleName } ?: "-"}")
        ok = ok && ttsOk

        // 3) Pinned files.
        val settings = VoiceSettingsStore.loadOrCreate(profileDir)
        val verifier = VoiceFilesVerifier({ settings })
        val files = verifier.ensure()
        println("VOICE_FILES state=${files.state} files=${files.files} hash_ms=${files.hashMs} detail=${files.detail}")
        if (!files.ok) {
            println("VOICE_STT=DEVICE-PENDING reason=${files.state}")
            println("DESK_SELFTEST_VOICE=${if (ok) "PASS" else "FAIL"} stt=DEVICE-PENDING")
            return@runBlocking if (ok) 0 else 1
        }

        // 4) SAPI → WAV → whisper (cold, warm).
        val tmp = File(profileDir, "tmp/voice")
        val stt = WhisperCppStt({ settings }, verifier, tmp, VoiceLog { })
        val synth = File(profileDir, "selftest-synth").apply { mkdirs() }
        val pcmById = mutableMapOf<String, ShortArray>()
        for ((id, text) in STT_PHRASES) {
            val wav = File(synth, "$id.wav")
            sapi.synthesizeToWav(text, wav)
            val audio = Wav.decode(wav.readBytes())
            wav.delete()
            val pcm = Pcm.resample(audio.samples, audio.sampleRate, Pcm.STT_SAMPLE_RATE)
            pcmById[id] = pcm
            for (pass in listOf("cold", "warm")) {
                val r = runCatching { stt.transcribe(pcm, Pcm.STT_SAMPLE_RATE) }
                val tr = r.getOrNull()
                if (tr == null) {
                    println("VOICE_STT id=$id pass=$pass FAIL err=${r.exceptionOrNull()?.message}")
                    ok = false
                    continue
                }
                val rtf = if (tr.audioMs > 0) tr.processingMs.toDouble() / tr.audioMs else 0.0
                val match = wordMatch(text, tr.text)
                println(
                    "VOICE_STT id=$id pass=$pass ms=${tr.processingMs} audio_ms=${tr.audioMs} rtf=${"%.2f".format(rtf)} " +
                        "lang=${tr.language} conf=${tr.confidence?.let { "%.2f".format(it) } ?: "-"} word_match=${"%.2f".format(match)} " +
                        "chars=${tr.text.length} route=${VoiceRouter.route(tr.text).route}",
                )
                if (id == "en" && match < 0.7) ok = false
            }
        }
        synth.deleteRecursively()

        // 5) Real end-to-end: fake mic (SAPI audio) → real whisper → router → runtime → read model → SAPI reply.
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val runtime = VaultFlowRuntime(
                nodeId = nodeId,
                ioDispatcher = Dispatchers.IO,
                clockNowMs = { System.currentTimeMillis() },
                openDatabase = { db },
                appLabel = "DESK",
                deviceAffinity = DESK_AFFINITY,
            )
            runtime.start()
            runtime.awaitReady()
            var nextPcm: ShortArray = pcmById.getValue("en")
            val mic = object : AudioSource {
                override suspend fun record(sampleRate: Int, maxMs: Long, stop: CompletableDeferred<Unit>): ShortArray = nextPcm
            }
            val session = VoiceSession(
                audio = mic,
                stt = stt,
                tts = sapi,
                capture = { VoiceRuntimeFlows.capture(runtime, it) },
                ask = { VoiceRuntimeFlows.ask(runtime, it) },
                scope = scope,
                clockNowMs = { System.currentTimeMillis() },
                config = { VoiceConfig(confirmMs = 300) },
            )
            session.start(VoiceMode.TOGGLE)
            val done = withTimeoutOrNull(120_000) { session.state.first { it is VoiceState.Done || it is VoiceState.Failed } }
            val run = session.lastRun.value
            val items = runtime.uiState.value.inboxItems
            val captured = items.any { it.title.contains("plumber", ignoreCase = true) }
            val reminders = db.vaultFlowQueries.selectAllReminders().executeAsList().count { it.cancelled == 0L && it.device_affinity == DESK_AFFINITY }
            val capOk = done is VoiceState.Done && run?.route == VoiceRoute.CAPTURE && captured
            println(
                "VOICE_E2E_CAPTURE=${if (capOk) "PASS" else "FAIL"} state=${done?.let { it::class.simpleName }} route=${run?.route} " +
                    "stt_ms=${run?.sttMs} commit_ms=${run?.commitMs} tts_ms=${run?.ttsMs} item_in_now=$captured desk_reminders=$reminders",
            )
            ok = ok && capOk

            // Ask path (no brain wired in this selftest → honest "Local model not running" reply, spoken).
            val askWav = File(profileDir, "ask.wav")
            sapi.synthesizeToWav("What is on my list today?", askWav)
            nextPcm = Wav.decode(askWav.readBytes()).let { Pcm.resample(it.samples, it.sampleRate, Pcm.STT_SAMPLE_RATE) }
            askWav.delete()
            session.start(VoiceMode.TOGGLE)
            val askDone = withTimeoutOrNull(120_000) {
                session.state.first { it is VoiceState.Running || it is VoiceState.Failed }
                session.state.first { it is VoiceState.Done || it is VoiceState.Failed }
            }
            val askRun = session.lastRun.value
            val askOk = askDone is VoiceState.Done && askRun?.route == VoiceRoute.ASK
            println("VOICE_E2E_ASK=${if (askOk) "PASS" else "FAIL"} route=${askRun?.route} reply_chars=${(askDone as? VoiceState.Done)?.message?.length} tts_ms=${askRun?.ttsMs} brain=not_wired_in_selftest")
            ok = ok && askOk
        } finally {
            scope.cancel()
        }
        val leftovers = File(profileDir, "tmp/voice").listFiles()?.size ?: 0
        println("VOICE_TMP leftovers=$leftovers")
        ok = ok && leftovers == 0
        println("DESK_SELFTEST_VOICE=${if (ok) "PASS" else "FAIL"} stt=REAL")
        if (ok) 0 else 1
    } finally {
        sapi.close()
    }
}

/** Fraction of expected words found in order (LCS / expected), after light normalization. */
internal fun wordMatch(expected: String, heard: String): Double {
    val a = words(expected)
    val b = words(heard)
    if (a.isEmpty()) return 0.0
    val dp = Array(a.size + 1) { IntArray(b.size + 1) }
    for (i in 1..a.size) for (j in 1..b.size) {
        dp[i][j] = if (a[i - 1] == b[j - 1]) dp[i - 1][j - 1] + 1 else maxOf(dp[i - 1][j], dp[i][j - 1])
    }
    return dp[a.size][b.size].toDouble() / a.size
}

private val NUMBERS = mapOf(
    "one" to "1", "two" to "2", "three" to "3", "four" to "4", "five" to "5", "six" to "6",
    "seven" to "7", "eight" to "8", "nine" to "9", "ten" to "10", "eleven" to "11", "twelve" to "12",
)

private fun words(s: String): List<String> =
    s.lowercase().replace("p.m.", "pm").replace("a.m.", "am")
        .split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        .map { NUMBERS[it] ?: it }
