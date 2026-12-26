# VaultFlow Build Plan
Source of truth for WHAT to build per slice. Architecture details: docs/ARCHITECTURE.md.
Review every plan and finished slice against `docs/REVIEW_CHECKLIST.md`.

## Policy (owner decision, 2026-12-24): BUILD FIRST, HARDEN LATER
- Keep all existing checks (`verifyNoInternet`, `verifyNoOutboundIntents`, `verifyBackupDisabled`,
  strict lint, dependency verification). Do not remove them.
- No NEW security work until the hardening phases (`H1`–`H4`).
- Development uses **DEBUG builds only** on the phone. No release builds or signing until `H3`.
- Debug builds of CORE and LINK are signed with the existing persistent release keystore at
  `C:\Dev\lifeos-keys` (still debuggable), so H3 is an in-place upgrade. `check` must work without
  the keystore; only assemble/install of signed variants needs it.

## Global requirements (apply to every slice)
- Stack: Kotlin Multiplatform, Compose Multiplatform (Android + Desktop + iOS shared core), SQLDelight,
  SQLCipher (from Slice 2 behind `DbFactory`, fixed dev passphrase), kotlinx.serialization,
  kotlinx.coroutines, kotlinx-datetime, LiteRT-LM (via our small `LlmExecutor` interface:
  `LiteRtLmExecutor` on Android, `LlamaCppExecutor` on Desk — Koog dropped). Java toolchain 21.
- Stable versions only (no alpha/beta/RC). No experimental/opt-in Kotlin APIs (counts as non-stable).
  All versions pinned in `gradle/libs.versions.toml`. Gradle dependency verification on
  (`verification-metadata.xml`). Wrapper has `distributionSha256Sum`.
- `androidCore`: app id `com.vaultflow.core`, NEVER has `INTERNET`. `androidLink`: `com.vaultflow.link`.
- `minSdk` 31; `compileSdk`/`targetSdk` = latest stable installed (37.1).
- `:shared` targets: `androidTarget`, `jvm("desktop")`, `iosArm64`, `iosSimulatorArm64`
  (iOS targets build only on macOS; Windows build must not fail because of them).
- `commonMain` never uses `java.*`, `android.*`, or JVM-only libraries.
- No analytics, Firebase, crash reporting, or telemetry.
- All state changes via `EventStore.append()`; every `Event` is `Undoable` or `Irreversible`
  (compiler-enforced), and every `Undoable` has `inverse()`.
- Device-local `local_*` tables are NOT event-sourced, NOT synced, and NOT wiped by
  `rebuildProjections()`.
- Planner never receives untrusted text. `items`, `episodes`, `facts`, few-shot examples, and
  Morning Pack entries carry `caps` provenance; context builder includes only `USER`-provenance rows.
  AI output never writes state directly.
- Times stored UTC ms; `Asia/Kolkata` only for scheduling/display.
- Debug builds only until H3 (signed with persistent keystore at `C:\Dev\lifeos-keys`; `check`
  works without it). Test data must be synthetic.
- `.gitignore` must cover: build outputs, `local.properties`, `*.db`, `*.db-wal`, `*.db-shm`, `*.sqlite`,
  `*.age`, `/backups/`, `*.litertlm`, `*.gguf`, `*.onnx`, `*.bin`, `golden.md`, `/notes/`.

## Slice 1 — Project skeleton ✅
Modules `shared`, `androidCore`, `androidLink`, `desk`. Placeholder "Now" screen in each app reading a
string from `shared`. Compose Hot Reload = the one bundled with Compose Multiplatform (no separate
alpha plugin). `:shared` uses `com.android.kotlin.multiplatform.library` if AGP 9 requires it.
`:androidCore:verifyNoInternet` uses AGP Variant API (`onVariants` + `SingleArtifact.MERGED_MANIFEST`),
runs for every variant, FAILS if the merged manifest is missing or contains `INTERNET`;
`check` and `assemble<Variant>` depend on it. `androidCore` manifest `allowBackup=false`.
`local.properties` `sdk.dir` from `ANDROID_HOME` (git-ignored).
DONE WHEN: `./gradlew check` passes; adding `INTERNET` to `androidCore` makes the build fail;
`desk` runs with hot reload; `androidCore` installs on the phone.

## Slice 1.1 — Hardening ✅
Backup & extraction exclusion (`verifyBackupDisabled`), tightened outbound-intent/exported-component
guard (`verifyNoOutboundIntents` + allowlist), fail-closed release signing outside repo
(`C:\Dev\lifeos-keys`), R8 release builds + mapping archive, PGP verification + offline keyring,
strict lint & Kotlin warnings-as-errors, vector launcher icons, git pre-commit hook scripts,
`docs/SIGNING.md`, `docs/SETUP.md`, and `.gitignore` entries for `golden.md` and `/notes/`.
DONE WHEN: all hardening checks pass, negative test fails closed, and release APK installs.

## Slice 2 — Event core (ARCHITECTURE §2, §20)
- `Id` (UUIDv7 in `commonMain` using a CSPRNG from a stable KMP lib unless a stable stdlib API exists;
  no experimental/opt-in Kotlin APIs).
- `Hlc` stored as fixed-width text: 15-digit zero-padded `wallMs`, `'-'`, 5-digit zero-padded
  `counter`, `'-'`, `node`. Clock-skew guard: events with `wallMs > now + 24h` are quarantined
  (not applied) + warning card.
- `Actor`, `Command`, `sealed interface Event` with exactly two sealed children:
  - `Undoable` (abstract `inverse(): Undoable`). Update events carry per-field `before` and `after`;
    `inverse()` swaps them (pure, no DB lookup).
  - `Irreversible` (`CaptureReceived`, `ReminderFired`, `ActionRejected`, sync/ack-type events).
- Undo (`undo_of`, 30-day window) refused with a `ConflictNote` card if current field value != `event.after`.
- `events` table: adds `seq INTEGER NOT NULL` (per-node, gapless) and `v INTEGER NOT NULL` (schema version).
  Upcaster registry: old payload versions are upcast on read; stored bytes never rewritten.
- Payload encoding: JSON via `kotlinx.serialization`.
  `hash = SHA-256(canonical header fields || exact stored payload bytes)` — never re-serialize to verify.
- Schema split (schema only for unused tables):
  - Event-sourced synced read models: `events`, `items` (with `caps`), standalone `items_fts(id UNINDEXED, title, body)`
    maintained explicitly by Projector, `plan_blocks`, `reminders` (no `os_registered`; adds
    `device_affinity TEXT DEFAULT 'phone'`), `cards`.
  - Device-local `local_*` tables (NOT event-sourced, NOT synced, NOT wiped by `rebuildProjections()`):
    `local_alarm_registry`, `local_jobs`, `local_health`, `local_incidents`, `local_models`,
    `local_sync_peers`, `local_cards_dismissed`.
- `EventStore.append()` in one transaction (validate → id+HLC+seq → hash chain → insert →
  `Projector.apply`). Pure `Projector` derives all timestamps (`updated_at` etc.) from event HLC,
  never from `now()`. `rebuildProjections()` leaves `local_*` tables untouched. Field-level LWW via `field_hlc`.
- DB driver: SQLCipher from Slice 2 behind `DbFactory` with a fixed dev passphrase.
- Debug `signingConfig` uses the persistent keystore at `C:\Dev\lifeos-keys` (`check` works without it;
  only assemble/install of signed variants needs it).
DONE WHEN: property tests (≥1000 cases) `replay(log)==live state`, shuffled-order replay yields
identical read models, `inverse(inverse(e))==e` (for `Undoable` only), lexical sort == `Hlc.compareTo`,
hash chain detects tampering, skew quarantine works — all green; AND SQLCipher + FTS5 + JSON functions
are PROVEN working on the actual phone (with exact `adb` steps) and on Desk (JVM host tests alone don't count).

- iOS app shell: **blocked: needs macOS**.

## Autonomous build order (owner decision, 2026-12-25)
`3+4 (capture + reminders) → 5a+5b (planning inputs + planner) → 6 → 7 → 8a → 8b → 8c → 9a → 9b → 9c → 10 → H1 → H2 → H3 → H4`.

## Slice 3+4 — Capture → item → Now screen + Reminders (§4, §7, §18, §19, §21)
`CaptureHandler`: `CaptureReceived` → rule-based classifier → `ItemCreated`. `items` get `caps` provenance.
`cards` read model (`kind`, `ref`, `severity`, `created_at`, `dismissed`) for `ClarifyCard`, `ConflictNote`, warnings.
Deterministic `DateParser` (`Asia/Kolkata`): today, tomorrow, kal, parso, next friday, 5 baje, at 6pm,
in 2 hours, dd/mm. Rule: `"5 baje"` with no am/pm → 1–7 = PM, 8–11 = AM, 12 = noon (configurable).
Test data must be synthetic.
MVI screens in shared Compose UI: Now, Inbox, undo snackbar. Android Capture widget (Glance) +
Capture QS tile. Desk shows same screens.
DONE WHEN: capture from widget on phone appears on Now in < 300 ms (measured with an instrumented
timestamp; median + p95 reported over 20 captures) and can be undone; `DateParser` has ≥ 60 unit tests passing.

## Slice 4 — Reminders (§7, §19)
`ReminderEngine`; `setAlarmClock` / `setExactAndAllowWhileIdle`; `USE_EXACT_ALARM`;
`canScheduleExactAlarms()` fallback + warning card (`cards`).
`POST_NOTIFICATIONS` runtime request; `RECEIVE_BOOT_COMPLETED`.
Every new outbound-intent allowlist entry is scoped (file + symbol) with a one-line justification —
never loosen a guard regex.
Only the device matching `reminders.device_affinity` (default `'phone'`) arms OS alarms; armed state
lives in `local_alarm_registry(reminder_id, os_registered, request_code, armed_at)`.
Stable `PendingIntent` codes. Notification actions Done / Snooze 10m / Reschedule.
RRULE daily/weekdays/weekly in IST.
Re-arm on app start, `BOOT_COMPLETED`, `TIME_SET`, `TIMEZONE_CHANGED`, `MY_PACKAGE_REPLACED`.
Reminder invariant check only (count armed == count future reminders for this device's affinity).
`docs/TESTING_REMINDERS.md` with adb commands, including OnePlus battery-optimization on/off test.
DONE WHEN: on real phone a reminder fires while locked, after reboot, in forced Doze, and
OnePlus battery-optimization on/off results are recorded.

## Slice 5a+5b — Planning inputs + Day planner (§2.2, §8)
Combined per owner decision (2026-12-25).

### 5a — Planning inputs (§2.2, §8)
Goals, projects, habits, check-ins (energy 1–5), manual fixed events ("calendar-lite"), default
energy curve from config; minimal screens; all event-sourced.
DONE WHEN: planner inputs exist and are editable on phone + desk.

## Slice 5b — Day planner (§8)
Depends on 5a. Free slots, scoring, hard constraints, greedy + deterministic local search (seed=date),
"Not today" with reasons. Plan screen: timeline, drag, lock. Re-plan triggers.
DONE WHEN: ≥ 10 golden-day tests pass; invariants: no overlaps, deadlines respected; `scripts/test-all.ps1` stop-point report saved.

## Slice 6 — Desk + work sensor (§10, §17, §18)
Configurable hotkey command bar (default `Ctrl+Alt+Space`); JNA pinned for window/hotkey access.
Tray with current block, `WorkSensor` (Windows first), private-app title hashing, work timeline,
drift nudge (≤3/day), focus overlay.
DONE WHEN: a day of laptop use produces a correct work timeline.

## Slice 7 — LINK + pairing + sync (§3, §9, §19, §20)
`androidLink` gets `INTERNET` (only here); `PipeService` with signature permission; NSD `_vaultflow._tcp`;
byte pipe that never parses/logs payloads. CORE does `Noise_XXpsk3_25519_ChaChaPoly_BLAKE2s` — must pass
official Noise test vectors.
QR pairing with pinned keys: QR scan uses ZXing core only (no ML Kit / Play services); `CAMERA`
permission in CORE.
`HELLO`/`PUSH` carry per-node `seq` (gapless) and HLC; idempotent, `Hlc.recv`, LWW, `ConflictNote`,
clock-skew quarantine (>24h) tested.
Desk listener on LAN interface only. Peer state in `local_sync_peers`.
DONE WHEN: Noise vectors pass; simulated two-node test with drops/duplicates/reorder/partitions and
skewed clocks converges/quarantines; item created on phone appears on Desk; `scripts/test-all.ps1` two-device LAN sync stop-point report saved.

## Slice 8a — Model installer + LlmExecutor (§1, §3.1)
Model installer (LINK download or SAF pick, SHA-256 vs `models.json`).
Our own small `LlmExecutor` interface + `LiteRtLmExecutor` (Gemma 4 E2B on Android) +
`LlamaCppExecutor` (Desk `127.0.0.1` only). Go/no-go report. (Koog is dropped.)
DONE WHEN: one prompt round-trip on phone and desk, latency + RAM reported.

## Slice 8b — Plan DSL, Interpreter + safety gates (§5, §6, §20)
Loop-free, branch-free Plan DSL; static plan checker; Interpreter with `Cap` tracking; capability
policy (incl. `EXTERNAL-local`: allowlisted script IDs only, args must not have untrusted caps,
always `Ask`); tool registry exactly as §5; gates; `action_queue`.
Tested with `FakePlanner` / `FakeReader` (no model).
Safety suite ≥ 100 cases incl. provenance-laundering cases:
- malicious note → item → next-day planner context must not contain its text;
- malicious notification → fact → planner context must not contain it.
DONE WHEN: 100% Ask/Deny on safety suite; "delete all tasks" note cannot delete anything.

## Slice 8c — Brain wiring + Agent Console (§5, §6, §18)
Real planner/reader wiring via `LlmExecutor`; constrained JSON output (GBNF on `llama.cpp`;
strict parse + max 1 retry); Approvals UI; `SagaExecutor`; `agent_runs` + Agent Console.
DONE WHEN: end-to-end request runs on phone and desk with approvals, undo, and structured run trace.

## Slice 9a — Retrieval + Reflex (§12, §13)
Embeddings as BLOB + brute-force cosine, hybrid retrieval (standalone FTS5 + vector + entity, RRF),
Vault search; Reflex heads + calibration + trainer.
DONE WHEN: hybrid retrieval returns expected ranked items on synthetic corpus; Reflex heads
calibrate and log `(x_hash, head, p, decision)`.

## Slice 9b — Memory + Night Mind + backup (§11, §12)
Memory tiers + consolidation + governance (`facts` and `episodes` carry `caps` provenance);
`local_jobs` queue with leases; Night Mind DAG; phone fallback (no WorkManager network constraints in
CORE — charging + window only; LINK reports Desk reachability); Morning Pack by 06:15 (entries carry
`caps`); backup (`VACUUM INTO` → `age`) + weekly restore drill.
DONE WHEN: a full night run produces a Morning Pack and a verified backup.

## Slice 9c — Self-update (§15)
Self-update pipeline (eval gates → shadow → canary → promote → auto-rollback).
Judge sees only structural traces (tool names, arg shapes, outcomes, approve/reject/undo — never
content). Every prompt/few-shot candidate requires an owner approval card before shadow. Few-shot
examples come only from `USER`-provenance requests.
DONE WHEN: eval gates block regressing candidates and auto-rollback triggers on degraded canary.

## Slice 10 — Voice + connectors (§10, §16, §18, §19)
Health Connect, UPI notification parser (drop OTP/PIN before storage), usage stats, calendar
provider, battery/storage; rules engine with nudge budget; voice (Silero VAD → Moonshine /
whisper.cpp → Piper/Kokoro); `VoiceInteractionService` assistant; Next Action + Day Ring widgets,
Focus tile.
DONE WHEN: connectors ingest minimized synthetic/device signals with OTP/PIN dropped; voice
round-trip works offline on phone.

## H1 — Key wrapping + app lock + FLAG_SECURE (§2.4, §19)
SQLCipher is already wired from Slice 2. Rekey migration required: the dev passphrase is in git history, so H1 must `PRAGMA rekey` existing DBs to the Keystore-wrapped raw 256-bit key (migration + test). H1 also adds key wrapping (Android Keystore/StrongBox; Desk DPAPI/Keychain), biometric/device-credential lock, 15-min auto-lock, and `FLAG_SECURE` on sensitive screens.
DONE WHEN: DB rekey migration test passes; DB unreadable by a normal SQLite browser; app locks after timeout and requires auth.

## H2 — Guardian full (probes, safe mode, chaos) (§14, §20)
Heartbeats, invariants, incidents (`local_health`, `local_incidents`), repair ladder, safe mode after
2 failed starts, `GuardianWorker` every 15 min, Guardian sandbox probes + chaos test.
DONE WHEN: safe mode triggers after 2 forced crashes; chaos tests verify healing.

## H3 — Release builds, signing, PGP retry, release-only policy (§19)
Re-enable release builds and signing, retry unreachable PGP keys on another network, verify
reproducible release build and R8 mapping archival, document release-only policy.
DONE WHEN: release APKs build cleanly with full PGP verification where available and install on phone.

## H4 — Threat model, SBOM, final audit (§19, §20)
Generate SBOM per build; write `docs/THREAT_MODEL.md`; run full final security & invariant audit.
DONE WHEN: final audit passes (no `INTERNET` in CORE, no telemetry, all suites green).

## iOS app shell (on MacBook, any time after slice 5b)
`iosApp` module using shared Compose UI; Now/Inbox/Plan work against local DB.
Skip on Windows: mark "blocked: needs macOS" and move on.
DONE WHEN: app runs in iOS simulator on the MacBook.

- **2026-12-26 Saathi rebrand (owner):** name Saathi, lime theme + logo, Money removed from the UI (data kept), no "AI" wording, no sample data in production, responsive phone/Desk. CHANGELOG + ARCHITECTURE §18.
