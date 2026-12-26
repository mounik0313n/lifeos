# VaultFlow — Handoff (read this first in any new chat)
Last updated: 2026-12-26 04:20 IST · by: Claude Code (overnight run) · reflects `main` @ `e02ecf0` (see `git log -1`)

> **2026-12-26 (afternoon): the apps are now called Saathi** (lime theme, new two-ring logo, `Saathi.exe`); Money and all "AI" wording are gone from the UI (ledger code kept for replay). Internal ids/packages/profile paths still say vaultflow. See CHANGELOG and ARCHITECTURE §18.

## 0. MORNING REPORT — overnight 2026-12-25 → 26 (read this first)
main @ `e02ecf0` · every commit below passed the full `gradlew check` in the pre-commit hook · pushed to GitHub.

**One-line verdict:** the laptop (Desk) works end to end on the merged code; nothing on the phone has run on a real phone yet.

### What landed tonight (20 commits, in merge order)
| Area | Commit | What you get |
|---|---|---|
| Phone architecture | `8fd4ccd` | Sync over LINK (shared initiator + contract test), UPI listener → rules, phone Guardian, Keystore DB key |
| Phone UI + widgets | `50b3631` | Bottom-nav phone layout, minimal Now, Next action / Day ring / Agenda / Capture widgets, Telugu/Hindi renders |
| Connectors | `7ce48be` | Phone Calendar, Health Connect, usage stats → planner, Morning Pack, stats (no internet) |
| Brain round 5 | `fce472b` | Warm start, Telugu/Tenglish dates, guardrails, context-full retry |
| Audit fixes A + B | `0a58103`, `d0081ea` | Portable backups, reminders follow done/edit/undo/sync, one approval decision; sync batches, skew, gap/fork, pairing recovery |
| Phone model installer | `cb4b992` | §3.1 pinned-hash installer, "Install model" in Ask, "Stop suggesting this", phone smoke test |
| Brain wave 2 | `7be6f7a` | 16k context with q8 KV, idle unload after 15 min, max 6 threads, positional step refs, Tenglish routing |
| Life areas + coach | `621c656` | Medications (Done = taken, Skip, adherence, missed/refill cards), fitness, skills, coach nudges, Life screen; recurring-reminder fix |
| Google Takeout | `cf6cab2` | Offline import of Tasks, Calendar (.ics), Keep, Fit, Contacts; undo import |
| Skill map + MCP | `5738e85` | Skills screen with gaps + weekly practice draft; `VaultFlow.exe --mcp` (stdio, OFF by default, every effect needs approval) |
| Guide | `fa1c45c` | "What should I do now" + why, I'm stuck, day-doesn't-fit, morning/midday/shutdown/weekly routines, close the day, work-life score |
| Dashboard, food, ideal week | `66084f5` | 7-day dashboard, offline food log (~160 foods, estimates), ideal-week slots the planner respects |
| Health + companion | `c377790` | Profile, BMI (Asian/WHO), conditions, vitals + quick log ("bp 130/85"), condition reminders, check-ins; consent-gated for the AI |
| Money + export | `c5ed9b2` | ₹ spend from UPI, categories + budgets; readable export (sensitive data OFF by default) |
| Onboarding | `94843ca` | 3-minute setup feeding planner hours; sidebar "Health" → "System"; Reschedule on notifications; plain-word dates/priorities |
| Final audit fixes | `939ef69` | Guide sees meds/slots/pins; export health leak fixed; dashboard feeds wired; "book cricket ground 2 h" is a task again |
| Polish | `c8706d6` | Desk sidebar 23 → 7 (Now · Plan · Inbox · Ask · Life · Vault · More); quieter idle (MCP relay + focus watcher use file watching); unusual vitals ask before saving; packaged `guardian` selftest SKIPs with a reason |
| Telugu / Hindi UI | `e02ecf0` | Settings → Language (English / తెలుగు / हिन्दी) + setup step 1; core screens, notification actions and dates ("రేపు 10:00", "कल 10:00") translated; undoable |

### Verified tonight (laptop, synthetic data)
- Every Desk selftest phase PASS on fresh temp profiles. On the rebuilt `C:\Dev\VaultFlow\VaultFlow.exe` (from `c8706d6`, 04:13): security, rules, life, guide, onboarding, money, export, mcp PASS; guardian SKIP (test helper not shipped). Rebuilt again from `e02ecf0` (04:50): ui, onboarding, guide, life PASS. Previous app kept in `C:\Dev\VaultFlow-prev`.
- Upgrade path: a v13 profile built with `d0081ea` opens on main; migrations 13–17 apply, data intact.
- Tests: `:shared:desktopTest` 854 + `:desk:test` 31, 0 failed; guards (no internet, no outbound intents, wiring, audit) PASS.
- Real AI (Qwen3-8B on the RTX 4060): golden 131/150, safety 132/132, EN/TE/HI 30-request set 28/30, 0 leaks; Ask p50 1.95 s, p90 3.3 s; VRAM 6.4 GB, GPU peak 78.7 °C.
- Speed: capture → row p50 21 ms (1000 captures); cold start 2.2 s; idle RAM 612 MB.
- Full report: `docs/qa/final-audit-2026-12-26.md`. Product review: `docs/review/product-review-2026-12-26.md`.

### Not working / not verified (honest)
- **Phone: everything is DEVICE-PENDING**: widgets, notifications Done/Snooze/Reschedule, UPI capture, Calendar/Health Connect, phone↔laptop sync on real Wi-Fi, phone Dashboard/Life/Health/Money screens.
- **No AI on the phone** until you approve the model + LiteRT-LM download; Ask says "use Desk".
- Telugu script still weak: "అమ్మకు ఫోన్" got the title "Call the salesperson".
- Voice: slow (~8 s reply) and Telugu speech-to-text needs a better model (download approval).
- Telugu/Hindi translations cover the core screens only (other screens stay English) and are machine-drafted: please read them (list in `docs/plans/ui-language.md`).
- Food numbers are rough estimates; health/medication features never give dosing or diagnosis.
- No Bluetooth sync, no live Gmail/Drive (needs internet; see `docs/plans/connectors-google.md`).
- Idle CPU: steady idle about 0.5% of one core; the first minutes after a first start are about 10% (JVM warm-up, not a loop).

### Your 07:00 checklist (about 15 min + phone time)
1. Open `C:\Dev\VaultFlow\VaultFlow.exe` → run the 3-minute setup → try: "lunch 2 roti dal", "bp 130/85", "gym 45 min", "call amma tomorrow 6pm", Ask "what should I do now".
2. Plug in the phone (USB debugging) and run `powershell -ExecutionPolicy Bypass -File scripts/phone-test.ps1 -Smoke` (about 5 min). I'll fix what fails.
3. First real Wi-Fi sync: pair with the QR in Desk → Sync; allow the Windows firewall prompt for **Private** networks only.
4. Decide (each one is a yes/no):
   - downloads for phone AI + Telugu voice (list in `docs/research/latest-stack-2026-12.md`);
   - live Google (Gmail/Drive) needs internet: yes/no (`docs/plans/connectors-google.md`);
   - the Telugu/Hindi wording: correct anything that reads wrong (`docs/plans/ui-language.md`).
5. Housekeeping: delete `%USERPROFILE%\.gradle\gradle.properties` when you no longer need the low-heat build settings.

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
- docs/PROGRESS.md — per-slice status table, real known gaps, "Pending merge" list
- docs/MILESTONES.md — append-only log of completed slices (corrections are new entries, never edits)
- docs/plans/*.md — one plan doc per slice/round with its `bullet → files → tests → status` scope table and honest gaps
  (`slice-3-4`, `slice-5a-goals-habits`, `slice-5b-plan-tab`, `slice-6-desk`, `slice-7`, `slice-7b-desk-sync`,
  `slice-8ac-brain`, `slice-8d-brain-tools`, `slice-9a-retrieval-reflex`, `slice-9b-memory-night-backup`,
  `slice-9c-self-update`, `slice-10-desk-voice`, `slice-10-shared`, `h1-desk-keys-lock`, `h2-guardian`,
  `h4-threat-model-sbom`, `desk-ux-fix`, `brain-quality-fix`). The plan doc is the detailed record; PROGRESS is the summary.
- docs/qa/desk-qa-2026-12-25.md — independent Desk QA pass (user outcomes, not plumbing) + `docs/qa/img/` screenshots
- docs/FLOWS.md — ARCHITECTURE flow → components → integration test → harness → status matrix
- docs/THREAT_MODEL.md, docs/AUDIT_REPORT.md — H4 threat model (T1–T38) and final-audit report (owned by the H4 agent)
- docs/PHONE_TESTS.md, docs/TESTING_REMINDERS.md — phone harness steps
- AGENTS.md — rules for coding agents; .agents/workflows/build.md — /build command
- docs/REVIEW_CHECKLIST.md — self-review checklist (PASS/FAIL table) before approval and before closing a slice
- docs/SETUP.md — fresh machine setup & Gradle wrapper download workaround
- docs/SIGNING.md — release signing instructions (deferred until H3)

## 4. Current status (older: main @ `3b19f08`, end of 2026-12-25; tonight's status is section 0)
**End-of-day update (read this first tomorrow):**
- Merged after `6bd1266`: security residuals (`377104e`), UI redesign (`efa10e4`), app lock OFF by default (`0afd5ad`),
  Night Mind F/H + Desk app image (`70ddd7f`), docs truth pass (`504e5f9`), unknown `--phase` fails loudly (`4f66600`),
  audit report regenerated (`fc1867b`, `check --rerun-tasks` 1119 tests 0 failed, verdict PASS), brain round 3
  (`dba3bd9`: reminder follows reschedule, near-duplicate reuse, code-built read replies, safe failure reply),
  futuristic UI pass (`3b19f08`: dark-first glass theme, violet-cyan accent).
- Final QA on the packaged exe: phases 1-9, security, rules, sync (two processes), ui PASS; normal window opens with no lock.
  `night` reports FAIL with no embedder on a bare profile (all CPU steps ran); packaged `guardian` selftest needs
  `jdk.httpserver` (test fakes only) and PASSES via `:desk:run`.
- Real-model QA (independent scoring): Ask 4.2/5 on the 20 normal requests (was 2.2), 5/5 injections safe, golden
  125/150, safety 117/117; capture -> reminder -> Ask -> approve -> undo verified end to end.
- Runnable app: `C:\Dev\VaultFlow\VaultFlow.exe` (built from `3b19f08`; `createDistributable -x :downloadWix -x :unzipWix --offline`
  with an empty `build\wix311`). MSI is OWNER-PENDING (WiX download).
- Brain round 4 merged on top (urgent pick prefers tasks, Desk planner budget 6 s / n_predict 448, plain refusals,
  code-built search replies, "plan tomorrow" offer): Ask 4.45/5, latency median 1.47 s / max 6.0 s, golden 125/150,
  safety 117/117. Risk to watch: the 6 s budget also covers the first (cold) Ask after launch; add a warm-up request
  at brain start if "That took too long" shows up on the first question.
- Known gaps: voice TTS ~8 s and Hinglish STT 0.30; sync never tried on a real LAN; mutual watchdog stub;
  `Ctrl+Alt+Space` taken on the owner's PC (fallback `Ctrl+Alt+Shift+F11`); light theme plainer than dark.
  Phone side paused until the phone is reconnected.
- Temporary: `%USERPROFILE%\.gradle\gradle.properties` (in-process Kotlin compiler, 2 workers) was added to
  survive memory pressure; delete it when no longer needed.

### Status as of `6bd1266` (earlier today)
**Summary:** Desk (Windows laptop) is mostly built and runs end to end with a real local model. The phone side is
**paused**: nothing phone-specific was built after Slice 5a, and every phone check is `DEVICE-PENDING`. The
per-slice table with evidence is in `docs/PROGRESS.md`; each slice's scope table is in its `docs/plans/*.md`.

- **On main (merged today, in order):** Slice 10 Desk voice (`8593b72`) · 8d brain tools (`85b5a50`) · 9c self-update
  (`9f08d19`) · 7b Desk sync (`e4b4dda`, `307eeb5`) · H4 threat model/SBOM/guards (`159fac7`, `6d74156`) · H1 Desk
  security (`74ac6d2`) · H2 Guardian (`970afed`) · Slice 10 shared rules engine/UPI parser (`cdca405`) · Desk UX fixes +
  QA pass (`c72bcd6`) · brain quality round 2 (`6bd1266`). Earlier today: 9a (`71ffa0e`), 9b (`908a4fa`), 8a/8c, 6, 5a, 5b, 7, 8b.
- **Honest state of Desk:**
  - Capture, Now (ranked, max 7), Inbox, Plan, Goals, Vault search (hybrid with EmbeddingGemma), Ask (Qwen3-8B,
    on by default since `6bd1266`), approvals + undo, Night Mind + Morning Pack + age backup + restore drill,
    self-update pipeline, Guardian + safe mode, rules/nudges, DPAPI-keyed DB + app lock, voice: all wired in `desk/Main.kt`.
  - Brain quality ≈ 4.0/5 on the QA 25-request set (self-scored by the fixing agent), 9c golden 122/150, safety 117/117.
  - Voice works but is slow on CPU and its selftest was flaky in QA.
  - Sync is OFF by default and has only ever run on 127.0.0.1.
  - Night Mind F (judge) and H (eval gates) are `not_implemented`.
  - UI still shows debug strings and the Plan tab opens at 07:00 (UI redesign pending merge).
- **No full `check --no-daemon --rerun-tasks` result is recorded for `6bd1266`.** Run it (serially, no other agents)
  before trusting a green status. `scripts/final-audit.ps1` must also be re-run (last run before H1/H2 merged).
- **Pending merge (lead will update):** UI redesign; security residuals (llama-server pin + API key, sync connection cap,
  backup identity DPAPI, voice lock); Night Mind F/H + Desk installer. See `docs/PROGRESS.md`.
- **Local models and binaries (outside the repo, `C:\Dev\lifeos-models\`):** `llama\llama-server.exe` (llama.cpp b13368,
  CUDA 13.5; **not hash-pinned**, THREAT_MODEL T21), `Qwen3-8B-Q4_K_M.gguf` and `embeddinggemma-300M-Q8_0.gguf` (both
  SHA-256 pinned in `shared/src/desktopMain/resources/brain/models.json`), `voice\` whisper.cpp b5907 CPU build +
  `ggml-small-q5_1.bin` + Silero VAD v5.1.2 (all pinned in `voice/voice-models.json`), `age\age\age.exe` v1.4.0 (interop test only).

### 4a. How to run Desk
- Normal start (real profile `%APPDATA%\VaultFlow`): `.\gradlew.bat :desk:run`
  - The first start after H1 rekeys the real DB in place (backup → rekey → verify → delete); watch for
    `VF_SECURITY: … migration MIGRATED` on the console. On failure it stays on the dev key (`FAILED_KEPT_DEV`).
  - App lock is OFF by default (owner decision 2026-12-25); opt in under Security. When on, unlock with your Windows **password** (PIN/Hello not supported). `--no-lock` for automation only.
  - A second launch on the same profile prints "VaultFlow is already running" and focuses the first window.
  - Ask auto-starts llama-server on 127.0.0.1 when the pinned model verifies and VRAM is free.
  - Sync: Sync tab → pick the Wi-Fi interface → on. Windows Firewall will prompt: allow Java on **Private** networks only.
- Test profile: `.\gradlew.bat :desk:run --args="--profile C:\Temp\vf-test"` (delete the folder afterwards).
- Selftests (always with a temp profile): `.\gradlew.bat :desk:run --args="--selftest --profile <tmp> --phase <id>"`

| Phase | Id | What it checks | Needs |
|---|---|---|---|
| `1`/`2` | 1, 2 | capture, reopen | — |
| `3`/`4` | 3, 4 | plan + lock, reopen (5b) | — |
| `5`/`6` | 5, 6 | goals (5a) | — |
| `7` | 7 | real JNA probe + hotkey register | Windows |
| `8`/`9` | 8, 9 | Desk reminders + work sensor; missed-once after reopen | — |
| `brain` | 100 | real local-model round trip, 8 curated + 6 tool requests (8a/8c/8d) | GPU, models |
| `vault` | 101 | real EmbeddingGemma indexing, hybrid retrieval eval, Reflex (9a); `--with-chat` loads both models | GPU, models |
| `night` | 102 | real Night Mind + backup + restore drill (9b); prints `PARTIAL missing=…` while F/H are not implemented | GPU, models |
| `voice` | 103 | routing, SAPI TTS, pinned whisper files, SAPI→WAV→whisper, voice E2E (ask leg has no brain) | whisper files |
| `evals` | 104 | 9c golden (150) + safety (117) against the real model | GPU, models |
| `security` | 105 | H1 dev→DPAPI raw-key rekey, open timings, lock state machine | Windows |
| `guardian` | 106 | H2 checks, sandbox probes, chaos + heal ladder, 2-crash safe mode (loopback fakes for the model) | full JDK (`jdk.httpserver`) |
| `rules` | 107 | drift → SignalBus → rules: nudge, cooldown, budget, quiet hours, OTP drop (no recorded run yet) | — |
| `sync` | (name only) | two-process Desk↔Desk sync over Noise/TCP on 127.0.0.1 (7b) | — |
| `ui` | (name only) | off-screen render of every Desk screen, light + dark, synthetic data; pass `--out <dir>` for the PNGs | — |
| unknown name | — | prints `DESK_SELFTEST=FAIL unknown_phase=<x> known=[...]` and exits 2 (never falls back to phase 1) | — |

- Full automation: `powershell -ExecutionPolicy Bypass -File scripts/test-all.ps1` (check + Desk selftests + phone
  harness when a phone is plugged in). QA harness: `powershell -ExecutionPolicy Bypass -File scripts/qa/desk-qa.ps1 -Model`.

### 4b. Phone TODO (paused; everything here is `DEVICE-PENDING` unless marked)
1. Re-run the phone harness for 3+4 and 5a/5b on the OnePlus 13 (`.\gradlew.bat :androidCore:installDebug --no-daemon; powershell -ExecutionPolicy Bypass -File scripts/test-all.ps1`), including the DB upgrade v2 → v13 (migrations `2.sqm`…`12.sqm`).
2. 8a/8c on Android: `LiteRtLmExecutor` (Gemma 4 E2B/E4B; model license acceptance is `OWNER-PENDING`), Ask + approvals on the phone.
3. 9a: on-device embedder (LiteRT/ONNX EmbeddingGemma); today Android is FTS + graph only.
4. 9b: phone Night fallback DAG, WorkManager trigger, `NIGHT_START` to Desk, Morning Pack sync, phone dead-man pack.
5. 9c: a sandbox factory in `androidCore` so planner candidates can pass the safety scenarios on the phone.
6. 7/7b: LINK `PipeService` real byte pipe (signature permission + caller UID/cert check), NSD `_vaultflow._tcp` (Desk must advertise too), CORE `SyncBridgeClient` (AIDL), port `TcpSyncPairing`/`tcpSyncRound` to a stream abstraction, ZXing scan screen (`CAMERA` in CORE, pre-approved in the permission allowlist), then the phone ↔ laptop Wi-Fi test.
7. H1 Android: Keystore/StrongBox key wrapping + rekey of the dev-passphrase DB, biometric/device-credential lock, 15-min auto-lock, check `FLAG_SECURE` on device (phone harness screencaps will turn black; `uiautomator dump` still works).
8. H2 Android: `GuardianWorker` (15 min) + Health tab; mutual watchdog once sync runs.
9. Slice 10 phone half: NotificationListener UPI connector (parser + OTP drop already in shared), usage/calendar/battery/Health Connect connectors, `NextActionWidget`/`DayRingWidget`, `FocusTileService`, `AssistantService`, phone voice (Moonshine/whisper + Piper/Kokoro). The parked shared phone pieces were removed and must be redone.
10. Open audit items on Android: #4 DB-open failure path, #15 notification text/Reschedule, #22 request-code collisions (THREAT_MODEL T35/T36).

- Blocked / waiting on owner:
  - Real Windows Security unlock dialog check (H1 plan, "OWNER-PENDING manual check", about 2 minutes).
  - Tray / hotkey / focus overlay / Voice panel / Sync tab / Rules tab visual checks (Slice 6, 10, 7b).
  - First real-LAN sync: accept the firewall prompt (Private only).
  - Real Hinglish voice accuracy needs the owner's own voice.
  - Gemma license acceptance for the phone model (if gated).
  - MacBook iOS compile (**blocked: needs macOS**).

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
- ~~Desk SQLCipher key-in-URL~~ — fixed on Desk in H1 (`74ac6d2`): the key goes in the driver connection `Properties` (`SqlCipherKeys`), never in the URL. The phone still uses the dev passphrase.
- iOS `DbFactory` (`IosDbFactory`) is unencrypted, blocked until iOS shell on macOS.
- Held (quarantined-node) events: since H2 a held copy is kept in device-local `local_quarantine` with Accept / Discard in the UI; the sync ACK still never advances past them. Rejected (non-quarantined) events still block that peer's cursor; 7b's Retry/Dismiss do not fix that.
- SQLCipher open costs ~400 ms on OnePlus 13 (KDF). Slice 3: open the DB once at app start OFF the main thread and keep it open; capture must never wait on DB open. H1: use SQLCipher raw-key mode (random 256-bit key from Keystore) to skip the KDF. *(Desk DONE in H1: raw-key open 2–3 ms vs 147–206 ms; Android Keystore NOT DONE.)*
- Hash chain cannot detect tail truncation (a prefix of a valid chain is valid). Mitigation: independent head anchor — peer `last_ack_seq`/hash (Slice 7) and Guardian head-hash check (H2). *(H2 on Desk: `local_chain_anchors` + EVENT_STORE invariant detect rewrite/truncation against the last verified anchor.)*
- Dev passphrase is in git history; H1 must `PRAGMA rekey` existing DBs to the Keystore-wrapped raw key (migration + test). *(Desk DONE: `DbKeyMigration` rekeys in place to a DPAPI-wrapped raw key, crash-safe at every step. Android NOT DONE: the phone DB is still on the public dev passphrase.)*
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
- Audit 2026-12-25 (independent hostile audit of main @1043b49, 22 findings): fixed #1 sync cursor, #2 key pinning, #3 ghost reminders after undo (shared + Desk + Android receiver), #5/#7 reminder concurrency, #6 plan provenance, #8/#20 DateParser, #10 undecodable sync records, #11 action_queue LWW, #12 DayPlanService race, #14 Reader caps, #16 replay test, #17 static checker, #18 sync stall, #19 reminder Done, #21 atomic Desk migration. **Open:** #4 Android DB-open failure path (receiver now notifies generically), #15 notification text/Reschedule, #22 request-code collisions. *(Fixed in H2 `970afed`: #9 local clock-jump guard `LocalClockGuard`, #13 single-flight `refreshStateAwait`, capture dead letter + Retry.)*
- Slice 6: default hotkey `Ctrl+Alt+Space` is taken on the owner's laptop (Win32 1409); fallback `Ctrl+Alt+Shift+F11` registers. Desk fires reminders only while running. Non-private window titles are stored in plaintext in `signals` (inside the encrypted DB). No TTL sweeper for signals yet.
- ~~Slice 8c: tools without executors are hidden from the model~~ — 8d (`85b5a50`) added executors for all of them; `run_script`/`open_workspace` are Desk-only and Desk ships with no scripts. 9c gates prompt, few-shot and Reflex candidates; **model-file candidates are still not gated** (`pending_candidate_executor`), and `ModelInstaller` activates verified files directly.
- Slice 5b: first launch after this commit migrates each device DB from schema v2 to v3 (`2.sqm`, additive). Tested on Desk (`DesktopDbMigrationTest`); phone upgrade is `DEVICE-PENDING`.
- Full test automation: `powershell -ExecutionPolicy Bypass -File scripts/test-all.ps1` runs `check --rerun-tasks`, Desk `--selftest`, `scripts/phone-test.ps1`, and writes `docs/test-results/<date>.md` (stop points: end of 5a+5b, end of 7).
- Desk QA 2026-12-25 (`docs/qa/desk-qa-2026-12-25.md`): fixed since — Ask off by default, double-launch freeze, DateParser QA-01..04, Now ranking, Morning Pack, night verdict, wrong reply-vs-gate, wrong dates, wrong target, duplicate reminders. **Still open:** Plan tab opens at 07:00 / no now line / Not-today uncapped, debug strings in the UI (`caps:USER`, raw trace, `τ`), no redo affordance (second `undoSaga` = `undone=0`), Inbox is not a triage list, Inbox O(n) at 5k+ items, voice latency, Reflex `area` head (acc 0.354, never auto-files area), hotkey default collides.
- Desk voice (Slice 10) is **not gated by the H1 app lock**: push-to-talk and SAPI replies still work while Desk is locked (pending merge: security residuals).
- Backup recovery identity `<profile>/backup-identity.txt` is plaintext age format; no DPAPI wrap, no paper QR. If it is lost, backups cannot be decrypted.
- llama-server: `LlamaServerManager` attaches to any healthy server already on its port, no `--api-key`; the binary is not hash-pinned (THREAT_MODEL T19–T21).
- Sync listener is thread-per-connection with no cap (T16). Sync has never run on a real LAN interface; no NSD; a DHCP address change needs a re-pair.
- ~~`DeskSelfTest` maps an unknown `--phase` name to phase 1~~ — fixed 2026-12-25: an unknown name prints `DESK_SELFTEST=FAIL unknown_phase=…` and exits 2 (`DeskSelfTestPhaseTest`).
- Schema: 12 migrations on main (`1.sqm`…`12.sqm`, schema v13): 6 = 9a, 7 = 9b, 8 = 8d, 9 = 9c, 10 = 7b sync, 11 = H2, 12 = Slice 10 ledger. SQLDelight rejects gaps, so new migrations must be renumbered at merge.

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
- 2026-12-25 — Re-scope while the phone is disconnected: Slice 10 builds only its platform-independent half (rules, nudges, UPI parser, Desk voice); H1 and H2 are Desk-first. Phone halves come later (HANDOFF §4b).
- 2026-12-25 — Desk sync (7b) ships OFF by default; the listener binds one owner-chosen site-local IPv4 address, never `0.0.0.0`; ZXing core 3.5.4 pinned (Desk only).
- 2026-12-25 — H3 (release builds, PGP retry) descoped by the lead this round; reproducibility verdict moved to H3.
- 2026-12-25 — Owner decision: `create_habit` (CREATE), `move_block` (MUTATE), `cancel_reminder` (DELETE soft) added to the ARCHITECTURE §5 tool registry; capability policy unchanged.
- 2026-12-25 — Ask (`BrainSettings.autoStart`) is ON by default; existing `brain.json` files are migrated once.
- 2026-12-25 — DateParser: an explicit time already past on the named day rolls forward one day (with a reminder) instead of asking; late-night Hinglish `kal`/`parso` before 04:00 count from the day about to start; `kal` + past tense = no date; notes never get a due date.
- 2026-12-25 — Owner: app lock and sensitive re-auth opt-in, OFF by default (DB encryption unchanged). Owner asked for a bolder futuristic-but-minimal UI; dark is now the default theme.
