package com.vaultflow.shared

import com.vaultflow.shared.brain.BrainWiring
import com.vaultflow.shared.brain.FakePlanner
import com.vaultflow.shared.brain.FakeReader
import com.vaultflow.shared.brain.Plan
import com.vaultflow.shared.events.CaptureReceivedPayload
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.voice.AudioSource
import com.vaultflow.shared.voice.TextToSpeech
import com.vaultflow.shared.voice.VoiceConfig
import com.vaultflow.shared.voice.VoiceLog
import com.vaultflow.shared.voice.VoiceMode
import com.vaultflow.shared.voice.VoiceRoute
import com.vaultflow.shared.voice.VoiceRuntimeFlows
import com.vaultflow.shared.voice.VoiceSession
import com.vaultflow.shared.voice.VoiceState
import com.vaultflow.shared.voice.desk.VoiceFilesVerifier
import com.vaultflow.shared.voice.desk.WhisperCppStt
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.LocalDateTime

/**
 * Slice 10 end to end on Desk, faking ONLY the true boundaries: microphone (canned PCM), the
 * whisper-cli PROCESS (FakeWhisperCli child JVM behind the real WhisperCppStt + real pinned-file
 * verification), TTS (records what would be spoken), the LLM planner, and the clock.
 * (a) PCM → WhisperCppStt → VoiceRouter → VoiceSession → CaptureHandler → EventStore → Projector →
 *     items/reminders → runtime.uiState (Now/Inbox) + spoken structured confirmation.
 * (b) PCM → … → runAgentRequest (FakePlanner) → companion reply → spoken.
 * Plus: temp WAV gone, and a planted unique word never reaches System.out / System.err / voice logs.
 */
class VoiceE2ETest {
    private val t0 = IstTime.toEpochMs(LocalDateTime(2026, 1, 5, 10, 0))
    private val planted = "zorblaxquint"

    private class RecordingTts : TextToSpeech {
        val spoken = mutableListOf<String>()
        override suspend fun speak(text: String, rate: Int) {
            spoken += text
        }
        override fun stop() = Unit
    }

    @Test
    fun voiceCaptureAndVoiceAskThroughTheRealPaths() = runBlockingTest {
        val root = createTempDirectory("vf-voice-e2e-").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val out = ByteArrayOutputStream()
        val oldOut = System.out
        val oldErr = System.err
        val voiceLogs = mutableListOf<String>()
        System.setOut(PrintStream(out, true, "UTF-8"))
        System.setErr(PrintStream(out, true, "UTF-8"))
        try {
            val install = FakeVoiceInstall(root)
            val settings = install.settings()
            val textFile = File(root, "next-transcript.txt")
            val stt = WhisperCppStt(
                settings = { settings },
                verifier = VoiceFilesVerifier({ settings }, install.manifest),
                tmpDir = File(root, "profile/tmp/voice"),
                log = VoiceLog { voiceLogs += it; println(it) },
                processBuilder = FakeVoiceInstall.processBuilder(mapOf("FAKE_WHISPER_TEXT_FILE" to textFile.absolutePath)),
            )
            val planner = FakePlanner({ _, _ -> Plan(steps = emptyList(), reply = "You have one task today: call the plumber.") })
            val db = createTestDatabase()
            val runtime = VaultFlowRuntime(
                nodeId = "desk_voice_e2e",
                ioDispatcher = Dispatchers.IO,
                clockNowMs = { t0 },
                openDatabase = { db },
                appLabel = "DESK",
                deviceAffinity = "desk",
                brain = BrainWiring(planner, FakeReader { _, _ -> emptyMap() }),
            )
            runtime.start()
            runtime.awaitReady()
            val mic = object : AudioSource {
                override suspend fun record(sampleRate: Int, maxMs: Long, stop: CompletableDeferred<Unit>): ShortArray =
                    ShortArray(sampleRate * 2) { (kotlin.math.sin(it / 7.0) * 9_000).toInt().toShort() } // 2 s canned "speech"
            }
            val tts = RecordingTts()
            val session = VoiceSession(
                audio = mic,
                stt = stt,
                tts = tts,
                capture = { VoiceRuntimeFlows.capture(runtime, it) },
                ask = { VoiceRuntimeFlows.ask(runtime, it) },
                scope = scope,
                clockNowMs = { t0 },
                config = { VoiceConfig(confirmMs = 100) },
                log = VoiceLog { voiceLogs += it; println(it) },
            )

            // (a) Capture.
            textFile.writeText("Remind me tomorrow at 5 p.m. to call the plumber $planted.", Charsets.UTF_8)
            session.start(VoiceMode.PUSH_TO_TALK)
            val done = assertIs<VoiceState.Done>(withTimeout(60_000) { session.state.first { it is VoiceState.Done || it is VoiceState.Failed } })
            assertEquals(VoiceRoute.CAPTURE, done.route)
            val q = db.vaultFlowQueries
            val item = q.selectActiveItems().executeAsList().single()
            assertEquals("reminder", item.kind)
            assertTrue(item.title.contains("call the plumber"), item.title)
            val due = IstTime.toEpochMs(LocalDateTime(2026, 1, 6, 17, 0))
            assertEquals(due, item.due_at)
            val reminder = q.selectAllReminders().executeAsList().single { it.item_id == item.id }
            assertEquals("desk", reminder.device_affinity)
            assertEquals(due, reminder.fire_at)
            // Event log: capture.received with source "voice" and USER provenance.
            val capture = q.selectAllEventsOrderedByHlc().executeAsList().single { it.type == CaptureReceivedPayload.TYPE_NAME }
            val payload = capture.payload.decodeToString()
            assertTrue(payload.contains("\"source\":\"voice\""), payload)
            assertEquals("user", capture.actor)
            // Now/Inbox ui state shows it.
            assertTrue(runtime.uiState.value.inboxItems.any { it.id == item.id && it.hasReminder })
            // The structured confirmation was spoken (kind + title + due + reminder; not a transcript echo).
            assertEquals(1, tts.spoken.size)
            assertTrue(tts.spoken[0].startsWith("Saved reminder: "), tts.spoken[0])
            assertTrue(tts.spoken[0].endsWith("due tomorrow 5 pm, reminder set."), tts.spoken[0])

            // (b) Ask.
            textFile.writeText("What is on my list today $planted?", Charsets.UTF_8)
            session.start(VoiceMode.TOGGLE)
            withTimeout(60_000) { session.state.first { it is VoiceState.Running || it is VoiceState.Failed } }
            val asked = assertIs<VoiceState.Done>(withTimeout(60_000) { session.state.first { it is VoiceState.Done || it is VoiceState.Failed } })
            assertEquals(VoiceRoute.ASK, asked.route)
            assertEquals("You have one task today: call the plumber.", asked.message)
            assertEquals(listOf("Saved", "You have one task today: call the plumber."), tts.spoken.map { if (it.startsWith("Saved")) "Saved" else it })
            assertEquals("completed", runtime.uiState.value.ask.last?.outcome)
            // Still exactly one item: the ask did not capture anything.
            assertEquals(1, q.selectActiveItems().executeAsList().size)

            // No temp audio left behind.
            assertTrue((File(root, "profile/tmp/voice").listFiles() ?: emptyArray()).isEmpty())
        } finally {
            System.setOut(oldOut)
            System.setErr(oldErr)
            scope.cancel()
        }
        val printed = out.toString("UTF-8")
        assertTrue(printed.contains("VF_VOICE"), "voice logs should have been printed (sanity)")
        assertFalse(printed.contains(planted), "transcript text leaked to System.out/err")
        assertFalse(voiceLogs.any { it.contains(planted) || it.contains("plumber") }, "transcript text leaked into voice logs")
        root.deleteRecursively()
    }
}
