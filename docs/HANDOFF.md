# VaultFlow — Handoff (read this first in any new chat)
Last updated: 2026-12-25 IST · by: Claude Code · last commit: Slice 6 + 5a + 8a/8c merge round (see `git log -1`)

## 1. What this is
VaultFlow (repo: github.com/mounik0313n/lifeos, private) is a personal, offline-first,
zero-cost AI assistant that plans and guides the owner's day across work, health, money
and life. Runs only on the owner's devices: OnePlus 13 (Android), Windows laptop
(HP Omen 16), later MacBook M2 / iOS. No servers, no accounts, no paid APIs, no telemetry.

## 2. Non-negotiable decisions (do not change without the owner's explicit OK)
- Kotlin Multiplatform + Compose Multiplatform; SQLDelight; LiteRT-LM (Gemma 4 E2B/E4B);
  llama.cpp on Desk bound to 127.0.0.1. LLM access goes through our own small `LlmExecutor`
  interface (`LiteRtLmExecutor` on Android, `LlamaCppExecutor` on Desk) — no Koog, no agent loop.
  Java 21. Stable library versions only (no experimental/opt-in Kotlin APIs).
- Two Android apps: CORE (com.vaultflow.core) has NO INTERNET permission (OS-enforced air gap);
  LINK (com.vaultflow.link) is a dumb encrypted byte pipe. CORE does all crypto.
- DB driver: SQLCipher from Slice 2 behind `DbFactory`, with a fixed dev passphrase.
  H1 adds key wrapping (Keystore/DPAPI), app lock, and `FLAG_SECURE` (no plaintext→encrypted migration).
- Debug signing: debug builds of CORE and LINK are signed with the existing release keystore at
  `C:\Dev\lifeos-keys` (persistent key) so H3 is an in-place upgrade, not an uninstall. Still
  debuggable, still debug-only development; `check` must work without the keystore.
- Event sourcing: every state change is an Event via EventStore.append(); every Event is
  `Undoable` or `Irreversible` (compiler-enforced), and every `Undoable` has `inverse()`;
  read models are rebuildable projections; `local_*` tables are device-local and not event-sourced.
  HLC + field-level LWW for sync.
- Brain = CaMeL pattern (plan-then-execute): privileged Planner (never sees untrusted text) →
  Plan DSL (loop-free, branch-free) → deterministic Interpreter with capability tags → Gates →
  commit or approval queue. AI never writes state.
- Deterministic engines for anything that must be right (scheduler, reminders, dates, stats).
- Reflex layer (local classifiers with calibrated probabilities) handles most decisions.
- Night Mind (sleep-time compute) on Desk; Guardian self-healing; self-update changes data only
  (prompts, weights, thresholds, models), never code; eval gates + auto-rollback.
- Sync is LAN-only (Noise XXpsk3, QR pairing). Backups: age-encrypted, local + USB.
- Rejected on purpose: Koog (unneeded agent loop), CrewAI (Python, telemetry, can't run on Android),
  Jev (hosted paid API), Tailscale as default (third-party coordination), cloud hosting, Telegram bot,
  Play Store.
- iOS: shared core targets iOS now; iOS app shell after slice 5b (needs MacBook). iOS loses
  UPI auto-tracking, usage stats, assistant replacement, hard network air gap.
- Timezone Asia/Kolkata; owner uses English + Hindi/Hinglish.

## 3. Where things are
- docs/ARCHITECTURE.md — HOW (full spec, §0–§21)
- docs/BUILD_PLAN.md — WHAT per slice + DONE WHEN criteria + global requirements
- docs/PROGRESS.md — checklist of slices
- docs/MILESTONES.md — append-only log of completed slices
- AGENTS.md — rules for coding agents; .agents/workflows/build.md — /build command
- docs/REVIEW_CHECKLIST.md — self-review checklist (PASS/FAIL table) before approval and before closing a slice
- docs/SETUP.md — fresh machine setup & Gradle wrapper download workaround
- docs/SIGNING.md — release signing instructions (deferred until H3)

## 4. Current status
- Done (committed & pushed to `main`, `check --rerun-tasks` green, 139/139 tasks, config cache reused):
  - Slice 1 Project skeleton (`8d7381e`)
  - Slice 1.1 Hardening (`37fcb50`)
  - Slice 2 Event core (`4d467a6`)
  - Slice 3+4 Capture + Now/Inbox UI + Reminders + Direct Boot + Automation (`ea0ebe9`, `69d5585`, `f285fca`, `39856c0`, `7129d2d`, `36824a9`, `23a175d`, `982f93d`, `ba13d6c`) — **HOST-DONE, DEVICE-PENDING** (re-verify on phone with `scripts/test-all.ps1`)
  - Slice 5a+5b Planning inputs + Day planner — **HOST-DONE, DEVICE-PENDING** (goals/projects/habits, task editor, overdue first, Start/Done/Skip + skip-twice/overrun triggers; `docs/plans/slice-5a-goals-habits.md`)
  - Slice 6 Desk + WorkSensor — **PARTIAL** (JNA sensor, Work tab, drift nudge, tray, hotkey bar, focus, Desk reminders; visuals OWNER-PENDING; `docs/plans/slice-6-desk.md`)
  - Slice 8a (Desk) + 8c brain — **PARTIAL** (Desk DONE on real Qwen3-8B via llama.cpp, 127.0.0.1 only; Android executor not built; `docs/plans/slice-8ac-brain.md`)
  - Slice 7 Sync protocol + Noise + Desk↔Desk TCP (`07a2ca3` + Slice 7 commit) — **PARTIAL** (Noise `XXpsk3_25519_ChaChaPoly_BLAKE2s` official vector PASS, Desk↔Desk TCP+Noise E2E PASS in tests; `PipeService` is a stub, sync not called from any app, no triggers, ZXing QR + LAN two-device test pending)
  - Slice 8b Plan DSL + Capability Policy + 105-case Safety Suite (`07a2ca3`) — **HOST-DONE** (100% Ask/Deny, provenance laundering blocked)
- Next resume point: Slices **9a** (retrieval + Reflex) and **9b** (memory, Night Mind, Morning Pack, age backup) are being built in parallel worktrees; then **9c → 10 (Desk voice) → H1 → H2 → H4**. Phone verification of everything is DEVICE-PENDING.
- Local models (outside repo): `C:\Dev\lifeos-models\` — `llama\llama-server.exe` (llama.cpp v1.2.0 = b13368, CUDA 13.5), `Qwen3-8B-Q4_K_M.gguf` (sha256 d98cdcbd…5785), `embeddinggemma-300M-Q8_0.gguf` (sha256 b5ce9d77…0d63), `age\age\age.exe` v1.4.0 (interop tests only).
- Blocked / waiting on owner:
  - Phone re-run command when plugged in: `.\gradlew.bat :androidCore:installDebug --no-daemon; powershell -ExecutionPolicy Bypass -File scripts/test-all.ps1`
  - Slice 7 crypto/QR approval (Noise `XXpsk3` lib + ZXing core)
  - Slice 8a/9a/10 model selection/login (Gemma license acceptance if gated)
  - MacBook iOS compile (**blocked: needs macOS**)

## 5. Environment
- Windows laptop, repo at C:\Dev\lifeos (NOT OneDrive). JDK 21 (Temurin).
- Android SDK at C:\Users\mouni\AppData\Local\Android\Sdk (ANDROID_HOME).
- Git identity mounik0313n <mounik0313n@gmail.com>; remote origin = github.com/mounik0313n/lifeos.
- IDE/agent: Google Antigravity. Phone: OnePlus 13 via USB debugging.

### Install / run Desk (no Gradle needed)
- Build once (dev machine): `mkdir build\wix311` (an empty placeholder; the jpackage task validates that the dir exists), then
  `.\gradlew.bat :desk:createDistributable -x :downloadWix -x :unzipWix --offline --no-daemon`.
  This is a jpackage app image with a bundled Java runtime. On Windows, Compose 1.13 wires the WiX download into `createDistributable`
  even though the app image does not use WiX. Excluding those tasks and staying offline means nothing is downloaded.
- Output: `desk\build\compose\binaries\main\app\VaultFlow\`, about 153 MB and 240 files. To run it, start `VaultFlow.exe` in that folder.
  To "install", copy the whole `VaultFlow` folder anywhere, for example `%LOCALAPPDATA%\Programs\VaultFlow`, and pin the exe.
  The real profile stays in `%APPDATA%\VaultFlow` (DPAPI-wrapped DB key, H1).
- Smoke test against a throwaway profile only: `VaultFlow.exe --selftest --profile %TEMP%\vf-smoke --phase 1`.
- MSI (`:desk:packageMsi`) is **not built**. It needs the WiX toolset, which the Compose plugin would download from the internet.
  It needs the owner's OK first.

## 6. Open questions & known issues
- Gradle wrapper download times out via Java's HttpURLConnection on this network (CDN redirect). Wrapper cache was pre-populated with the SHA-256-verified zip. See [SETUP.md](SETUP.md) for the workaround.
- Phone may still have release-signed CORE: run `adb uninstall com.vaultflow.core` before debug install (no data yet).
- iOS targets never compiled — compile on MacBook later (any time after slice 5b).
- Replace grep-based outbound-intent guard in `:androidCore` with a custom Android Lint detector (future).
- Ignored PGP keys: 40 (up from 23), SHA-256 pinned, incl. 51FBF517CE6D6B80 for gradle-kotlin-dsl-plugins:6.7.13 and 6751E1A6E2001B8D for sqldelight:2.4.1 — retry in H3.
- Gradle 9 deprecation warning from plugin (not our scripts): `KotlinNativeBundleArtifactsTypes` enum used as attribute value type in **Kotlin Gradle Plugin `2.4.21`** (fixed in KGP `2.5.0+`; error in Gradle 10).
- Configuration cache: ENABLED by default (org.gradle.configuration-cache=true, commit 02afd21); all build-logic tasks compatible.
- AGP analytics opted out via `%USERPROFILE%\.android\analytics.settings` (`hasOptedIn=false`); not in repo.
- Sandboxed `.\gradlew.bat` runs fail with `FileNotFoundException: ...gradle-9.9.4-bin.zip.lck (Access is denied)` because the wrapper needs write access to `%USERPROFILE%\.gradle\wrapper\dists\`; run Gradle outside the sandbox (not a repo/build defect).
- Desk SQLCipher key-in-URL (`?cipher=sqlcipher&legacy=4&key=...`) must be migrated to `PRAGMA key` in H1.
- iOS `DbFactory` (`IosDbFactory`) is unencrypted, blocked until iOS shell on macOS.
- Held (quarantined-node) events are not stored; Slice 7 sync ACK must not advance past them so the peer resends.
- SQLCipher open costs ~400 ms on OnePlus 13 (KDF). Slice 3: open the DB once at app start OFF the main thread and keep it open; capture must never wait on DB open. H1: use SQLCipher raw-key mode (random 256-bit key from Keystore) to skip the KDF.
- Hash chain cannot detect tail truncation (a prefix of a valid chain is valid). Mitigation: independent head anchor — peer `last_ack_seq`/hash (Slice 7) and Guardian head-hash check (H2).
- Dev passphrase is in git history; H1 must `PRAGMA rekey` existing DBs to the Keystore-wrapped raw key (migration + test).
- Slice 3: Platform code must construct `EventStore` with an IO dispatcher (`Dispatchers.IO` on Android/Desk), not the `Default` fallback.
- Slice 4: Placeholder reminders (created by `ReminderFired` before `ReminderScheduled`; `fire_at = 0`, no `fireAt` in `field_hlc`) must never be armed. Add a `selectArmableReminders` query excluding them. *(DONE in Slice 3+4)*
- Raw capture text is stored permanently in `CaptureReceived` (immutable event log). Plan a redaction/crypto-shredding strategy before putting real personal data into VaultFlow.
- `shared/src/commonTest/resources/date_phrases.txt` contains 53 non-personal synthetic starter phrases (`53/53` covered). Owner can append their own non-personal date/time phrasing patterns anytime (`golden.md` is never read).
- Glance `1.2.0` transitively pulls in `androidx.work:work-runtime-ktx:2.7.1`, merging `WAKE_LOCK`, `ACCESS_NETWORK_STATE`, `FOREGROUND_SERVICE`, and WorkManager receivers/services (all documented in `docs/MILESTONES.md`; NO `INTERNET` permission).
- `iOS` app shell is **blocked: needs macOS**.
- Direct boot (Slice 3+4): `DirectBootReceiver`, `ReminderReceiver`, and `ReminderActionReceiver` are `directBootAware="true"`. While locked, `DirectBootAlarmStore` (device-protected storage, IDs/times/codes/actions only — NO titles/content) lets alarms re-arm and fire with **generic notifications by design** (titles stay encrypted until unlock). Fires and Done/Snooze actions pressed while locked are queued and reconciled once via `DirectBootReconciler` on unlock (`USER_UNLOCKED`/`BOOT_COMPLETED`), before `rearmAll()`.
- OnePlus 13 blocks `adb shell pm clear`; use uninstall/reinstall when a clean app wipe is needed.
- ~~Slice 5b overdue tasks always in Not today~~ — fixed in 5a: overdue tasks are placed first and flagged.
- Slice 5b: projection is pure per-field LWW, so a concurrent `plan.proposed` from the OTHER device can still move a block that was just locked on this one (rare; one person, two devices). Locally a re-plan never moves a locked block.
- ~~No mark-done~~ — fixed in 5a (task editor, block Done, reminder Done completes a one-shot task).
- Audit 2026-12-25 (independent hostile audit of main @1043b49, 22 findings): fixed #1 sync cursor, #2 key pinning, #3 ghost reminders after undo (shared + Desk + Android receiver), #5/#7 reminder concurrency, #6 plan provenance, #8/#20 DateParser, #10 undecodable sync records, #11 action_queue LWW, #12 DayPlanService race, #14 Reader caps, #16 replay test, #17 static checker, #18 sync stall, #19 reminder Done, #21 atomic Desk migration. **Open:** #4 Android DB-open failure path (receiver now notifies generically), #9 local clock-skew poisoning HLC, #13 UI refresh race, #15 notification text/Reschedule, #22 request-code collisions, capture-queue dead letter.
- Slice 6: default hotkey `Ctrl+Alt+Space` is taken on the owner's laptop (Win32 1409); fallback `Ctrl+Alt+Shift+F11` registers. Desk fires reminders only while running. Non-private window titles are stored in plaintext in `signals` (inside the encrypted DB). No TTL sweeper for signals yet.
- Slice 8c: tools without executors (`list_day`, `get_stats`, `propose_plan`, `draft_reply`, `open_workspace`, `run_script`, `ask_user`) are hidden from the model. Model promotion is not eval-gated until 9c.
- Slice 5b: first launch after this commit migrates each device DB from schema v2 to v3 (`2.sqm`, additive). Tested on Desk (`DesktopDbMigrationTest`); phone upgrade is `DEVICE-PENDING`.
- Full test automation: `powershell -ExecutionPolicy Bypass -File scripts/test-all.ps1` runs `check --rerun-tasks`, Desk `--selftest`, `scripts/phone-test.ps1`, and writes `docs/test-results/<date>.md` (stop points: end of 5a+5b, end of 7).

## 7. Decision log (append-only, newest last)
- 2026-12-24 — Chose KMP over Flutter/RN: deep Android system integration, one language,
  iOS via KMP. Compose Hot Reload (stable) for fast UI iteration.
- 2026-12-24 — Phase 1 vectors = BLOB + brute-force cosine; sqlite-vec later.
- 2026-12-24 — Model files reach CORE only via LINK download or SAF pick + SHA-256 check.
- 2026-12-24 — Project moved out of OneDrive (privacy + Gradle file locks).
- 2026-12-24 — compileSdk 37.1 + Compose Multiplatform 1.13.0 (1.13 requires 37.1). Desk hot reload: .\gradlew.bat :desk:hotRun --mainClass com.vaultflow.desk.MainKt --auto
- 2026-12-24 — Single release keystore for CORE + LINK stored outside repo at C:\Dev\lifeos-keys\vaultflow-release.jks (created by owner via scripts/create-release-key.ps1); release builds fail closed without signing.properties; R8 mappings archived under C:\Dev\lifeos-keys\mappings\<version>\.
- 2026-12-24 — androidCore enforces an outbound-intent & exported-component guard (allowlist-only) alongside verifyNoInternet and full cloud/device-transfer backup exclusion.
- 2026-12-24 — BUILD FIRST, HARDEN LATER policy: keep all existing guards (`verifyNoInternet`, `verifyNoOutboundIntents`, `verifyBackupDisabled`, strict lint, dependency verification); no NEW security work until hardening phases H1–H4.
- 2026-12-24 — DEBUG-ONLY rule: development uses DEBUG builds only on the phone; no release builds or signing until H3.
- 2026-12-24 — `"5 baje"` rule for Slice 3 DateParser: no am/pm → 1–7 = PM, 8–11 = AM, 12 = noon (configurable).
- 2026-12-24 — Added `docs/REVIEW_CHECKLIST.md` self-review (PASS/FAIL table) in `/build` both before plan approval and before marking a slice done.
- 2026-12-25 — Extracted Android guard tasks, signing verification, and mapping archive into `build-logic/` convention plugins (`vaultflow.android.app-common`, `vaultflow.android.core-guards`).
- 2026-12-25 — Koog = DROPPED from CORE and Desk. The brain is plan-then-execute (one Planner call → Plan DSL → deterministic Interpreter); no agent loop is needed. LLM access goes through our own small `LlmExecutor` interface (`LiteRtLmExecutor` on Android, `LlamaCppExecutor` on Desk).
- 2026-12-25 — Debug signing = debug builds of CORE and LINK are signed with the existing release keystore at `C:\Dev\lifeos-keys` (persistent key), so H3 is an in-place upgrade, not an uninstall. Still debuggable, still debug-only development. `check` must work without the keystore; only assemble/install of signed variants needs it.
- 2026-12-25 — DB driver = SQLCipher from Slice 2, behind `DbFactory`, with a fixed dev passphrase. H1 only adds key wrapping (Keystore/DPAPI), app lock and `FLAG_SECURE`. No plaintext→encrypted migration needed.
- 2026-12-25 — Keystore USB backup = pending (owner doing it manually).
- 2026-12-25 — Plan realignment v2: `Undoable`/`Irreversible` event split with pure `before`/`after` undo, `seq` + `v` + upcaster registry, fixed-width HLC, canonical JSON payload hash, `local_*` vs event-sourced synced tables, standalone `items_fts`, `caps` provenance isolation for planner context, `cards` model, Slice 5a/5b and 8a/8b/8c splits, hostile self-review process.
- 2026-12-25 — items.caps = union of all contributing events' caps; an item touched by any untrusted event stays untrusted permanently (deliberate, conservative).
- 2026-12-25 — Keystore USB backup DONE (owner confirmed).
- 2026-12-25 — Autonomous build mode order: `3+4 → 5a+5b → 6 → 7 → 8a → 8b → 8c → 9a → 9b → 9c → 10 → H1 → H2 → H3 → H4`. iOS shell: blocked (needs macOS).
- 2026-12-25 — Owner defaults (editable in settings later): day `06:30–22:30`, `deep_work_max = 240 min`, energy high `09–12`, dip `14–16`, medium `16–19`; Slice 6 private-app list empty; autonomous away-mode order `3+4 leftovers → 5a+5b → 6 → 7 → 8b → 8a → 8c → 9a → 9b → 9c → 10 → H1 → H2 → H4` (H3 skipped).

## 8. How to resume (for any new AI chat)
Read this file, then the newest entry in docs/MILESTONES.md, then docs/PROGRESS.md.
Continue with the "Next" slice using /build. Never contradict section 2 without asking.
- 2026-12-25 — Slice 5b Plan tab (owner-approved plan `docs/plans/slice-5b-plan-tab.md`): defer goals/projects/habits (Q1); 30-min default estimate (Q2); energy check-in Irreversible, latest wins (Q3); defer overrun/skip-twice triggers, 5b stays PARTIAL (Q4).
- 2026-12-25 — Plan design: only task blocks live in `plan_blocks` (fixed events stay in `fixed_events`); dragging a block also locks it; `plan.proposed` never writes `locked`; unchanged re-plans append no event; all UI intents go through shared `VaultFlowIntentHandler`.
- 2026-12-25 — Owner: "complete all code except mobile; free, no API keys". Local stack: llama.cpp + Qwen3-8B Q4_K_M (Desk GPU), EmbeddingGemma-300M, age v1 backups. Owner approved the downloads (llama.cpp CUDA 13.5 build + cudart, both models, age CLI for interop tests only).
- 2026-12-25 — Owner approved companion replies: the planner may return a display-only `reply` (≤ 600 chars) built from USER-provenance context only (ARCHITECTURE §5).
