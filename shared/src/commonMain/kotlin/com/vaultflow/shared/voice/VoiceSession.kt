package com.vaultflow.shared.voice

import com.vaultflow.shared.brain.AgentRunResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

enum class VoiceMode {
    /** Hold the hotkey / mic button; release stops. */
    PUSH_TO_TALK,

    /** Click to start, click again (or the max length) to stop. */
    TOGGLE,
}

/** Behaviour knobs (Desk reads them from `<profile>/voice.json`). */
data class VoiceConfig(
    val speakReplies: Boolean = true,
    val ttsRate: Int = 0,
    /** Transcript + route are shown this long before committing (one-tap switch / Esc cancel). */
    val confirmMs: Long = 1_500L,
    val maxToggleMs: Long = 30_000L,
    val maxPushMs: Long = 60_000L,
    val minAudioMs: Long = 300L,
)

sealed interface VoiceState {
    data object Idle : VoiceState

    /** Checking the STT files / opening the mic. */
    data object Preparing : VoiceState
    data class Recording(val mode: VoiceMode, val startedAtMs: Long, val maxMs: Long) : VoiceState
    data class Transcribing(val audioMs: Long) : VoiceState

    /** Waiting [confirmMs] before committing; `switchRoute()` flips, `cancel()` drops, `confirmNow()` commits. */
    data class Confirming(val text: String, val route: VoiceRoute, val reason: String, val language: String, val confirmMs: Long) : VoiceState
    data class Running(val route: VoiceRoute) : VoiceState
    data class Speaking(val route: VoiceRoute, val message: String) : VoiceState
    data class Done(val route: VoiceRoute?, val message: String) : VoiceState
    data class Failed(val code: String, val message: String) : VoiceState

    val isBusy: Boolean get() = this is Preparing || this is Recording || this is Transcribing || this is Confirming || this is Running
}

/** Content-free numbers of the last completed voice run (selftest / UI). */
data class VoiceRunReport(
    val runId: Int,
    val route: VoiceRoute?,
    val reason: String,
    val switched: Boolean,
    val audioMs: Long,
    val sttMs: Long,
    val transcriptChars: Int,
    val language: String,
    val commitMs: Long,
    val ttsMs: Long,
    val outcome: String,
)

/**
 * Flow M on Desk (ARCHITECTURE Â§16): mic â†’ STT â†’ [VoiceRouter] â†’ (1.5 s confirm, switchable,
 * cancellable) â†’ Flow A capture or Flow B request â†’ spoken confirmation / companion reply.
 *
 * All control calls ([start], [stopRecording], [toggle], [cancel], [switchRoute], [confirmNow])
 * are non-blocking and processed IN ORDER by one control coroutine, so a hotkey press followed by
 * its release can never be reordered. Audio stays in memory here; the STT implementation owns any
 * temp file. Nothing user-written is ever logged: [log] gets ids, codes, durations and lengths.
 * Commits go only through [capture] / [ask] (the real runtime paths: CaptureHandler / runAgentRequest).
 */
class VoiceSession(
    private val audio: AudioSource,
    private val stt: SpeechToText,
    private val tts: TextToSpeech?,
    private val capture: suspend (String) -> VoiceCaptureOutcome,
    private val ask: suspend (String) -> AgentRunResult,
    private val scope: CoroutineScope,
    private val clockNowMs: () -> Long,
    private val config: () -> VoiceConfig = { VoiceConfig() },
    private val log: VoiceLog = VoiceLog { },
    /** Returns a content-free failure code when STT cannot run (e.g. files missing / hash mismatch). */
    private val preflight: suspend () -> String? = { null },
    /** H1: true while the app lock is Locked/Unlocking. Nothing is recorded, transcribed or committed then. */
    private val isLocked: () -> Boolean = { false },
) {
    private sealed interface Control {
        data class Start(val mode: VoiceMode) : Control
        data object Toggle : Control
        data object StopRecording : Control
        data object Cancel : Control
        data object Switch : Control
        data object ConfirmNow : Control
        data class Say(val text: String) : Control
    }

    private enum class Signal { COMMIT, SWITCH }

    private val _state = MutableStateFlow<VoiceState>(VoiceState.Idle)
    val state: StateFlow<VoiceState> = _state.asStateFlow()

    private val _lastRun = MutableStateFlow<VoiceRunReport?>(null)
    val lastRun: StateFlow<VoiceRunReport?> = _lastRun.asStateFlow()

    private val controls = Channel<Control>(Channel.UNLIMITED)
    private val activeRun = MutableStateFlow(0)

    // Owned by the control coroutine only.
    private var job: Job? = null
    private var runCounter = 0

    // Shared between the control coroutine and the worker (StateFlow = safe publication).
    private val stopSignal = MutableStateFlow<CompletableDeferred<Unit>?>(null)
    private val confirmSignal = MutableStateFlow<CompletableDeferred<Signal>?>(null)
    private val committing = MutableStateFlow(false)
    private val gateRef = MutableStateFlow<MutableStateFlow<Int>?>(null)
    private val speechJob = MutableStateFlow<Job?>(null)

    init {
        scope.launch { for (c in controls) handle(c) }
    }

    fun start(mode: VoiceMode) { controls.trySend(Control.Start(mode)) }

    /** H1: the app just locked. Any recording / transcription / pending confirmation is dropped (nothing saved). */
    fun onLocked() {
        cancel()
    }
    fun toggle() { controls.trySend(Control.Toggle) }
    fun stopRecording() { controls.trySend(Control.StopRecording) }
    fun cancel() { controls.trySend(Control.Cancel) }
    fun switchRoute() { controls.trySend(Control.Switch) }
    fun confirmNow() { controls.trySend(Control.ConfirmNow) }

    /** Settings "Test" button: speak a fixed phrase through the configured TTS. */
    fun say(text: String) { controls.trySend(Control.Say(text)) }

    /** Stops speech immediately (also done by [cancel] and by starting a new recording). */
    fun stopSpeaking() {
        speechJob.value?.cancel()
        tts?.stop()
    }

    private fun handle(c: Control) {
        when (c) {
            is Control.Start -> begin(c.mode)
            Control.Toggle -> {
                val s = _state.value
                if (s is VoiceState.Recording || s is VoiceState.Preparing) stopSignal.value?.complete(Unit) else begin(VoiceMode.TOGGLE)
            }
            Control.StopRecording -> stopSignal.value?.complete(Unit)
            Control.Cancel -> {
                tts?.stop()
                val s = _state.value
                // The commit is one atomic EventStore append; once it started only speech is stopped.
                // While Speaking the item IS saved: stopping speech lets the run finish as Done.
                val g = gateRef.value
                if (g != null && !g.compareAndSet(GATE_OPEN, GATE_CANCELLED) && g.value == GATE_COMMITTING) return
                if (s is VoiceState.Speaking) {
                    speechJob.value?.cancel() // the run then finishes as Done (item already saved)
                    return
                }
                val beforeCommit = s is VoiceState.Preparing || s is VoiceState.Recording ||
                    s is VoiceState.Transcribing || s is VoiceState.Confirming
                job?.cancel()
                job = null
                activeRun.value = ++runCounter // late state writes of the cancelled run are ignored
                _state.value = if (beforeCommit) VoiceState.Done(null, "Cancelled. Nothing was saved.") else VoiceState.Idle
                log.log("VF_VOICE cancel before_commit=$beforeCommit")
            }
            Control.Switch -> confirmSignal.value?.complete(Signal.SWITCH)
            Control.ConfirmNow -> confirmSignal.value?.complete(Signal.COMMIT)
            is Control.Say -> {
                if (_state.value.isBusy || isLocked()) return
                tts?.stop()
                job?.cancel()
                val id = ++runCounter
                activeRun.value = id
                job = scope.launch {
                    val t0 = clockNowMs()
                    runCatching { tts?.speak(c.text, config().ttsRate) }
                    log.log("VF_VOICE tts_test chars=${c.text.length} ms=${clockNowMs() - t0}")
                }
            }
        }
    }

    private fun begin(mode: VoiceMode) {
        val s = _state.value
        if (s is VoiceState.Preparing || s is VoiceState.Recording || s is VoiceState.Transcribing ||
            s is VoiceState.Running || committing.value
        ) {
            return // a live run is dropped by [onLocked] when the lock engages
        }
        if (isLocked()) {
            // Never touch the microphone while locked; a pending Confirming is dropped (nothing committed).
            tts?.stop()
            job?.cancel()
            job = null
            val id = ++runCounter
            activeRun.value = id
            fail(id, LOCKED)
            return
        }
        tts?.stop() // a new recording interrupts any reply being spoken
        job?.cancel() // a pending Confirming is dropped: nothing was committed
        val id = ++runCounter
        activeRun.value = id
        val stop = CompletableDeferred<Unit>()
        stopSignal.value = stop
        val cfg = config()
        val maxMs = if (mode == VoiceMode.TOGGLE) cfg.maxToggleMs else cfg.maxPushMs
        val g = MutableStateFlow(GATE_OPEN)
        gateRef.value = g
        set(id, VoiceState.Preparing)
        job = scope.launch { run(id, mode, stop, g, maxMs, cfg) }
    }

    private fun set(id: Int, s: VoiceState) {
        if (activeRun.value == id) _state.value = s
    }

    private suspend fun run(
        id: Int,
        mode: VoiceMode,
        stop: CompletableDeferred<Unit>,
        gate: MutableStateFlow<Int>,
        maxMs: Long,
        cfg: VoiceConfig,
    ) {
        var report = VoiceRunReport(id, null, "", false, 0, 0, 0, "", 0, 0, "started")
        try {
            preflight()?.let { code ->
                fail(id, code)
                report = report.copy(outcome = code)
                return
            }
            if (isLocked()) {
                fail(id, LOCKED)
                report = report.copy(outcome = LOCKED)
                return
            }
            set(id, VoiceState.Recording(mode, clockNowMs(), maxMs))
            val pcm = audio.record(Pcm.STT_SAMPLE_RATE, maxMs, stop)
            if (isLocked()) {
                fail(id, LOCKED)
                report = report.copy(outcome = LOCKED)
                return
            }
            val audioMs = Pcm.durationMs(pcm.size, Pcm.STT_SAMPLE_RATE)
            report = report.copy(audioMs = audioMs)
            log.log("VF_VOICE run=$id recorded audio_ms=$audioMs")
            if (audioMs < cfg.minAudioMs) {
                fail(id, "too_short")
                report = report.copy(outcome = "too_short")
                return
            }
            set(id, VoiceState.Transcribing(audioMs))
            val t0 = clockNowMs()
            if (isLocked()) {
                fail(id, LOCKED)
                report = report.copy(outcome = LOCKED)
                return
            }
            val transcript = try {
                stt.transcribe(pcm, Pcm.STT_SAMPLE_RATE)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val code = (e as? SpeechToTextException)?.code ?: "stt_failed"
                fail(id, code)
                report = report.copy(outcome = code, sttMs = clockNowMs() - t0)
                return
            }
            val sttMs = clockNowMs() - t0
            report = report.copy(sttMs = sttMs, transcriptChars = transcript.text.length, language = transcript.language)
            log.log(
                "VF_VOICE run=$id stt ms=$sttMs audio_ms=$audioMs chars=${transcript.text.length} lang=${transcript.language} " +
                    "conf=${transcript.confidence?.let { (it * 100).toInt() } ?: -1}",
            )
            val decision = VoiceRouter.route(transcript.text)
            if (decision.text.isBlank()) {
                fail(id, "no_speech")
                report = report.copy(outcome = "no_speech")
                return
            }

            var route = decision.route
            var switched = false
            while (true) {
                val sig = CompletableDeferred<Signal>()
                confirmSignal.value = sig
                set(id, VoiceState.Confirming(decision.text, route, decision.reason, transcript.language, cfg.confirmMs))
                val s = withTimeoutOrNull(cfg.confirmMs) { sig.await() } ?: Signal.COMMIT
                if (s == Signal.COMMIT) break
                route = route.flipped()
                switched = !switched
            }
            confirmSignal.value = null
            log.log("VF_VOICE run=$id route=$route reason=${decision.reason} switched=$switched")
            report = report.copy(route = route, reason = decision.reason, switched = switched)

            if (isLocked()) {
                fail(id, LOCKED)
                report = report.copy(outcome = LOCKED)
                return
            }
            // Commit: atomic hand-over with Cancel (whoever flips the gate first wins). After this
            // point the commit is not cancellable half-way; Esc only stops speech.
            if (!gate.compareAndSet(GATE_OPEN, GATE_COMMITTING)) throw CancellationException("cancelled before commit")
            committing.value = true
            set(id, VoiceState.Running(route))
            val c0 = clockNowMs()
            val message = try {
                withContext(NonCancellable) {
                    when (route) {
                        VoiceRoute.CAPTURE -> VoiceReplies.captureConfirmation(capture(decision.text), clockNowMs())
                        VoiceRoute.ASK -> VoiceReplies.agentReply(ask(decision.text))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                fail(id, if (route == VoiceRoute.CAPTURE) "capture_failed" else "ask_failed")
                report = report.copy(outcome = "commit_failed:${e::class.simpleName}")
                return
            } finally {
                committing.value = false
                gate.value = GATE_DONE
            }
            val commitMs = clockNowMs() - c0
            report = report.copy(commitMs = commitMs)
            log.log("VF_VOICE run=$id committed route=$route ms=$commitMs reply_chars=${message.length}")

            var ttsMs = 0L
            if (cfg.speakReplies && tts != null) {
                val s0 = clockNowMs()
                coroutineScope {
                    // Speech runs in its own child job, published BEFORE the Speaking state, so an
                    // Esc that sees Speaking can always cancel it (no lost-stop race with the TTS).
                    val speech = launch(start = CoroutineStart.LAZY) {
                        try {
                            tts.speak(message, cfg.ttsRate)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            log.log("VF_VOICE run=$id tts_failed ${e::class.simpleName}")
                        }
                    }
                    speechJob.value = speech
                    set(id, VoiceState.Speaking(route, message))
                    speech.start()
                    speech.join()
                    speechJob.compareAndSet(speech, null)
                }
                ttsMs = clockNowMs() - s0
                log.log("VF_VOICE run=$id tts chars=${message.length} ms=$ttsMs")
            }
            set(id, VoiceState.Done(route, message))
            report = report.copy(ttsMs = ttsMs, outcome = "done")
        } catch (e: CancellationException) {
            report = report.copy(outcome = "cancelled")
            throw e
        } catch (e: Exception) {
            fail(id, "audio_failed")
            report = report.copy(outcome = "audio_failed:${e::class.simpleName}")
        } finally {
            stopSignal.compareAndSet(stop, null)
            _lastRun.value = report
        }
    }

    private fun fail(id: Int, code: String) {
        set(id, VoiceState.Failed(code, messageFor(code)))
        log.log("VF_VOICE run=$id failed code=$code")
    }

    companion object {
        private const val GATE_OPEN = 0
        private const val GATE_COMMITTING = 1
        private const val GATE_CANCELLED = 2
        private const val GATE_DONE = 3

        /** H1: voice refused because the app is locked. */
        const val LOCKED = "locked"

        /** User-facing text per failure code (no content). */
        fun messageFor(code: String): String = when {
            code == LOCKED -> "${com.vaultflow.shared.AppBrand.NAME} is locked. Unlock it to use voice."
            code == "too_short" -> "Too short. Hold to talk, or click the mic and speak."
            code == "no_speech" -> "Didn't catch that. Try again."
            code == "stt_timeout" -> "Speech recognition took too long and was stopped."
            code.startsWith("stt_not_ready") -> "Speech files not verified: ${code.substringAfter(':', "missing")}. See Voice settings."
            code == "stt_failed" -> "Speech recognition failed."
            code == "capture_failed" -> "Could not save the capture."
            code == "ask_failed" -> "The request failed."
            code == "audio_failed" -> "Microphone unavailable."
            else -> "Voice failed ($code)."
        }
    }
}
