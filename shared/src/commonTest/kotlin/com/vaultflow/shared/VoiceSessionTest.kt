package com.vaultflow.shared

import com.vaultflow.shared.brain.AgentRunResult
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.voice.AudioSource
import com.vaultflow.shared.voice.SpeechToText
import com.vaultflow.shared.voice.SpeechToTextException
import com.vaultflow.shared.voice.TextToSpeech
import com.vaultflow.shared.voice.Transcript
import com.vaultflow.shared.voice.VoiceCaptureOutcome
import com.vaultflow.shared.voice.VoiceConfig
import com.vaultflow.shared.voice.VoiceLog
import com.vaultflow.shared.voice.VoiceMode
import com.vaultflow.shared.voice.VoiceRoute
import com.vaultflow.shared.voice.VoiceSession
import com.vaultflow.shared.voice.VoiceState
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout

/** Slice 10 VoiceSession state machine with fakes at the true boundaries (mic, STT, TTS). */
class VoiceSessionTest {
    private val oneSecond = ShortArray(16_000) { 500 }

    /** Mic fake: returns [pcm] when stopped (or immediately when [waitForStop] is false). */
    private class FakeMic(var pcm: ShortArray, val waitForStop: Boolean = false) : AudioSource {
        var recordings = 0
        override suspend fun record(sampleRate: Int, maxMs: Long, stop: CompletableDeferred<Unit>): ShortArray {
            recordings++
            if (waitForStop) stop.await()
            return pcm
        }
    }

    private class FakeStt(var text: String = "buy milk", var fail: String? = null) : SpeechToText {
        var calls = 0
        override suspend fun transcribe(pcm16: ShortArray, sampleRate: Int): Transcript {
            calls++
            fail?.let { throw SpeechToTextException(it) }
            return Transcript(text, "en", 0.9)
        }
    }

    private class FakeTts(val speakMs: Long = 0) : TextToSpeech {
        val spoken = mutableListOf<String>()
        var stops = 0
        private var stopSignal = CompletableDeferred<Unit>()
        override suspend fun speak(text: String, rate: Int) {
            spoken += text
            stopSignal = CompletableDeferred()
            if (speakMs > 0) kotlinx.coroutines.withTimeoutOrNull(speakMs) { stopSignal.await() }
        }
        override fun stop() {
            stops++
            stopSignal.complete(Unit)
        }
    }

    private class Sinks {
        val captured = mutableListOf<String>()
        val asked = mutableListOf<String>()
        suspend fun capture(t: String): VoiceCaptureOutcome {
            captured += t
            return VoiceCaptureOutcome("item-${captured.size}", "task", t, null, false, null)
        }
        suspend fun ask(t: String): AgentRunResult {
            asked += t
            return AgentRunResult(Id("run"), "completed", emptyList(), emptyList(), emptyList(), 0, reply = "Here is your day.")
        }
    }

    private fun session(
        scope: CoroutineScope,
        mic: AudioSource,
        stt: SpeechToText,
        tts: TextToSpeech?,
        sinks: Sinks,
        cfg: VoiceConfig = VoiceConfig(confirmMs = 50),
        logs: MutableList<String> = mutableListOf(),
        preflight: suspend () -> String? = { null },
        isLocked: () -> Boolean = { false },
    ) = VoiceSession(
        audio = mic, stt = stt, tts = tts,
        capture = { sinks.capture(it) }, ask = { sinks.ask(it) },
        scope = scope, clockNowMs = { 1_767_587_400_000L }, config = { cfg },
        log = VoiceLog { logs += it }, preflight = preflight, isLocked = isLocked,
    )

    @Test
    fun lockedAppNeverRecordsTranscribesOrCommits() = withScope { scope ->
        val sinks = Sinks()
        val mic = FakeMic(oneSecond)
        val stt = FakeStt()
        val tts = FakeTts()
        val s = session(scope, mic, stt, tts, sinks, isLocked = { true })
        s.start(VoiceMode.PUSH_TO_TALK)
        val f = assertIs<VoiceState.Failed>(s.awaitState { it is VoiceState.Failed || it is VoiceState.Done })
        assertEquals(VoiceSession.LOCKED, f.code)
        assertTrue(f.message.contains("locked"))
        s.toggle()
        s.say("test")
        delay(200)
        assertEquals(0, mic.recordings, "microphone never opened while locked")
        assertEquals(0, stt.calls)
        assertTrue(sinks.captured.isEmpty() && sinks.asked.isEmpty() && tts.spoken.isEmpty())
    }

    @Test
    fun lockEngagingMidRecordingDropsTheRunAndSavesNothing() = withScope { scope ->
        var locked = false
        val sinks = Sinks()
        val mic = FakeMic(oneSecond, waitForStop = true)
        val stt = FakeStt()
        val s = session(scope, mic, stt, FakeTts(), sinks, cfg = VoiceConfig(confirmMs = 5_000), isLocked = { locked })
        s.start(VoiceMode.TOGGLE)
        s.awaitState { it is VoiceState.Recording }
        locked = true
        s.onLocked()
        val end = s.awaitState { it is VoiceState.Done || it is VoiceState.Idle || it is VoiceState.Failed }
        assertTrue(end !is VoiceState.Done || end.route == null, "nothing committed: $end")
        delay(200)
        assertEquals(0, stt.calls)
        assertTrue(sinks.captured.isEmpty() && sinks.asked.isEmpty())
        // While still locked a new start is refused.
        s.start(VoiceMode.TOGGLE)
        assertEquals(VoiceSession.LOCKED, assertIs<VoiceState.Failed>(s.awaitState { it is VoiceState.Failed }).code)
        assertEquals(1, mic.recordings)
    }

    @Test
    fun lockDuringConfirmationRefusesTheCommit() = withScope { scope ->
        var locked = false
        val sinks = Sinks()
        val s = session(scope, FakeMic(oneSecond), FakeStt("buy milk"), FakeTts(), sinks, cfg = VoiceConfig(confirmMs = 5_000), isLocked = { locked })
        s.start(VoiceMode.TOGGLE)
        s.awaitState { it is VoiceState.Confirming }
        locked = true
        s.confirmNow() // lock check right before the commit
        assertEquals(VoiceSession.LOCKED, assertIs<VoiceState.Failed>(s.awaitState { it is VoiceState.Failed || it is VoiceState.Done }).code)
        assertTrue(sinks.captured.isEmpty())
    }

    private suspend fun VoiceSession.awaitState(pred: (VoiceState) -> Boolean): VoiceState =
        withTimeout(10_000) { state.first(pred) }

    private fun withScope(block: suspend (CoroutineScope) -> Unit) = runBlockingTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            block(scope)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun captureRouteCommitsAndSpeaksConfirmation() = withScope { scope ->
        val sinks = Sinks()
        val tts = FakeTts()
        val logs = mutableListOf<String>()
        val s = session(scope, FakeMic(oneSecond), FakeStt("buy zanzibar-milk tomorrow"), tts, sinks, logs = logs)
        s.start(VoiceMode.TOGGLE)
        val done = assertIs<VoiceState.Done>(s.awaitState { it is VoiceState.Done || it is VoiceState.Failed })
        assertEquals(VoiceRoute.CAPTURE, done.route)
        assertEquals(listOf("buy zanzibar-milk tomorrow"), sinks.captured)
        assertTrue(sinks.asked.isEmpty())
        assertEquals(listOf(done.message), tts.spoken)
        assertTrue(done.message.startsWith("Saved task"))
        // Logs are content-free.
        assertFalse(logs.any { it.contains("zanzibar") }, "transcript leaked into logs: $logs")
        assertTrue(logs.any { it.contains("stt ms=") && it.contains("chars=") })
    }

    @Test
    fun askRouteGoesToTheBrainAndSpeaksTheReply() = withScope { scope ->
        val sinks = Sinks()
        val tts = FakeTts()
        val s = session(scope, FakeMic(oneSecond), FakeStt("what is on my list today?"), tts, sinks)
        s.start(VoiceMode.PUSH_TO_TALK)
        val done = assertIs<VoiceState.Done>(s.awaitState { it is VoiceState.Done })
        assertEquals(VoiceRoute.ASK, done.route)
        assertEquals(listOf("what is on my list today?"), sinks.asked)
        assertEquals(listOf("Here is your day."), tts.spoken)
    }

    @Test
    fun switchDuringConfirmationFlipsTheRoute() = withScope { scope ->
        val sinks = Sinks()
        val s = session(scope, FakeMic(oneSecond), FakeStt("plan my week"), FakeTts(), sinks, cfg = VoiceConfig(confirmMs = 5_000))
        s.start(VoiceMode.TOGGLE)
        val c = assertIs<VoiceState.Confirming>(s.awaitState { it is VoiceState.Confirming })
        assertEquals(VoiceRoute.ASK, c.route)
        s.switchRoute()
        s.awaitState { it is VoiceState.Confirming && it.route == VoiceRoute.CAPTURE }
        s.confirmNow()
        s.awaitState { it is VoiceState.Done }
        assertEquals(listOf("plan my week"), sinks.captured)
        assertTrue(sinks.asked.isEmpty())
        assertEquals(true, s.lastRun.value?.switched)
    }

    @Test
    fun cancelBeforeCommitSavesNothing() = withScope { scope ->
        val sinks = Sinks()
        val mic = FakeMic(oneSecond, waitForStop = true)
        val s = session(scope, mic, FakeStt(), FakeTts(), sinks, cfg = VoiceConfig(confirmMs = 5_000))
        // Cancel while recording.
        s.start(VoiceMode.TOGGLE)
        s.awaitState { it is VoiceState.Recording }
        s.cancel()
        val d = assertIs<VoiceState.Done>(s.awaitState { it is VoiceState.Done })
        assertTrue(d.message.contains("Nothing was saved"))
        // Cancel while confirming.
        s.start(VoiceMode.TOGGLE)
        s.awaitState { it is VoiceState.Recording }
        s.toggle() // second toggle = stop
        s.awaitState { it is VoiceState.Confirming }
        s.cancel()
        s.awaitState { it is VoiceState.Done && it.route == null }
        delay(200)
        assertTrue(sinks.captured.isEmpty() && sinks.asked.isEmpty())
    }

    @Test
    fun pressThenReleaseIsNeverReordered() = withScope { scope ->
        val sinks = Sinks()
        val mic = FakeMic(oneSecond, waitForStop = true)
        val s = session(scope, mic, FakeStt(), null, sinks)
        s.start(VoiceMode.PUSH_TO_TALK)
        s.stopRecording() // immediately: processed after start, in order
        s.awaitState { it is VoiceState.Done }
        assertEquals(1, sinks.captured.size)
    }

    @Test
    fun tooShortNoSpeechSttFailureAndPreflightRefusal() = withScope { scope ->
        val sinks = Sinks()
        val stt = FakeStt()
        val short = session(scope, FakeMic(ShortArray(1_000)), stt, null, sinks)
        short.start(VoiceMode.TOGGLE)
        assertEquals("too_short", assertIs<VoiceState.Failed>(short.awaitState { it is VoiceState.Failed }).code)
        assertEquals(0, stt.calls)

        val blank = session(scope, FakeMic(oneSecond), FakeStt("  ...  "), null, sinks)
        blank.start(VoiceMode.TOGGLE)
        assertEquals("no_speech", assertIs<VoiceState.Failed>(blank.awaitState { it is VoiceState.Failed }).code)

        val failing = session(scope, FakeMic(oneSecond), FakeStt(fail = "stt_timeout"), null, sinks)
        failing.start(VoiceMode.TOGGLE)
        val f = assertIs<VoiceState.Failed>(failing.awaitState { it is VoiceState.Failed })
        assertEquals("stt_timeout", f.code)
        assertTrue(f.message.contains("too long"))

        val mic = FakeMic(oneSecond)
        val refused = session(scope, mic, FakeStt(), null, sinks, preflight = { "stt_not_ready:hash_mismatch" })
        refused.start(VoiceMode.TOGGLE)
        val r = assertIs<VoiceState.Failed>(refused.awaitState { it is VoiceState.Failed })
        assertTrue(r.message.contains("hash_mismatch"))
        assertEquals(0, mic.recordings, "mic must not open when STT files are refused")
        assertTrue(sinks.captured.isEmpty())
    }

    @Test
    fun newRecordingAndCancelInterruptSpeechButKeepTheSavedItem() = withScope { scope ->
        val sinks = Sinks()
        val tts = FakeTts(speakMs = 10_000)
        val s = session(scope, FakeMic(oneSecond), FakeStt("buy milk"), tts, sinks)
        s.start(VoiceMode.TOGGLE)
        s.awaitState { it is VoiceState.Speaking }
        s.cancel() // Esc while speaking: stops speech, item stays saved
        val d = assertIs<VoiceState.Done>(s.awaitState { it is VoiceState.Done })
        assertTrue(d.message.startsWith("Saved"))
        assertEquals(1, sinks.captured.size)
        assertTrue(tts.stops >= 1)

        s.start(VoiceMode.TOGGLE)
        s.awaitState { it is VoiceState.Speaking }
        val before = tts.stops
        s.start(VoiceMode.TOGGLE) // new recording interrupts the reply
        s.awaitState { it is VoiceState.Speaking && sinks.captured.size == 3 }
        assertTrue(tts.stops > before)
        s.cancel()
        s.awaitState { it is VoiceState.Done }
        assertEquals(3, sinks.captured.size)
    }
}
