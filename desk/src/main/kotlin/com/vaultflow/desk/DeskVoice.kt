package com.vaultflow.desk

import com.sun.jna.Platform
import com.sun.jna.platform.win32.User32
import com.vaultflow.shared.security.LockState
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.voice.AudioSource
import com.vaultflow.shared.voice.SpeechToText
import com.vaultflow.shared.voice.TextToSpeech
import com.vaultflow.shared.voice.VoiceLog
import com.vaultflow.shared.voice.VoiceMode
import com.vaultflow.shared.voice.VoiceRuntimeFlows
import com.vaultflow.shared.voice.VoiceSession
import com.vaultflow.shared.voice.VoiceState
import com.vaultflow.shared.voice.desk.JavaSoundAudioSource
import com.vaultflow.shared.voice.desk.PiperTts
import com.vaultflow.shared.voice.desk.VoiceFilesState
import com.vaultflow.shared.voice.desk.VoiceFilesStatus
import com.vaultflow.shared.voice.desk.VoiceFilesVerifier
import com.vaultflow.shared.voice.desk.VoiceSettings
import com.vaultflow.shared.voice.desk.VoiceSettingsStore
import com.vaultflow.shared.voice.desk.WhisperCppStt
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Desk voice composition (Slice 10, ARCHITECTURE §16): `voice.json` settings → [VoiceFilesVerifier]
 * (pinned whisper.cpp + models) → [WhisperCppStt] → shared [VoiceSession] → real capture / ask
 * paths ([VoiceRuntimeFlows]) → TTS ([SapiTts] by default; [PiperTts] only if installed + pinned).
 * The microphone ([JavaSoundAudioSource]) and TTS can be swapped (selftest / tests).
 */
internal class DeskVoice(
    private val profileDir: File,
    private val runtime: VaultFlowRuntime,
    private val scope: CoroutineScope,
    private val clockNowMs: () -> Long,
    audioOverride: AudioSource? = null,
    sttOverride: SpeechToText? = null,
    ttsOverride: TextToSpeech? = null,
    private val keyHeld: (Int) -> Boolean = ::asyncKeyDown,
    private val log: VoiceLog = VoiceLog { println(it) },
    /** H1: app lock state; while not Unlocked push-to-talk / the voice tab never record or run. */
    private val lockState: StateFlow<LockState>? = null,
) {
    private val isLocked: () -> Boolean = { lockState?.value?.let { it !is LockState.Unlocked } ?: false }

    private val _settings = MutableStateFlow(VoiceSettingsStore.loadOrCreate(profileDir))
    val settings: StateFlow<VoiceSettings> = _settings.asStateFlow()

    val tmpDir = File(profileDir, "tmp/voice")
    val verifier = VoiceFilesVerifier({ _settings.value })
    private val _files = MutableStateFlow(VoiceFilesStatus(VoiceFilesState.NOT_CHECKED))
    val files: StateFlow<VoiceFilesStatus> = _files.asStateFlow()

    val mic = JavaSoundAudioSource { _settings.value.micDevice }
    val sapi = SapiTts { _settings.value.sapiVoice }
    private val piper = PiperTts({ _settings.value })
    private val stt: SpeechToText = sttOverride ?: WhisperCppStt({ _settings.value }, verifier, tmpDir, log)

    /** Delegates to the engine chosen in settings at speak time (so settings changes apply live). */
    private val tts: TextToSpeech = ttsOverride ?: object : TextToSpeech {
        override suspend fun speak(text: String, rate: Int) {
            when (_settings.value.ttsEngine) {
                VoiceSettings.TTS_PIPER -> piper.speak(text, rate)
                VoiceSettings.TTS_OFF -> Unit
                else -> sapi.speak(text, rate)
            }
        }

        override fun stop() {
            sapi.stop()
            piper.stop()
        }
    }

    val session = VoiceSession(
        audio = audioOverride ?: mic,
        stt = stt,
        tts = tts,
        capture = { text -> VoiceRuntimeFlows.capture(runtime, text) },
        ask = { text -> VoiceRuntimeFlows.ask(runtime, text) },
        scope = scope,
        clockNowMs = clockNowMs,
        config = { _settings.value.config() },
        log = log,
        preflight = if (sttOverride != null) ({ null }) else ({ verifyFiles().takeUnless { it.ok }?.code }),
        isLocked = isLocked,
    )

    val state: StateFlow<VoiceState> get() = session.state

    /** Start-up: sweep leftover temp audio (crash safety) and verify the STT files in the background. */
    fun start() {
        val swept = WhisperCppStt.sweep(tmpDir)
        if (swept > 0) log.log("VF_VOICE swept_tmp=$swept")
        scope.launch { verifyFiles() }
        // H1: the moment the app (auto-)locks, any recording / transcription / pending confirmation is dropped.
        lockState?.let { flow ->
            scope.launch {
                flow.collect { if (it !is LockState.Unlocked) session.onLocked() }
            }
        }
    }

    suspend fun verifyFiles(): VoiceFilesStatus = verifier.ensure().also {
        _files.value = it
        log.log("VF_VOICE files state=${it.state} files=${it.files} hash_ms=${it.hashMs}")
    }

    fun recheckFiles() {
        scope.launch { _files.value = verifier.recheck() }
    }

    fun update(transform: (VoiceSettings) -> VoiceSettings) {
        val next = transform(_settings.value)
        _settings.value = next
        runCatching { VoiceSettingsStore.save(profileDir, next) }
        scope.launch { _files.value = verifier.ensure() } // cached unless a path / file changed
    }

    /** Mic button: hold-to-talk or toggle depending on settings. */
    fun micPressed() {
        if (isLocked()) {
            session.start(VoiceMode.PUSH_TO_TALK) // refused by the session: shows "VaultFlow is locked"
            return
        }
        if (_settings.value.micMode == VoiceSettings.MODE_PUSH) session.start(VoiceMode.PUSH_TO_TALK) else session.toggle()
    }

    fun micReleased() {
        if (_settings.value.micMode == VoiceSettings.MODE_PUSH) session.stopRecording()
    }

    /** `/voice` from the bar. */
    fun startToggle(): String {
        session.toggle()
        return "Listening… click Stop or type /voice again (max ${_settings.value.maxToggleSec} s). Esc cancels."
    }

    fun testSpeak() = session.say("${com.vaultflow.shared.AppBrand.NAME} voice test. One, two, three.")

    /**
     * Global hotkey pressed: if the key is still held after `holdToTalkMs`, push-to-talk records
     * until it is released (the bar is already open and shows the indicator). A quick tap just
     * opens the bar, as before. Runs on its own daemon thread (never on the hotkey pump).
     */
    fun onHotkeyPressed(virtualKey: Int) {
        if (!Platform.isWindows() || isLocked()) return
        val holdMs = _settings.value.holdToTalkMs
        Thread({
            val t0 = System.nanoTime()
            while ((System.nanoTime() - t0) / 1_000_000 < holdMs) {
                if (!keyHeld(virtualKey)) return@Thread
                Thread.sleep(25)
            }
            session.start(VoiceMode.PUSH_TO_TALK)
            val maxNs = _settings.value.config().maxPushMs * 1_000_000
            val r0 = System.nanoTime()
            while (keyHeld(virtualKey) && System.nanoTime() - r0 < maxNs) Thread.sleep(25)
            session.stopRecording()
        }, "vf-ptt").apply { isDaemon = true }.start()
    }

    /** One short line for the tray tooltip. */
    fun trayStatus(): String {
        val s = state.value
        return when {
            s is VoiceState.Recording -> "Voice: recording"
            s is VoiceState.Transcribing -> "Voice: transcribing"
            s is VoiceState.Speaking -> "Voice: speaking"
            _files.value.state == VoiceFilesState.VERIFIED -> "Voice: ready"
            _files.value.state == VoiceFilesState.NOT_CHECKED -> "Voice: checking"
            else -> "Voice: STT ${_files.value.state.name.lowercase()}"
        }
    }

    fun shutdown() {
        session.cancel()
        sapi.close()
    }

    companion object {
        fun asyncKeyDown(vk: Int): Boolean =
            Platform.isWindows() && (User32.INSTANCE.GetAsyncKeyState(vk).toInt() and 0x8000) != 0
    }
}
