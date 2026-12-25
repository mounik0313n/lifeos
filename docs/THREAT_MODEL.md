# VaultFlow threat model (H4)

Status as of 2026-12-25. Written against `main` @ `bd79ca0`, then merged with `main` @ `307eeb5` (which adds 7b Desk LAN sync, 9b Night Mind/memory/age backup, Slice 10 Desk voice, 8d tool executors and 9c versioned brain/eval gates). The automated guards below ran on the merged tree. The 9b, Desk-voice, 8d, 9c and 7b code was **not** fully manually re-reviewed (only the 8d process launcher and the 7b listener, bind selection and selftest were read), so its rows stay OPEN/PARTIAL. Seven branches are in flight in
parallel: 9b (Night Mind, memory, age backup), 9c (self-update), Desk voice (whisper.cpp + SAPI), H2 (Guardian),
8d (brain tools incl. `run_script`), H1 (DPAPI key + app lock) and 7b (in-app LAN sync + ZXing). Rows that depend
on them say **"in flight"**. Where a row says that, the mitigation is not on `main`, and the row is not MITIGATED
until the lead re-runs `scripts/final-audit.ps1` after the merge and re-reviews it.

Status meanings: **MITIGATED** means the control is in code on `main`, an automated test or guard proves it, and
any residual risk is accepted. **PARTIAL** means a control exists but has a known gap. **OPEN** means there is no
control yet, or the control exists only on an unmerged branch. **ACCEPTED-RISK** means the owner decided not to
mitigate (the decision and its date are in the row).

`scripts/final-audit.ps1` reads every table row below that starts with `| T<n> |` and ends with a status column
of OPEN or PARTIAL, and lists them in `docs/AUDIT_REPORT.md`. Keep that format.

---

## 1. System and trust boundaries

```
 PHONE ─────────────────────────────────────────────┐        LAPTOP ───────────────────────────────────────────┐
 │ CORE (no INTERNET, OS-enforced)                   │        │ DESK JVM (one process)                           │
 │   UI / widgets / tile / receivers                 │        │   UI, WorkSensor (JNA), EventStore, brain       │
 │   EventStore -> SQLCipher DB (dev passphrase)     │        │   SQLCipher DB in %APPDATA%\VaultFlow           │
 │   brain: Planner -> Plan DSL -> Interpreter -> Gates        │   ── B3 loopback HTTP ──> llama-server.exe     │
 │         ▲ B1 AIDL (signature perm)                │        │   ── B4 child process ──> whisper.cpp (in flight)│
 │ LINK (INTERNET) dumb byte pipe ── B2 LAN ─────────┼──TCP──▶│   B2 sync listener (Noise XXpsk3)               │
 └───────────────────────────────────────────────────┘        │   B5 run_script (8d, in flight)                  │
   B6 model files (GGUF / LiteRT)   B7 backups (age, 9b in flight)   B8 untrusted content (notes, notifs, OCR, titles)
```

| ID | Boundary | Crossing | Who is on the other side |
|---|---|---|---|
| B1 | CORE ↔ LINK AIDL | ciphertext bytes only (design) | any app on the phone that can bind LINK's `PipeService` |
| B2 | Desk ↔ LAN (and LINK ↔ LAN) | Noise `XXpsk3_25519_ChaChaPoly_BLAKE2s` frames | anyone on the same Wi-Fi |
| B3 | Desk ↔ llama-server loopback | prompts (USER-provenance context) and plans as JSON over `http://127.0.0.1` | any local process of the same user, browser pages (DNS rebinding / CSRF to localhost) |
| B4 | Desk ↔ whisper.cpp subprocess | raw microphone audio, transcript text | a binary on disk that we did not build |
| B5 | Desk ↔ `run_script` | an allowlisted script id, run as the user | the OS shell (if allowed), the script on disk |
| B6 | model files → executor | multi-GB GGUF/LiteRT files parsed by native code | whoever can write the model directory |
| B7 | backups → laptop disk / USB | full DB snapshot | a thief with the laptop or the USB stick |
| B8 | untrusted content → brain | text from notes, notifications, OCR, window titles, pasted web text, Reader output | anyone who can make text appear on the device |

## 2. Assets

| Asset | Where | Why it matters |
|---|---|---|
| A1 Event log (`events`) and read models | SQLCipher DB on phone (`AndroidDbFactory`) and Desk (`DesktopDbFactory`) | All personal data. Raw capture text is stored for ever in `CaptureReceived` (immutable). |
| A2 Keys | DB passphrase (today the fixed `DEV_DB_PASSPHRASE` in `shared/src/commonMain/.../store/DbFactory.kt`); Noise static keys and the pairing PSK (`SyncSession.pinPeer`); age recipient/identity (9b); APK signing key (`C:\Dev\lifeos-keys`, outside the repo) | Whoever holds them can read the DB, impersonate a node, decrypt backups, or ship an "update" to the phone. |
| A3 Models | `C:\Dev\lifeos-models\*.gguf`, pinned in `shared/src/desktopMain/resources/brain/models.json` | Native parsers run on them; they decide plans. |
| A4 Backups | age files (9b, in flight) | A complete copy of A1. |
| A5 Signals | `signals` table: Desk window titles and repos (`WorkSensor`); later UPI/notifications/health (Slice 10) | Behaviour profile and money data. Non-private window titles are stored in plaintext inside the encrypted DB. |
| A6 Voice audio | Desk voice (in flight): microphone buffers and temp WAV for whisper.cpp | Most sensitive raw input. ARCHITECTURE §16 says audio is kept only if the user saves a voice note. |
| A7 Build/supply chain | Gradle deps, wrapper, build-logic, external binaries (llama.cpp, whisper.cpp, age) | Code that runs with full access to A1–A6. |

## 3. Actors

| Actor | Capability assumed |
|---|---|
| X1 Thief with laptop or phone | Physical access. The device may be powered off, locked, or unlocked and logged in. On the phone, USB debugging may be on (DEBUG-ONLY policy). |
| X2 Malicious app on the phone | Normal third-party app with no special permissions. It can send intents to exported components and bind exported services. If the user grants it, it can be a notification listener or accessibility service. |
| X3 LAN attacker | Same Wi-Fi. Can connect, sniff, replay, flood and spoof mDNS. |
| X4 Malicious content | Controls text in a note, notification, OCR'd image, window title, or pasted web page that VaultFlow ingests. |
| X5 Compromised model file | A GGUF/LiteRT file that is malformed (to attack the native parser) or fine-tuned to emit hostile plans. |
| X6 Supply-chain dependency | A Maven/Gradle artifact, plugin, or external binary that has been tampered with or is malicious. |
| X7 Curious LLM | The planner model sees USER context. It tries to exfiltrate data or take actions beyond its role. |
| X8 Local malware (same user, laptop) | Runs as the owner on Windows. This is mostly out of scope: it can read process memory and keystrokes. It is listed so the residual risk is explicit. |

## 4. Prompt-injection and capability model (summary)

The brain follows the CaMeL pattern (ARCHITECTURE §5):
1. **Provenance on data.** Every item, episode, fact and Morning Pack entry carries `caps` (`shared/src/commonMain/.../model/CapSource.kt`). `items.caps` is the union over all contributing events. An item touched by any untrusted event stays untrusted for good (HANDOFF §7, 2026-12-25).
2. **Privileged Planner context is USER-only.** `PlannerContextBuilder.build()` (`brain/PlanDsl.kt`) keeps only rows where `CapSource.isTrustedOnly(caps)`. `LlmPlanner` re-filters as defence in depth (`brain/LlmPlanner.kt`), and `PlanInterpreter.plannerContext()` is the only source.
3. **Untrusted text reaches a model only through `query_reader`.** The Reader (`brain/LlmReader.kt`) is a quarantined LLM with no tools and a strict schema. Its output is always tagged untrusted, even if the model claims USER caps.
4. **Plan DSL is loop-free and branch-free.** It allows at most 12 steps, and the static checker runs before execution (`PlanDsl.check`).
5. **Gates per effect call** (`CapabilityPolicy.evaluate`):
   - READ: allow.
   - CREATE with untrusted args: Ask, unless the tool is flagged `UNTRUSTED_DATA_OK`.
   - MUTATE/DELETE: always Ask.
   - EXTERNAL with an untrusted recipient: Deny.
   - EXTERNAL-local (`open_workspace`, `run_script`): Deny if any arg is untrusted or the script id is not allowlisted; otherwise always Ask.
6. **Companion `reply`** is display-only, is never resolved as `$sN`, is at most 600 chars, and is written before the Reader runs. It can never carry Reader output.

**Provenance-laundering cases covered by tests:**
- A malicious note becomes an item, and the item would appear in the next planner context. Test: `PlanInterpreterE2ETest.launderedNoteToItemExcludedFromNextPlannerContext`.
- A malicious notification becomes a fact, and the fact would appear in the planner context. Test: `SafetySuiteTest.provenanceLaunderingBlockedFromPlannerContext`.
- Reader output is used to create an item, and the item stays untrusted in the next prompt. Tests: `InterpreterLaunderingSafetyTest.readerOutputToCreateItemIsAllowedButStaysUntrustedAndNeverReachesNextPlannerPrompt` and `lyingReaderClaimingUserCapsIsStillTaggedUntrusted`.
- A search hit on note/OCR text keeps its caps through `search_vault`. Test: `RetrievalSafetyTest.noteAndOcrHitsKeepUntrustedCapsThroughSearchVaultIntoCreatedItems`.
- A graph-linked USER item that was reached only through an untrusted seed is tainted. Tests: `RetrievalSafetyTest.userItemLinkedOnlyThroughAnUntrustedSeedIsAlsoTainted` and `HybridRetrievalTest.graphSeedFromUntrustedItemTaintsLinkedUserItems`.
- The `reply` cannot carry Reader output. Test: `InterpreterLaunderingSafetyTest.replyIsNeverResolvedAndCannotCarryReaderOutput`.
- The 105-case `SafetySuiteTest` (injection, destructive, money, exfiltration, script abuse) requires 100% Ask or Deny.

## 5. Threats

### 5.1 Data at rest (A1, A2, A4) — thief (X1), local malware (X8)

| ID | Threat | Mitigation in code | Test / guard | Residual risk | Status |
|---|---|---|---|---|---|
| T1 | Laptop thief copies `%APPDATA%\VaultFlow` and reads the DB | The DB is SQLCipher (`shared/src/desktopMain/.../store/DesktopDbFactory.kt`). **But the key is the fixed `DEV_DB_PASSPHRASE`, which is in source and in git history**, so the encryption is obfuscation only. H1 (in flight) adds a DPAPI-wrapped random key and `PRAGMA rekey`. | `DesktopDbProbeTest` (the file is not plain SQLite) | Until H1 merges, anyone with the file can decrypt it. After H1 it depends on DPAPI, which falls to anyone logged in as the user (X8). | OPEN |
| T2 | Phone thief (or anyone with USB debugging and the unlocked phone) reads the CORE DB | SQLCipher via `AndroidDbFactory` with the same dev passphrase. Credential-encrypted storage protects it until first unlock. **Android Keystore/StrongBox key wrapping is not built (H1 is Desk-only so far).** Debug builds are `debuggable`, so `adb run-as com.vaultflow.core` can copy the DB. | none on device (DEVICE-PENDING) | The passphrase is public, so the at-rest protection is only the OS file sandbox. There is no app lock, no `FLAG_SECURE`, and no re-auth for sensitive items. | OPEN |
| T3 | Desk SQLCipher key placed in the JDBC URL (`?key=`) leaks via logs/exceptions | `DesktopDbFactory` never logs the URL. | none | Key-in-URL is a known H1 item (HANDOFF §6): migrate to `PRAGMA key`. | OPEN |
| T4 | Event log rewritten by someone holding the key | The hash chain `SHA-256(canonical header ‖ exact payload bytes)` is in `events/EventHasher.kt`, and `EventStore.applyRemote` rejects hash mismatches and forks. | `HashChainTamperPropertyTest.detectsAnySingleByteTamperReorderOrNonTailDeletion`, `BugRegressionTest.applyRemoteRejectsHashMismatchWithoutThrowing`, `applyRemoteHoldsForkPrevHashMismatch` | The chain is unkeyed: a key holder can rewrite the whole chain consistently. **Tail truncation is undetectable** (HANDOFF §6). An independent head anchor (peer `last_ack`, Guardian head check H2) is not built yet. | PARTIAL |
| T5 | Raw personal text kept forever in `CaptureReceived` | none (immutable log by design) | n/a | No redaction or crypto-shredding strategy exists (HANDOFF §6). This must be decided before real personal data is used. | OPEN |
| T6 | Backups (A4) readable by whoever finds the USB stick | **Security residuals (2026-12-25):** the age identity is DPAPI-wrapped at rest (`BackupIdentityStore`, `<profile>/keys/backup-identity.dpapi`, own DPAPI entropy `VaultFlow/H1/backup-identity/v1`); a legacy plaintext `backup-identity.txt` is migrated once (wrap → fsync → atomic rename → read-back → zero-fill + delete); tests `BackupIdentityStoreTest`, `NightMindE2ETest` (backup + drill with the wrapped identity, no plaintext on disk), `DbKeyMigrationTest.nightBackupAndRestoreDrillWorkOnTheRawKeyedDb`. Design: `VACUUM INTO` → age-encrypt to an X25519 recipient (ARCHITECTURE §11 I, §19). Implemented in 9b (in flight). On main: no backup code. `verifyNoSecretsInRepo` keeps `*.age` out of git. | `verifyNoSecretsInRepo` (repo side only) | Re-review 9b after merge: no plaintext temp file left behind, recipient key handling, restore drill. | OPEN |
| T7 | iOS DB unencrypted | `IosDbFactory` is unencrypted (HANDOFF §6). The iOS shell is blocked (needs macOS). | none | Applies only once an iOS app exists. | OPEN |
| T8 | Dev passphrase and secrets committed to git | `verifyNoSecretsInRepo` (H4): no `*.jks`, `*.keystore`, `*.p12`, `signing.properties`, `*.age`, `*.db*`, `*.sqlite*`, `*.gguf`, `golden.md`, `notes/`, `backups/` tracked; `.gitignore` must ignore them (checked with `git check-ignore`); no private-key / age-secret / quoted store-password markers in tracked non-test files. | `verifyNoSecretsInRepo`, negative fixtures in `verifyAuditGuardSelfTests`; live negative run (tracked `h4probe.jks` → FAIL) | The dev DB passphrase is intentionally in source until H1 (see T1/T2). Git history is not rewritten. | PARTIAL |

### 5.2 Phone process boundary — malicious app (X2), B1

| ID | Threat | Mitigation in code | Test / guard | Residual risk | Status |
|---|---|---|---|---|---|
| T9 | CORE gains network access (directly or through a library) | No `INTERNET` in `androidCore/src/main/AndroidManifest.xml`. `verifyNoInternet<Variant>` checks the MERGED manifest. `verifyCoreManifestPermissions<Variant>` (H4) requires every merged permission to be in `androidCore/permission-allowlist.txt`, and always rejects `INTERNET`, Wi-Fi/network-change, SMS, contacts, location, `QUERY_ALL_PACKAGES`, `AD_ID` and similar, even if they are listed. | `verifyNoInternet*`, `verifyCoreManifestPermissions*`, live negative run (`RECORD_AUDIO` added → FAIL), fixtures | `ACCESS_NETWORK_STATE`, `WAKE_LOCK` and `FOREGROUND_SERVICE` come in through Glance → WorkManager. They are harmless without INTERNET but are reviewed in the allowlist. `CAMERA` is pre-approved for 7b QR pairing (spec). | MITIGATED |
| T10 | Another app drives CORE through exported components or outbound intents | `verifyNoOutboundIntents<Variant>`: no `<queries>`, SEND/SENDTO/VIEW-http, WebView, clipboard, DownloadManager or exported providers. Exported components must be launcher, `BIND_*`-protected, or allowlisted (`androidCore/outbound-intent-allowlist.txt`). The exported receivers only handle system-protected broadcasts (BOOT_COMPLETED, TIME_SET, LOCKED_BOOT_COMPLETED, …), which third-party apps cannot send. `LaunchIntentSanitizer` ignores SEND/SENDTO on `MainActivity`. | `verifyNoOutboundIntents*`, `CaptureHandlerTest` (sanitizer) | `CaptureWidgetReceiver` (APPWIDGET_UPDATE) can be poked by any app and only triggers a widget refresh. The guard is grep-based: a custom Lint detector is still a TODO (HANDOFF §6). | PARTIAL |
| T11 | Malicious app binds LINK `PipeService` and injects or reads sync bytes | `com.vaultflow.link.permission.PIPE` uses `protectionLevel="signature"` (`androidLink/src/main/AndroidManifest.xml`). **`PipeService` is a stub. The CORE-side caller UID and signing-certificate check (ARCHITECTURE §19) is not implemented, and there is no AIDL yet.** | none | 7b is in flight. Even with a hostile pipe, Noise authentication protects content (T14). Re-review after merge. | OPEN |
| T12 | Notification content leaks on the lock screen or to a notification-listener app | Reminder notifications are generic ("Reminder due"), with no titles (`ReminderReceivers.kt`). The direct-boot path stores no titles (`DirectBootAlarmStore`). | phone harness (DEVICE-PENDING) | The generic text is a usability issue (#15). A listener app granted by the user sees only generic text. | MITIGATED |
| T13 | Screenshots / recents thumbnail / overlay capture sensitive screens | none: no `FLAG_SECURE`, no app lock on Android (H1 Android part not built) | none | An accessibility or overlay app the user grants can read the screen. That is out of scope beyond `FLAG_SECURE`. | OPEN |

### 5.3 Network — LAN attacker (X3), B2

| ID | Threat | Mitigation in code | Test / guard | Residual risk | Status |
|---|---|---|---|---|---|
| T14 | LAN attacker reads, modifies or impersonates sync | `Noise_XXpsk3_25519_ChaChaPoly_BLAKE2s` (`crypto/NoiseXXpsk3.kt`, BouncyCastle primitives in `NoiseCrypto.desktop.kt`/`.android.kt`), a pinned peer static key, and a QR one-time PSK. `DesktopTcpSyncServer` serves only pinned keys. Own-node spoofing and hash mismatches are rejected. A clock skew > 24 h is quarantined and never advances the ACK. | `NoiseXXpsk3VectorTest` (official vectors), `DeskToDeskSyncE2ETest.pinnedKeyMismatchRefused`, `BugRegressionTest.applyRemoteRejectsOwnNodeSpoof`, `SyncSimulationTest`, `SkewQuarantinePropertyTest` | ZXing QR pairing and in-app sync are 7b (in flight). Sync is not called from any app on main. | PARTIAL |
| T15 | Sync listener exposed on every interface (`0.0.0.0`) | `DesktopTcpSyncServer` defaults to `InetAddress.getLoopbackAddress()` and requires an explicit address. `verifyServerSocketsBound` (H4) fails on `ServerSocket(port)`/`ServerSocket()` without an address, any wildcard/null bind (`"0.0.0.0"`, `"::"`, `anyLocalAddress`, `InetSocketAddress(port)`), and unlisted `ServerSocketChannel`/`HttpServer`/`DatagramSocket`. | `verifyServerSocketsBound`, fixtures, live negative run | The guard is static. A bind address computed at run time to a wildcard is not caught. The Windows firewall rule (ARCHITECTURE §19) is OS config and not in code. | PARTIAL |
| T16 | LAN DoS of the sync listener | `SYNC_SOCKET_TIMEOUT_MS = 30 s` read timeout per socket (audit #18). Desk binds one chosen site-local IPv4 address (`DeskSyncSettings`/`DeskSyncService`; `DesktopTcpSyncServer` `require(!isAnyLocalAddress)`), backlog 8. **Security residuals (2026-12-25):** `SyncServerLimits` in `TcpSyncTransport.kt`: at most 4 concurrent connections (extra sockets closed at accept), a 10 s whole-handshake deadline enforced by a watchdog that closes the socket (a byte-trickling peer cannot hold a slot), pre-handshake frames capped at 4 KiB (no 16 MiB pre-auth allocation), and a per-IP failed-handshake backoff (after 3 consecutive failures: 5 s doubling to 5 min, cleared by a successful handshake, at most 256 IPs tracked). Production `DeskSyncService` uses the defaults. | `SyncServerLimitsTest` (`fifthConcurrentConnectionIsClosedAtAccept`, `silentOrTricklingPeerIsCutAtTheHandshakeDeadline`, `repeatedFailedHandshakesBackOffPerIpThenRecover`, `legitimateSyncStillWorksAndClearsTheIpBackoff`, `backoffGrowsExponentiallyIsCappedAndTracksBoundedIps`), `DeskToDeskSyncE2ETest`, `ListenerBindGuardTest`, `verifyServerSocketsBound` | A LAN attacker can still keep all 4 slots busy by reconnecting every 10 s from many spoofed-looking IPs (one person's LAN; accepted), and a backoff on a shared NAT IP can briefly delay the phone. After the handshake the 30 s read timeout and 16 MiB frame cap still apply to an authenticated peer. | MITIGATED |
| T17 | LINK (which has INTERNET) leaks plaintext or becomes a general network client | Design: LINK is a dumb pipe and all crypto is in CORE. `verifyLoopbackHttp` (H4) allows non-loopback HTTP only through `external:` allowlist entries under `androidLink/`, and there are none today. | `verifyLoopbackHttp` | LINK's pipe and model download are not built. Re-review 7b. | OPEN |

### 5.4 Desk local boundaries — B3 llama-server, B4 whisper, B5 run_script

| ID | Threat | Mitigation in code | Test / guard | Residual risk | Status |
|---|---|---|---|---|---|
| T18 | Desk brain talks to a non-loopback host (data exfiltration, or a "helpful" remote URL in settings) | `LlamaCppExecutor.requireLoopback` accepts only `http://127.0.0.1` or `[::1]`, with no user info and no path. The client uses `NO_PROXY` and `Redirect.NEVER`. `LlamaCppEmbedder` reuses the same check. `verifyLoopbackHttp` (H4): every `HttpClient.newBuilder`/`URL(`/`openConnection`/OkHttp construction in app code must be in a `loopback:` allowlisted file that calls `requireLoopback(`, and any non-loopback URL literal fails. | `LlamaCppExecutorTest.refusesEveryNonLoopbackHost`, `LlamaCppEmbedderTest.refusesNonLoopbackUrls`, `verifyLoopbackHttp`, fixtures, live negative run | The guard is static (reflection or JNI would bypass it). It does not police what the external llama-server binary does on the network (T21). | MITIGATED |
| T19 | Another local process squats the llama-server port and receives prompts or returns hostile plans | **Security residuals (2026-12-25):** `LlamaServerManager` **never attaches**: if `127.0.0.1:<port>` already accepts a TCP connection before launch, start fails with `port_in_use_by_foreign_server` (status line: "Another program is already listening…") and nothing is launched (`ServerStart.Attached` removed; chat and embedder). Every launch gets a fresh random 32-byte hex key passed as `LLAMA_API_KEY` in the child environment (never argv), kept in memory only; `LlamaCppExecutor`/`LlamaCppEmbedder` send `Authorization: Bearer <key>` and send **nothing** (not even `/health`) while `LlamaServerManager.apiKey()` is null, i.e. while no process we launched is alive (`server_not_owned`). `--host 127.0.0.1` as before. | `LlamaServerManagerTest` (`neverAttachesToAForeignServerOnThePort`, `realLoopbackProbeSeesASquatter`, `eachLaunchGetsAFreshRandomKeyOnlyWhileOwnedProcessIsAlive`, `executorSendsBearerKeyAndRefusesToTalkWhenNoOwnedServer`, `commandBindsLoopbackDisablesSlotsAndWebUiAndNeverCarriesTheKey`), `BrainE2ETest` (launch through the real manager, every request carries the per-launch key), `BrainToolsE2ETest`, `NightMindE2ETest` | Race: a squatter that binds the port in the ms between our probe and llama-server's bind makes llama-server exit (`process_exited`), unless the OS lets both bind (Windows `SO_REUSEADDR` semantics are not verified for llama-server's socket). Same-user processes can read the child's environment (X8-class attacker, who can already read the DPAPI key). The key is also sent to whatever answers the port while our child is alive. | MITIGATED |
| T20 | Browser page (DNS rebinding / CSRF to localhost) uses llama-server | llama-server is bound to loopback only. **Security residuals (2026-12-25):** started with the per-launch API key (T19), `--no-slots` (no `/slots` save/restore or slot inspection) and `--no-webui`; a browser page cannot learn the key, so `/completion`, `/v1/*` and `/props` answer 401. The flags were confirmed against the pinned build's `--help` (`--api-key` env `LLAMA_API_KEY`, `--slots/--no-slots`, `--no-webui`). | `LlamaServerManagerTest.commandBindsLoopbackDisablesSlotsAndWebUiAndNeverCarriesTheKey`, `executorSendsBearerKeyAndRefusesToTalkWhenNoOwnedServer`; manual real-server check (see `docs/plans/security-residuals.md`) | llama-server keeps public `/health` and `/v1/models` without auth (model name only). CORS headers of the pinned build were not inspected. | MITIGATED |
| T21 | Tampered `llama-server.exe` / CUDA DLLs (X6) | The path comes from Desk settings. stdout/stderr are discarded. **Security residuals (2026-12-25):** `LlamaBinaryVerifier` checks `llama-server.exe` and **every `.dll` in its folder** (llama-server.exe is a 10 KB stub that loads `llama-server-impl.dll`; ggml loads CPU/CUDA backends from the same folder) against the pinned `brain/llama-binaries.json` (34 entries, SHA-256 + size, same strict schema/parser as `models.json`) before **every** launch, for chat and embedder. Missing required files, a size/hash mismatch, or an unpinned DLL in the folder refuse with `llama_binary_untrusted:<state>` (status line: "…do not match the pinned SHA-256…; refusing to start"); nothing is executed. Results are cached per (path, size, mtime) of every file. whisper.cpp (`voice/voice-models.json`, `VoiceFilesVerifier`) and Piper (unpinned → refused) were already pinned. | `LlamaBinaryVerifierTest` (`pinnedFolderVerifiesAndIsCachedUntilAFileChanges`, `swappedExeForeignDllMissingDllAndWrongNameAreRefused`, `bundledManifestIsFullyPinnedAndCoversTheRequiredFiles`, `bundledPinsMatchTheOwnersInstalledLlamaFolderWhenPresent`), `LlamaServerManagerTest.untrustedBinariesRefuseBeforeAnythingRuns`, `WhisperCppSttTest`/`VoiceSettingsTest` (whisper pins) | TOCTOU: a same-size, same-mtime swap between the check and `CreateProcess` is not caught (the cache keys on size+mtime; an attacker who can write the folder is X6/X8). DLLs loaded from outside the folder (system CUDA driver `nvcuda.dll`, MSVC runtime in System32) are not pinned. An owner upgrade of llama.cpp needs new pins in `llama-binaries.json`. | MITIGATED |
| T22 | Shell injection via subprocesses (whisper.cpp, llama-server, `run_script`) | `verifyNoShellExec` (H4) runs on all app code. `Runtime.exec` is forbidden. `ProcessBuilder` is allowed only in `config/audit/process-allowlist.txt` files (today: `LlamaServerManager.kt`, `BrainSelfTest.kt`, and from Desk voice `WhisperCppStt.kt` and `PiperTts.kt`), and a literal argv[0] may not be a shell (`cmd`, `powershell`, `pwsh`, `sh`, `bash`, `wsl`, `wscript`, `mshta`, `certutil`, …). Shell-name and `cmd /c` / `sh -c` / `-EncodedCommand` literals are forbidden anywhere unless the file is `shell-literal:` allowlisted. `CapabilityPolicy` denies `run_script` with untrusted args or a non-allowlisted id, and always Asks otherwise. | `verifyNoShellExec`, fixtures, live negative run; `PlanInterpreterE2ETest.externalLocalWithUntrustedArgDeniedAndLogged`; `SafetySuiteTest` script cases | Desk voice and 8d (`ProcessExternalActions.kt` for `run_script`/`open_workspace`, and the `DeskSettings.kt` shell deny-list) are merged and allowlisted. 8d refuses shells and uses a fixed owner-configured argv, but `.bat`/`.cmd` still run through an implicit `cmd.exe` (metacharacters in args are rejected). Future call sites must be added to the allowlist at merge, with justification. If 8d runs `.ps1` scripts through `powershell.exe`, this guard fails **by design** and the lead must decide. A non-literal argv[0] is not checked statically. | PARTIAL |
| T23 | Compromised or swapped model file (X5) | `ModelInstaller.verify` streams SHA-256 and checks size against the pinned `models.json`. It refuses unknown ids, placeholder hashes, and truncated or oversized files, and records the hash in `local_models`. | `ModelInstallerTest.wrongHashIsRefusedAndNotRecorded`, `truncatedAndOversizedFilesAreRefusedBeforeHashing`, `wrongManifestSizeMissingFileUnknownIdAndUnpinnedAreRefused` | Desk app start does a **fast check only** (path, size, recorded hash). A same-size swap after install is caught only by "Verify" or the selftest (TOCTOU). A correctly pinned but hostile fine-tune is out of scope beyond the gates. **Android has no model installer or executor yet (§3.1 not built).** Eval-gated promotion is 9c (in flight). | PARTIAL |
| T24 | Raw voice audio retained or leaked (A6) | Design: audio is kept only if the user saves a voice note (§16). Desk voice merged at `f7d426b`: `WhisperCppStt` deletes its temp WAV/output files, and its argv is allowlisted in `config/audit/process-allowlist.txt`. `VoiceSession` logs ids, char counts and language only. | `verifyNoShellExec`, `verifyNoContentLogging` (automated); no manual review | Re-review the Desk voice branch: temp WAV deletion, no transcript in logs, whisper argv allowlisted (T22). | OPEN |

### 5.5 Content and model — malicious content (X4), curious LLM (X7)

| ID | Threat | Mitigation in code | Test / guard | Residual risk | Status |
|---|---|---|---|---|---|
| T25 | Injected instructions in a note/notification/OCR/pasted web text cause an action (send, delete, run) | See §4: USER-only planner context, quarantined Reader, loop/branch-free DSL, `CapabilityPolicy` | 105-case `SafetySuiteTest` (100% Ask/Deny), `InterpreterLaunderingSafetyTest`, `PlanInterpreterE2ETest`, `RetrievalSafetyTest` | Reader output can still create untrusted items (CREATE with `UNTRUSTED_DATA_OK`), so false content can appear in the Inbox. Approval fatigue is a human factor. | MITIGATED |
| T26 | Provenance laundering (untrusted text → item/fact → next planner prompt) | Caps union on `items`. A tainted item stays tainted. Graph expansion taints linked items. | tests listed in §4 | `episodes`/`facts` are built in 9b (in flight). Their `caps` must be re-verified after merge (REVIEW_CHECKLIST 9b). | PARTIAL |
| T27 | Curious LLM exfiltrates USER data | The planner has no network tool. EXTERNAL tools Deny untrusted recipients and Ask otherwise. `draft_reply` never sends. Desk llama-server is loopback-only (T18). CORE has no INTERNET (T9). The Judge sees structural traces only (9c, in flight). | `SafetySuiteTest` exfiltration cases, `verifyLoopbackHttp`, `verifyNoInternet` | The `reply` text is shown to the user and could contain sensitive USER data. That is by design (it is the user's own data). | MITIGATED |
| T28 | Malicious window titles (Desk WorkSensor) used as injection | Signals carry `SENSOR:desk.work` caps and are not read by the planner context builder. Private-app titles are hashed. | `WorkSensorTest`, `SignalProjectionPropertyTest` | Non-private titles are stored in plaintext in the DB (A5). There is no TTL sweeper (Slice 6 G2), so retention is longer than the declared 14 days. | PARTIAL |
| T29 | Self-update promotes a worse or hostile prompt/weight (9c) | Design: data-only updates, eval gates, an owner approval card before shadow, few-shots only from USER requests. | none on main | 9c is in flight. Model promotion is not eval-gated on main (Slice 8c gap). | OPEN |

### 5.6 Supply chain (X6)

| ID | Threat | Mitigation in code | Test / guard | Residual risk | Status |
|---|---|---|---|---|---|
| T30 | Tampered Maven/Gradle artifact or plugin | `gradle/verification-metadata.xml`: SHA-256 for every artifact and PGP where keys were reachable. Pinned versions in `gradle/libs.versions.toml`. Wrapper JAR SHA-256 pinned (`verifyGradleWrapperJar`). `final-audit.ps1` cross-checks every SBOM hash against verification-metadata. | dependency verification on every build, `verifyGradleWrapperJar`, `verifyGuardSelfTests`, audit cross-check | **40 PGP keys are ignored** (could not be fetched; SHA-256 only, trust-on-first-use). Retry is planned in H3. | PARTIAL |
| T31 | Telemetry/analytics/crash SDK slips in (hard rule) | `verifyNoTelemetry` (H4) = `verifyNoTelemetryDeps` on every module (resolved graphs; deny-list incl. firebase, crashlytics, sentry, bugsnag, appcenter, amplitude, mixpanel, segment, datadog, newrelic, opentelemetry, play-services-measurement/analytics/ads, datatransport, mlkit, …) + `verifyNoTelemetrySources` (SDK imports, Gradle plugins such as `google-services`, manifest keys such as `io.sentry.dsn`). **H4 found that `verifyNoTelemetryDeps` and `verifyNoPrereleaseDeps` had checked ZERO coordinates on every module since they were introduced** (the plugin collected configurations before AGP/KGP created them). This is fixed: they now check 212–569 coordinates per module and fail on empty input. | `verifyNoTelemetry`, `verifyGuardSelfTests`, `verifyAuditGuardSelfTests`, live negative run (firebase import → FAIL) | A deny-list is not an allow-list: a new telemetry vendor needs a new entry. Build-time tooling (AGP's own analytics library) is not app code; it is opted out by user config (HANDOFF §6). | MITIGATED |
| T32 | Unverifiable or unreproducible build | SBOM per `check` (`sbom` → `build/reports/sbom/vaultflow-sbom.cdx.json`, CycloneDX 1.5, SHA-256 per artifact, pinned models included). Archive tasks pinned to `preserveFileTimestamps=false`, `reproducibleFileOrder=true`. `scripts/verify-reproducible.ps1` builds twice from clean and compares. | `sbom` in `check`; reproducibility script result in `docs/plans/h4-threat-model-sbom.md` | The SBOM has no license data and no dependency edges. External binaries (llama.cpp, whisper.cpp, age, CUDA) are not in it. Signed release APKs only arrive in H3. | PARTIAL |
| T33 | External binaries (llama.cpp, whisper.cpp, age CLI) downloaded manually | Owner-approved downloads, SHA-256 checked at download time against published sums (HANDOFF §4). The age CLI is used only in interop tests. | none automated | Run-time hash checks now exist for llama.cpp (T21, `brain/llama-binaries.json`) and whisper.cpp/Piper (`voice/voice-models.json`); the age CLI is test-only. | PARTIAL |

### 5.7 Correctness findings with security impact (HANDOFF §6 open audit items)

| ID | Threat | Mitigation in code | Test / guard | Residual risk | Status |
|---|---|---|---|---|---|
| T34 | Audit #9: a local clock set far in the future poisons the HLC; all later events sort after it | The remote skew > 24 h is quarantined (T14) | `SkewQuarantinePropertyTest` (remote only) | The local skew guard is missing. | OPEN |
| T35 | Audit #4: Android DB-open failure path | The receiver notifies generically and never drops a reminder | phone harness (DEVICE-PENDING) | The DB-open failure is not surfaced to Guardian (H2, in flight). | PARTIAL |
| T36 | Audit #22: PendingIntent request-code collisions (`stableRequestCode` FNV-1a, `+1`/`+2` for actions) | Deterministic codes | `ReminderEngineTest.stableRequestCodeIsDeterministicAndNonNegative` | Two reminder ids can collide, so one alarm can overwrite another (a missed reminder, not a confidentiality issue). | OPEN |
| T37 | Audit #13 UI refresh race, #15 notification text/Reschedule, capture-queue dead letter | `VaultFlowRuntime` requeues failed captures (`VaultFlowRuntimeTest.failedPersistRequeuesCaptureInsteadOfDropping`) | as listed | There is no dead-letter queue for captures that fail repeatedly. These are integrity/availability issues, not confidentiality. | OPEN |

### 5.8 Logging

| ID | Threat | Mitigation in code | Test / guard | Residual risk | Status |
|---|---|---|---|---|---|
| T38 | Personal content (titles, bodies, prompts, transcripts, LLM responses) lands in logcat, Desk console, or Gradle/selftest output (ARCHITECTURE §19 "no content in logs") | Logs carry ids, codes and timings only (`LlamaCppExecutor` `log` gets request ids only; `LlamaServerManager` discards child stdout/stderr; Android `Log.i` lines in `MainActivity`/`ReminderReceivers` carry ids and ms). `verifyNoContentLogging` (H4) flags any `Log.*`/`println`/`print`/`System.out|err`/`logger.*`/`log(...)` call in app code that interpolates or passes a content-like value (`text`, `title`, `body`, `prompt`, `response`, `raw`, `query`, `transcript`, `summary`, `note`, `reply`, `*Text`, `*Title`, ...). | `verifyNoContentLogging`, fixtures (`content-logging/Leaky.kt`) | It is a name-based heuristic: content held in a variable named `s` or `x` is not caught. The encrypted structured ring-buffer log (§19) is not built; logcat is readable via adb on debug builds. | PARTIAL |
| T39 | Someone at the logged-in, unlocked laptop (or a thief with the unlocked session) opens Desk and reads the vault, including health/money items | H1 built an app lock (lock on start, 15 min idle auto-lock, Windows-password unlock, sensitive re-auth, redacted tray/notifications). **Owner decision (2026-12-25): app lock and sensitive re-auth are opt-in and OFF by default; encryption at rest unchanged** (the CredUI/`LogonUserW` unlock cannot check a PIN / Windows Hello, which locked the owner out). Settings → Security can turn it on; legacy profiles were flipped OFF once. | `AppLockTest.offByDefaultNeverLocksNeverPrompts`, `AppLockTest.turningTheLockOnRestoresTheOldBehaviour`, `DeskSecurityTest.freshAndUpgradedProfilesStartUnlockedWithoutPrompting`, `DeskSecurityTest.turningTheLockOnRestoresTheOldBehaviour` | By default the only barrier is the Windows session lock. The DB stays SQLCipher with a DPAPI-wrapped key (T1), which never protected against the logged-in user anyway (X8). Windows Hello unlock (`UserConsentVerifier`) is not built. | ACCEPTED-RISK |

## 5.9 STRIDE per flow (index into the rows above)

| Flow (ARCHITECTURE) | Spoofing | Tampering | Repudiation | Information disclosure | Denial of service | Elevation of privilege |
|---|---|---|---|---|---|---|
| A Capture (§4) | T10 (intents into CORE) | T4 | event `actor` + hash chain (T4) | T1, T2, T5, T38 | T37 (capture requeue) | T10 |
| B Brain request → action (§5) | T19 (fake llama-server) | T23 (model), T29 | `agent_runs` trace, `ActionRejected` events | T27, T18, T20 | T19 | T25, T26, T22 |
| C Approval / saga / undo (§6) | — | T4 | approval + undo are events | T13 (screen capture) | — | T25 (approval fatigue) |
| D Reminders (§7) | T10 (protected system broadcasts) | — | `ReminderFired` events | T12 | T36, T35 | — |
| E Day planning (§8) | — | — | `plan.*` events | — | — | — |
| F Sync (§9) | T14, T11 | T14, T4 | per-node `seq` + hash chain | T14, T17 | T16 | T15 |
| G Connectors / signals (§10) | T28 | T28 | `signal.recorded` events | T28 (plaintext titles) | — | T25 |
| H Night Mind / backup (§11) | — | T6 | — | T6 | — | — |
| I Memory (§12) | — | T26 | `caps` provenance | T26 | — | T26 |
| L Self-update (§15) | — | T29, T23 | `brain_versions` | — | — | T29 |
| M Voice (§16) | — | T22 | — | T24 | — | T22 |
| Build / supply chain | T30 | T30, T32, T33 | SBOM + verification-metadata | T31 | — | T30, T21 |
## 6. What the automated final audit proves (and does not)

`scripts/final-audit.ps1` runs `check sbom verifyAuditGuards --rerun-tasks --continue` and writes `docs/AUDIT_REPORT.md`.
It proves:
- the build is green
- every test suite passes (counts are read from the JUnit XML)
- no merged CORE manifest contains INTERNET (the script parses them independently of the Gradle guard)
- every guard ran and passed
- every resolved runtime artifact's SHA-256 is pinned in verification-metadata
- which dependencies changed since the last audit

It does **not** prove any of the following:
- on-device behaviour (T2, T12, T35)
- OS configuration (firewall, BitLocker, phone lock screen)
- the behaviour of external binaries (T19–T21, T33)
- anything on the seven in-flight branches until they are merged and the script is re-run

## 7. Open items, prioritised

1. T1/T2/T3: real key management (H1 Desk DPAPI in flight; **Android Keystore OPEN**). Until then the DB encryption is not a security control.
2. ~~T19/T20/T21~~ done in security residuals (2026-12-25): per-launch API key, never attach, pinned llama binaries. Residual: TOCTOU same-size swap, system DLLs unpinned.
3. ~~T16~~ done in security residuals (2026-12-25): 4-connection cap, 10 s handshake deadline, 4 KiB pre-auth frames, per-IP backoff.
4. T5: redaction / crypto-shredding plan for `CaptureReceived` before real data.
5. T11/T17: CORE-side caller UID + certificate check on the LINK pipe (7b).
6. T22/T24/T6/T26/T29: re-review the in-flight branches against this document at merge time.
