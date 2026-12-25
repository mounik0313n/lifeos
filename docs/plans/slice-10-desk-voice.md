# Slice 10 (Desk part): offline voice. whisper.cpp STT, SAPI TTS, voice routing

ARCHITECTURE §16 (Flow M), Desk only. Phone voice comes later, in the rest of Slice 10.

## Plan

```
mic (javax.sound, 16 kHz mono s16, memory only)
  → WhisperCppStt: pinned-file check → temp WAV in <profile>/tmp/voice → whisper-cli.exe
       (-ojf, --vad --vad-model silero, -l auto, -ac adaptive) → parse <base>.json → delete WAV+JSON
  → VoiceRouter (deterministic) → 1.5 s confirm strip (switch Capture⇄Ask, Enter = go, Esc = cancel)
  → CAPTURE: runtime.submitCapture(text, source="voice", caps=[USER]) → CaptureHandler → EventStore → Projector
     ASK:     runtime.runAgentRequest(text) → Planner → Plan DSL → Interpreter → Gates
  → spoken reply: structured confirmation (kind/title/due/reminder) or the plan's companion reply (≤ 600 chars)
     via SAPI (JNA COM, in-process) — interruptible by Esc or a new recording
```

Design choices:

- **No new dependencies.** It uses `javax.sound.sampled` (the desk runtime image adds `java.desktop`). SAPI is reached through the existing pinned JNA and jna-platform, using a raw `IDispatch.Invoke`. No PowerShell is involved.
- **whisper-cli runs as a subprocess, never whisper-server**, because a server would listen on a port. Each utterance is a fresh process, so the model is reloaded every time (see gaps).
- **Output used:** the `-ojf` JSON file `<-of>.json`. The transcript is `transcription[].text`, joined, with `[BLANK_AUDIO]`-style markers removed. The language is `result.language`. Confidence is the mean token `p`, skipping `[_…]` and `<|…|>` specials. whisper also prints the transcript on stdout, so stdout and stderr are always sent to `Redirect.DISCARD`, and stdin comes from `NUL`.
- **Pinned files:** `shared/src/desktopMain/resources/voice/voice-models.json` uses the same `ModelManifest` format and streaming SHA-256 as the brain models. It pins:
  - the model;
  - Silero VAD;
  - `whisper-cli.exe`;
  - `whisper.dll`, `ggml.dll` and `ggml-base.dll`;
  - **all 9 `ggml-cpu-*.dll` variants** shipped in the b5907 zip (hashes taken from inside the zip, which matched its published sha256).

  ggml picks the CPU backend DLL at runtime by CPUID. On this Raptor Lake machine it should pick `alderlake`, but nothing in the logs proves which one is loaded. Pinning all 9 means any choice is verified. Any other `ggml*.dll` in the folder (for example a CUDA backend) is refused as `FOREIGN_DLL`. Verification happens before the first launch. The result is cached by path, size and mtime, and **Re-check** forces a re-hash. On a mismatch the app refuses to run and the Voice panel or strip names the file.
- **Privacy:**
  - Audio stays in memory. The only file is the temp WAV (and JSON) handed to whisper. It is deleted in `finally` on success, failure, timeout and cancel. A startup sweep removes any leftover `vf-voice-*`.
  - Logs carry only IDs, counts and timings (`VF_VOICE run=… stt ms=… chars=… lang=…`), never transcript text.
  - Voice notes (saved audio) are **out of scope**.
- **Timeout:** after `timeoutSec` (default 60 s) the process gets `destroyForcibly` and the error `stt_timeout`. Cancelling the coroutine also kills the process.
- **Routing (`VoiceRouter`, commonMain), checked in this order:**
  1. Capture prefixes: `note`, `idea:`, `remind me`, `reminder`, `remember to`, `todo`, `task:`, `yaad dila`, `mujhe yaad`, `याद दिला`, `नोट`.
  2. `add …`, with the prefix stripped.
  3. `ask …`, with the prefix stripped.
  4. A trailing `?`.
  5. A question start word: English what/when/how/why/should/can you/plan/show me…, Hinglish kya/kab/kaise/batao…, or Devanagari क्या/कब/….
  6. A Hinglish question tail (`… hai kya`, `… batao`).
  7. Otherwise capture.

  Word boundaries count Devanagari as letters. `5 p.m.` is normalized to `5pm` for the DateParser.
- **Session (`VoiceSession`, commonMain):**
  - A single actor processes press, release, cancel and switch in order.
  - A per-run gate makes cancel-versus-commit atomic. Once a commit starts it runs NonCancellable, so Esc can never half-save.
  - Esc while speaking stops speech, and the item stays saved.
- **Push-to-talk:** holding the command-bar hotkey for at least 350 ms (`holdToTalkMs`) starts recording, detected with `GetAsyncKeyState` polling. Releasing it stops recording. Holding the mic button does the same. Toggle mode is a click or `/voice`, with a 30 s maximum.

## Scope table

| Bullet | Files | Tests | Status |
|---|---|---|---|
| Audio capture 16 kHz mono s16, in memory, cancel, indicator | `voice/desk/JavaSoundAudioSource.kt`, `voice/VoiceContracts.kt` (`AudioSource`), `voice/Wav.kt`, `desk/VoiceUi.kt` (`MicButton`, `VoiceStrip` timer + level) | `VoiceSessionTest` (fake `AudioSource`), `VoiceAudioAndRepliesTest` (WAV/resample) | DONE (code); **DEVICE-PENDING**: real microphone never opened in automation |
| Push-to-talk (hotkey hold / mic hold) + toggle (30 s max) | `desk/DeskVoice.kt` (`onHotkeyPressed`, `micPressed/Released`), `VoiceSession` | `VoiceSessionTest.pressThenReleaseIsNeverReordered`, `cancelBeforeCommitSavesNothing` | DONE; hold behaviour needs an owner check with a real keyboard (OWNER-PENDING visual check) |
| Temp WAV deleted on success/failure/timeout + startup sweep | `voice/desk/WhisperCppStt.kt` | `WhisperCppSttTest.transcribes…`, `failureAndMissingJson…`, `timeoutKills…`, `sweepRemovesLeftoversOnly`; selftest `VOICE_TMP leftovers=0` | DONE |
| `SpeechToText` interface + `WhisperCppStt` (VAD, auto language, JSON) | `voice/VoiceContracts.kt`, `voice/desk/WhisperCppStt.kt` | `WhisperCppSttTest` (fake CLI child JVM), `realWhisperGated` (`VF_REAL_WHISPER=1`, run: PASS) | DONE |
| sha256 pin + refuse on mismatch | `voice/desk/VoiceFiles.kt`, `resources/voice/voice-models.json` | `hashMismatchRefusesWithoutLaunching`, `verifierStates`, `bundledManifestPins…`, `VoiceSessionTest.tooShort…PreflightRefusal` | DONE |
| Timeout kills process; transcript never logged | `WhisperCppStt.kt`, `VoiceSession.kt` | `timeoutKills…`, `childStdoutAndStderrAreDiscarded`, `VoiceE2ETest` (planted word absent from System.out/err and voice logs) | DONE |
| Deterministic `VoiceRouter` + ≥ 40 golden utterances incl. Hinglish | `voice/VoiceRouter.kt` | `VoiceRouterTest` (48 golden + boundaries + normalize) | DONE |
| 1.5 s confirm with one-tap switch, Esc cancels | `VoiceSession.kt`, `desk/VoiceUi.kt`, `desk/CommandBarWindow.kt` | `switchDuringConfirmationFlipsTheRoute`, `cancelBeforeCommitSavesNothing` | DONE |
| Capture via real `CaptureHandler` (source = voice, USER) / ask via `runAgentRequest` | `voice/VoiceRuntimeFlows.kt` | `VoiceE2ETest` (event `capture.received` source `voice`, actor `user`, item + desk reminder, `uiState`) | DONE |
| `TextToSpeech` + SAPI via JNA COM | `voice/VoiceContracts.kt`, `desk/SapiTts.kt` | selftest `VOICE_TTS_SAPI=PASS` (real speech, 2 voices) | DONE |
| Optional `PiperTts` (sha-pinned, no download) | `voice/desk/PiperTts.kt`, manifest entries `UNPINNED` | `VoiceSettingsTest.piperRefusesWhileUnpinned` | PARTIAL: adapter is built but always refuses because Piper is not installed and its entries are unpinned |
| Spoken reply / structured confirmation, settings on/off + rate, interruptible | `voice/VoiceReplies.kt`, `VoiceSession.kt`, `voice/desk/VoiceSettings.kt` | `VoiceAudioAndRepliesTest`, `newRecordingAndCancelInterruptSpeech…`, `VoiceSettingsTest.configMapping…` | DONE |
| Settings Voice section (mic picker, STT status, TTS on/off, rate, voice, Test) | `desk/VoiceUi.kt` (`VoicePanel`), `desk/DeskApp.kt` (Voice tab) | compile only, no UI test | DONE (code); OWNER-PENDING visual check |
| Tray tooltip voice status | `desk/DeskTray.kt`, `DeskVoice.trayStatus()` | none | DONE (code); OWNER-PENDING visual check |
| Wiring: Main.kt, `/voice`, mic button | `desk/Main.kt`, `desk/DeskController.kt`, `engines/DeskCommand.kt` | `VoiceSettingsTest.voiceCommandParses`, `verifyWiring` | DONE |
| E2E (a) capture, (b) ask | `VoiceE2ETest.kt`, `FakeWhisperCli.kt` | `VoiceE2ETest.voiceCaptureAndVoiceAskThroughTheRealPaths` | DONE |
| Desk selftest `--phase voice` | `desk/VoiceSelfTest.kt`, `desk/DeskSelfTest.kt` | `:desk:run --args="--selftest --profile <tmp> --phase voice"` → `DESK_SELFTEST_VOICE=PASS stt=REAL` | DONE |

## Tests (real counts)

35 new tests, all green, in `:shared:desktopTest`.

| Suite | Target | Tests |
|---|---|---|
| `VoiceRouterTest` | commonTest | 5 (48-utterance golden set) |
| `VoiceAudioAndRepliesTest` | commonTest | 6 |
| `VoiceSessionTest` | commonTest | 7 |
| `WhisperCppSttTest` | desktopTest | 12 (1 real-binary test gated on `VF_REAL_WHISPER=1`; ran PASS on this machine) |
| `VoiceE2ETest` | desktopTest | 1 |
| `VoiceSettingsTest` | desktopTest | 4 |

The selftest `--phase voice` also runs 8 routing cases, real SAPI speech, a real SAPI→WAV→whisper pass (cold and warm), a real E2E capture and ask, and a tmp leftovers check.

## Real numbers (Windows 11, Raptor Lake laptop, whisper.cpp b5907 CPU, `ggml-small-q5_1`, 8 threads)

The test input is SAPI (David, en-US) reading a fixed sentence into a 16 kHz WAV. **Cold and warm are nearly identical because every utterance is a new whisper-cli process that reloads the model.** "Warm" only means the OS file cache is warm.

**Run 1** (quiet machine, before adaptive `-ac`):

| Phrase | Pass | ms | Audio | RTF | Lang | Conf | Word match |
|---|---|---|---|---|---|---|---|
| English | cold | 4822 | 3.7 s | 1.31 | en | 0.91 | 1.00 |
| English | warm | 4648 | 3.7 s | 1.26 | en | 0.91 | 1.00 |
| Hinglish | cold | 4514 | 4.2 s | 1.07 | en | 0.54 | 0.40 |
| Hinglish | warm | 4364 | 4.2 s | 1.04 | en | 0.54 | 0.40 |

**Run 2** (final code with adaptive `-ac`, but CPU at 100% from other Gradle and JVM builds running in parallel, so these numbers are pessimistic):

| Phrase | Pass | ms | RTF | Lang | Conf | Word match |
|---|---|---|---|---|---|---|
| English | cold | 12220 | 3.33 | en | 0.91 | 1.00 |
| English | warm | 11798 | 3.21 | en | 0.91 | 1.00 |
| Hinglish | cold | 17154 | 4.08 | en | 0.48 | 0.30 |
| Hinglish | warm | 26135 | 6.22 | en | 0.48 | 0.30 |

**Manual whisper-cli benchmark** (3.7 s English WAV, quiet machine, identical transcript in every case):

| Options | ms |
|---|---|
| Original setting (beam 5) | 4716 |
| `-ac 384` | 2710 |
| `-ac 384` with 16 threads | 2577 |
| `-l en` with greedy decoding | 2308 (language auto-detect costs about 1.9 s) |

Adaptive `-ac` (1.25× the utterance's frames, a multiple of 64, clamped to 384..1500) is enabled by default (`adaptiveAudioCtx`).

**E2E selftest** (run 2):

| Step | Result |
|---|---|
| Capture | `commit_ms=307`, `tts_ms≈7.3 s` (the spoken confirmation's duration), item visible in Now, 1 desk reminder armed |
| Ask | `brain=not_wired_in_selftest`, so the reply is the "model not running" message; spoken |
| SAPI speak, short phrase | about 2.8–3.1 s |
| Hash check of all 15 files | 324–766 ms (once; cached afterwards) |

## Known gaps (honest)

- **Phone voice is not done.** That means the `VoiceInteractionService` assistant, Moonshine and sherpa-onnx; Slice 10's DONE-WHEN item "voice round-trip works offline on phone" is still open.
- **Wake word:** not built.
- **Voice notes** (saved audio linked to an item): out of scope; no audio is ever kept.
- **Piper:** not installed, so its entries are `UNPINNED` and `PiperTts` always refuses. SAPI is the only working TTS. Kokoro is not built.
- **The Hinglish test input is weak.** No Hindi SAPI voice is installed, so an English voice reads romanized Hindi. whisper detects `en` and the word match is 0.30–0.40. Forcing `-l hi` gives Devanagari of poor quality (8.6 s). Real Hinglish accuracy needs the owner's own voice (OWNER-PENDING).
- **Latency floor of about 2.5 s per utterance**, because whisper-cli reloads the model on every call. The only fix without whisper-server would be an in-process whisper binding (JNA to `whisper.dll`). That is a possible later change and it needs no new download.
- **The real microphone is not tested** (DEVICE-PENDING). Automation must not record the owner, so the mic path is covered only through the injected `AudioSource`.
- **UI visuals** (strip, mic button, Voice panel, tray tooltip) compile but have no screenshot test. They need an OWNER-PENDING visual check.
- **The selftest ask runs without a brain.** The real Planner reply path is covered by `VoiceE2ETest` with FakePlanner.
- **Which `ggml-cpu-*.dll` loads is not proven.** All 9 are pinned, so whichever one loads is verified.

## Hub files touched

- `shared/src/commonMain/kotlin/com/vaultflow/shared/engines/DeskCommand.kt`: `/voice` command and `voiceBridge`.
- `desk/src/main/kotlin/com/vaultflow/desk/Main.kt`, `DeskController.kt`, `DeskApp.kt`, `CommandBarWindow.kt`, `DeskTray.kt`, `DeskSelfTest.kt`.
- `desk/build.gradle.kts`: adds the `java.desktop` runtime module.
- `VaultFlowRuntime.kt`: **not modified**. No migration, no new dependency, no verification-metadata change.
