# Security residuals (Desk): T16, T19/T20, T21, H1 backup identity, H1 voice lock

Status: host-DONE (Desk + shared only; no Android work). Date 2026-12-25. Base: `main` @ `74ac6d2`.
No new dependencies. No network code beyond loopback. Times stay UTC ms.

## Scope table

| Bullet | Files | Tests | Status |
|---|---|---|---|
| T21: pin `llama-server.exe` + its DLLs; refuse to start on mismatch with a clear, status-visible state | `shared/src/desktopMain/resources/brain/llama-binaries.json` (new, 34 pinned entries), `shared/.../brain/desk/LlamaBinaries.kt` (new: `LlamaBinaryManifest`, `LlamaBinaryVerifier`, `LlamaBinaryStatus`), `LlamaServerManager.kt` (verify before every launch), `DeskBrainControl.kt` / `LlamaCppEmbedder.kt` (`DeskEmbedderControl`) status detail = `LlamaServerManager.describe(code)` | `LlamaBinaryVerifierTest` (4 tests incl. the real owner folder), `LlamaServerManagerTest.untrustedBinariesRefuseBeforeAnythingRuns` | DONE |
| T21: whisper / piper binaries | already pinned before this change (`voice/voice-models.json` + `VoiceFilesVerifier`; Piper entries ship UNPINNED so Piper is refused) | existing `WhisperCppSttTest`, `VoiceSettingsTest` | DONE (pre-existing) |
| T19/T20: random per-launch 32-byte hex API key, memory only, sent as `Authorization: Bearer` by chat executor and embedder | `LlamaServerManager.kt` (`apiKey()`, `LLAMA_API_KEY` env, `--no-slots`, `--no-webui`), `LlamaCppExecutor.kt`, `LlamaCppEmbedder.kt` | `LlamaServerManagerTest` (key per launch, env not argv, executor Bearer + refusal), `BrainE2ETest` (every request carries the key) | DONE |
| T19: never attach to a pre-existing server; port busy → refuse with clear state (chat + embedder) | `LlamaServerManager.kt` (`LlamaLaunchEnv.loopbackPortInUse`, `port_in_use_by_foreign_server`, `ServerStart.Attached` removed), `DeskBrainControl.kt`, `DeskEmbedderControl.initialize()` | `LlamaServerManagerTest.neverAttachesToAForeignServerOnThePort`, `realLoopbackProbeSeesASquatter` | DONE (refuse; no auto-pick of another port) |
| T16: cap concurrent connections, pre-handshake timeout, per-IP failed-handshake backoff | `shared/.../sync/TcpSyncTransport.kt` (`SyncServerLimits`, `HandshakeBackoff`, `SyncServerStats`, watchdog, 4 KiB pre-auth frame cap) | `SyncServerLimitsTest` (5 tests), `DeskToDeskSyncE2ETest` | DONE |
| H1: DPAPI-wrap the age backup identity, crash-safe one-time migration, backup + drill still work | `shared/.../backup/BackupIdentityStore.kt` (new), `DeskBackupService.kt` (required `identityWrapper`), `desk/.../security/DpapiKeyProvider.kt` (`BackupIdentityDpapi`, own entropy), `desk/.../NightDesk.kt` | `BackupIdentityStoreTest` (5 tests, synthetic temp profiles + fake wrapper), `NightMindE2ETest` (backup + restore drill with wrapped identity, no plaintext left), `DbKeyMigrationTest.nightBackupAndRestoreDrillWorkOnTheRawKeyedDb` | DONE (real DPAPI round-trip of the identity not run in a test; same Crypt32Util path as the DB key) |
| H1: voice blocked while locked | `shared/.../voice/VoiceSession.kt` (`isLocked`, `onLocked()`, `LOCKED` code + message), `desk/.../DeskVoice.kt` (`lockState`, collector, hotkey/mic guards), `desk/.../Main.kt` | `VoiceSessionTest.lockedAppNeverRecordsTranscribesOrCommits`, `lockEngagingMidRecordingDropsTheRunAndSavesNothing`, `lockDuringConfirmationRefusesTheCommit` | DONE (Desk wiring is compile-checked; no Compose/desk UI test) |

## Pinned llama.cpp binaries (T21)

Hashed on the owner laptop from `C:\Dev\lifeos-models\llama` (PowerShell `Get-FileHash -Algorithm SHA256`).
Every `.dll` in the folder plus `llama-server.exe` is pinned (34 files, ~0.8 GB, hashed once per process and
re-hashed when any file's size or mtime changes). Key entries:

| File | Size | SHA-256 |
|---|---|---|
| `llama-server.exe` | 10240 | `489ac235aecb3e3778bc2d42dec27d9eb06079cffbd9471a3d20dc97dd68fae2` |
| `llama-server-impl.dll` | 10365440 | `31923b72b5b436294df62dc2804ece4bbffc30228166bc0cad6b9e3f63b6703c` |
| `llama-common.dll` | 8876032 | `953a9c36db72f4edc162a728ef9cb9b02da7d85bbb0d1b0eaeb031a552361ebb` |
| `llama.dll` | 4456960 | `626c7a7d36af55e49eafafa7027006d3acce3514330be559d9c49376d7251d8e` |
| `ggml.dll` | 78848 | `7e929a23a5c800668d81862aad853286cf23c828651bf8adfef38567c85fd3d7` |
| `ggml-base.dll` | 889344 | `71ece3f497486a5cd3c08893039b0ae44a8eae3833c157b7ef55e475ba3892c1` |
| `ggml-cuda.dll` | 218375168 | `7f85e5a725936d606d3057305ceb77cb0e1ffb8734c84ca7a36c08369598ae82` |
| `cudart64_13.dll` | 551024 | `16ab35d8150b6105b7e49da264d360db4ece090157ad48d226c1dc7254136008` |
| `cublas64_13.dll` | 55212656 | `db5a1d5a0ed0ef126e005fc7449d3584353aaeb8739a18d716fe74be1254a3da` |
| `cublasLt64_13.dll` | 499102832 | `ca478e1ea932f883ef4fc284f8f33d910079df4e77f9a2ec38d9b4387795f96f` |

The full list is `shared/src/desktopMain/resources/brain/llama-binaries.json`. whisper.cpp b5907 was already
pinned in `voice/voice-models.json` (`whisper-cli.exe` `5d6dfed3…74ab`). Piper is not installed and stays unpinned (refused).

Upgrading llama.cpp: re-hash the folder and replace `llama-binaries.json`; until then Desk refuses to start the
new build (`llama_binary_untrusted:hash_mismatch` / `foreign_dll`), which is the intended behaviour.

## Design notes

- **Key transport:** `--api-key` on argv would be visible to any process listing command lines, so the key is passed
  as `LLAMA_API_KEY` in the child's environment (the pinned build's `--help` lists `--api-key KEY (env: LLAMA_API_KEY)`).
  `LlamaServerManager.command()` strips any `--api-key*` from `extraArgs`.
- **Never attach:** the old `ServerStart.Attached` path is gone. Before launch a 300 ms loopback TCP connect probe
  checks the port; busy → `port_in_use_by_foreign_server`. Clients get the key only from `LlamaServerManager.apiKey()`,
  which is null unless the process we launched is alive, and they send nothing at all while it is null
  (`server_not_owned`), so a server that appears on the port later is never probed or fed prompts.
- **Brain tests:** the E2E tests (`BrainE2ETest`, `BrainToolsE2ETest`, `NightMindE2ETest`) now go through the real
  manager: `FakeLlamaServer.launchEnv()` fakes only the OS boundary (process launch arms the fake with the per-launch
  key from the child environment; port probe and binary hashing are seams), and the fake answers 401 without the key.
- **T16 watchdog:** one daemon `ScheduledExecutorService` thread per listener closes a socket whose handshake is not
  complete at the deadline; the slot (semaphore) is released when the connection thread exits.
- **Identity migration order:** wrap → `.tmp` + fsync → atomic rename → read back + unwrap + compare → zero-fill +
  fsync + delete plaintext. Crash before rename: plaintext is still the only copy. Crash after rename: the next start
  deletes the plaintext only if it equals the unwrapped identity (otherwise both are kept, `CONFLICT_KEPT_PLAINTEXT`).
- **Voice lock:** checks at begin, before and after recording, before STT, and before the commit; `onLocked()` cancels
  any live run (same path as Esc: nothing is committed before the commit gate; a commit already in progress finishes,
  as with Esc).

## Tests run

All targeted, `--max-workers=2`, after `wait-for-ram.ps1`. The full `check` was NOT run (the lead runs it serially).

| Command | Result |
|---|---|
| `:shared:desktopTest` with `LlamaServerManagerTest`, `LlamaBinaryVerifierTest`, `LlamaCppExecutorTest`, `LlamaCppEmbedderTest`, `BrainE2ETest`, `BrainToolsE2ETest`, `SyncServerLimitsTest`, `DeskToDeskSyncE2ETest`, `BackupIdentityStoreTest`, `VoiceSessionTest`, `NightMindE2ETest`, `DbKeyMigrationTest` | 60 tests: 58 passed, 2 failed in the first run (`LlamaServerManagerTest` had a test returning `Boolean`; `NightMindE2ETest` asked the brain after the night had stopped the server it launched, which is the new never-attach behaviour: the test now starts the brain again). Both fixed. |
| Rerun `:shared:desktopTest` `LlamaServerManagerTest` (7), `NightMindE2ETest` (1), `SyncServerLimitsTest` (5, after making the handshake deadline race-free), `DeskToDeskSyncE2ETest` (6) + `:desk:compileKotlin` | all passed, BUILD SUCCESSFUL |
| `LlamaBinaryVerifierTest.bundledPinsMatchTheOwnersInstalledLlamaFolderWhenPresent` (real `C:\Dev\lifeos-models\llama`) | VERIFIED, 34 files, 1021 ms cold hash |
| `verifyAuditGuards verifyWiring` | BUILD SUCCESSFUL (45 guard self-test fixtures pass) |
| Manual real llama-server check (pinned build, EmbeddingGemma on `127.0.0.1:18096`, GPU used 0 MiB before, key via `LLAMA_API_KEY` env, `--no-slots --no-webui`; stopped after) | `/health` 200 without key; `/v1/embeddings` 401 without key, 401 wrong key, 200 with key; `/slots` 501; `/props` 401 without key; `/` (web UI) 404 |

Not run: `:desk:test` (no desk test was changed), the Desk `--selftest` suites with the real chat model, a real DPAPI
round-trip of the backup identity (the DPAPI call path is the same `Crypt32Util` used by the H1 DB key).

## Hostile review

| Attack / failure | Result |
|---|---|
| Squatter on 18089 before Desk starts the brain | Start refused (`port_in_use_by_foreign_server`), nothing launched, no request sent. |
| Squatter binds after our probe, before llama-server binds | llama-server fails to bind and exits → `process_exited`; key dropped. If Windows let both bind, the squatter would see the Bearer key and prompts (residual, see T19). |
| Web page (DNS rebinding / CSRF) calls `/completion` or `/slots` | 401 without the key; `/slots` disabled; web UI disabled. `/health` and `/v1/models` stay public (no content). |
| Replaced `llama-server.exe`, `llama-server-impl.dll`, or a dropped `version.dll` side-load | Refused before launch (`hash_mismatch` / `size_mismatch` / `foreign_dll`). |
| Same-size same-mtime swap between hash and launch | Not caught (TOCTOU; attacker can already write the user's folders = X6/X8). |
| CUDA driver / MSVC runtime DLLs in System32 | Not pinned (OS components). |
| Key leaked in logs | Never logged; not in argv; `describe()`/status lines carry codes only. |
| LAN flood of the sync port | 5th concurrent socket closed at accept; idle/trickling sockets cut at 10 s; 4 KiB pre-auth frame cap. |
| LAN brute force / garbage handshakes from one IP | Backoff after 3 failures (5 s doubling to 5 min). Many source IPs can still occupy the 4 slots for 10 s each (accepted residual on a home LAN). |
| Backup identity file copied off the laptop | Only the DPAPI blob is on disk (CurrentUser scope); another Windows user / machine cannot unwrap it. Anyone running as the user can (X8). The recovery QR/paper copy (revealIdentity) is the cross-machine path. |
| Crash during identity migration | Both orderings tested; plaintext deleted only after a verified wrapped copy exists. |
| Plaintext remnants after delete | Zero-filled + fsync before delete (best effort; SSD wear-levelling and old backups of the profile may keep copies). |
| Voice while locked | Mic never opened; a recording in progress when the lock engages is dropped; commit refused if locked at the gate. |
| Lock engages during an in-flight commit | The commit (one atomic EventStore append) completes, as with Esc; speech is stopped. |
