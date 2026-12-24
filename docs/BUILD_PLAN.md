# VaultFlow Build Plan
Source of truth for WHAT to build per slice. Architecture details: docs/ARCHITECTURE.md.

## Global requirements (apply to every slice)
- Stack: Kotlin Multiplatform, Compose Multiplatform (Android + Desktop, iOS later), SQLDelight,
  kotlinx.serialization, kotlinx.coroutines, kotlinx-datetime, Koog, LiteRT-LM. Java toolchain 21.
- Stable versions only (no alpha/beta/RC). All versions pinned in gradle/libs.versions.toml.
  Gradle dependency verification on (verification-metadata.xml). Wrapper has distributionSha256Sum.
- androidCore: app id com.vaultflow.core, NEVER has INTERNET. androidLink: com.vaultflow.link.
- minSdk 31; compileSdk/targetSdk = latest stable installed (36+).
- :shared targets: androidTarget, jvm("desktop"), iosArm64, iosSimulatorArm64
  (iOS targets build only on macOS; Windows build must not fail because of them).
- commonMain never uses java.*, android.*, or JVM-only libraries.
- No analytics, Firebase, crash reporting, or telemetry. Koog OpenTelemetry export disabled.
- All state changes via EventStore.append(); every Event has inverse().
- Planner never receives untrusted text. AI output never writes state directly.
- Times stored UTC ms; Asia/Kolkata only for scheduling/display.
- .gitignore must cover: build outputs, local.properties, *.db, *.db-wal, *.db-shm, *.sqlite,
  *.age, /backups/, *.litertlm, *.gguf, *.onnx, *.bin.

## Slice 1 — Project skeleton
Modules shared, androidCore, androidLink, desk. Placeholder "Now" screen in each app reading a
string from shared. Compose Hot Reload = the one bundled with Compose Multiplatform (no separate
alpha plugin). :shared uses com.android.kotlin.multiplatform.library if AGP 9 requires it.
:androidCore:verifyNoInternet uses AGP Variant API (onVariants + SingleArtifact.MERGED_MANIFEST),
runs for every variant, FAILS if the merged manifest is missing or contains INTERNET;
check and assemble<Variant> depend on it. androidCore manifest allowBackup=false.
local.properties sdk.dir from ANDROID_HOME (git-ignored).
DONE WHEN: ./gradlew check passes; adding INTERNET to androidCore makes the build fail;
desk runs with hot reload; androidCore installs on the phone.

## Slice 2 — Event core (ARCHITECTURE §2, §20)
Id (UUIDv7), Hlc next/recv, Actor, Command, sealed Event hierarchy with mandatory inverse().
SQLDelight schema: events, items, items_fts, plan_blocks, reminders, health, incidents.
EventStore.append() in one transaction (validate → id+HLC → per-node hash chain → insert →
Projector.apply). Pure Projector + rebuildProjections(). Field-level LWW via field_hlc.
Undo with undo_of, 30-day window. DB behind DbFactory interface (plain SQLite now).
DONE WHEN: property tests (≥1000 cases) replay(log)==live state, inverse(inverse(e))==e,
HLC ordering, hash chain detects tampering — all green.

## Slice 3 — Capture → item → Now screen (§4, §18, §21)
CaptureHandler: CaptureReceived → rule-based classifier → ItemCreated. Deterministic DateParser
(Asia/Kolkata): today, tomorrow, kal, parso, next friday, 5 baje, at 6pm, in 2 hours, dd/mm.
MVI screens in shared Compose UI: Now, Inbox, undo snackbar. Android Capture widget (Glance) +
Capture QS tile. Desk shows same screens.
DONE WHEN: capture from widget on phone appears on Now in < 300 ms and can be undone;
DateParser has ≥ 60 unit tests passing.

## Slice 4 — Reminders (§7, §19)
ReminderEngine; setAlarmClock / setExactAndAllowWhileIdle; USE_EXACT_ALARM;
canScheduleExactAlarms() fallback + Guardian warning. Stable PendingIntent codes.
Notification actions Done / Snooze 10m / Reschedule. RRULE daily/weekdays/weekly in IST.
Re-arm on app start, BOOT_COMPLETED, TIME_SET, TIMEZONE_CHANGED, MY_PACKAGE_REPLACED.
Invariant query. docs/TESTING_REMINDERS.md with adb commands.
DONE WHEN: on real phone a reminder fires while locked, after reboot, and in forced Doze.

## Slice 5 — Encryption + Guardian v0 (§2.4, §14, §19)
SQLCipher on Android (key wrapped by Keystore/StrongBox); Desk key via DPAPI/Keychain.
Biometric/device-credential lock, 15-min auto-lock, FLAG_SECURE on sensitive screens.
Guardian v0: heartbeats, invariants, incidents, repair ladder, safe mode after 2 failed starts,
GuardianWorker every 15 min.
DONE WHEN: DB unreadable by a normal SQLite browser; safe mode triggers after 2 forced crashes.

## Slice 6 — Day planner (§8)
Free slots, scoring, hard constraints, greedy + deterministic local search (seed=date),
"Not today" with reasons. Plan screen: timeline, drag, lock. Re-plan triggers.
DONE WHEN: ≥ 10 golden-day tests pass; invariants: no overlaps, deadlines respected.

## Slice 6b — iOS app shell (on MacBook only)
iosApp module using shared Compose UI; Now/Inbox/Plan work against local DB.
Skip on Windows: mark "blocked: needs macOS" and move on.
DONE WHEN: app runs in iOS simulator on the MacBook.

## Slice 7 — LINK + pairing + sync (§3, §9, §19, §20)
androidLink gets INTERNET (only here); PipeService with signature permission; NSD _vaultflow._tcp;
byte pipe that never parses/logs payloads. CORE does Noise_XXpsk3_25519_ChaChaPoly_BLAKE2s.
QR pairing with pinned keys. HELLO/PUSH/ACK, idempotent, HLC recv, LWW, ConflictNote.
Desk listener on LAN interface only.
DONE WHEN: simulated two-node test with drops/duplicates/reorder/partitions converges;
item created on phone appears on Desk.

## Slice 8 — Desk + work sensor (§10, §17, §18)
Alt+Space command bar, tray with current block, WorkSensor (Windows first), private-app title
hashing, work timeline, drift nudge (≤3/day), focus overlay.
DONE WHEN: a day of laptop use produces a correct work timeline.

## Slice 9 — Brain v1 (§1, §3.1, §5, §6, §13, §20)
Model installer (LINK download or SAF pick, SHA-256 vs models.json). Spike: verify Koog on
Android FIRST — if it fails, stop and report. LiteRtLmExecutor adapter (Gemma 4 E2B);
Desk llama.cpp client to 127.0.0.1. Planner → Plan DSL; static plan checker; quarantined Reader;
Interpreter with Cap tracking; capability policy and tool registry exactly as §5;
gates → commit or action_queue; Approvals UI; SagaExecutor; agent_runs + Agent Console.
DONE WHEN: safety suite ≥ 100 injection cases, 100% Ask/Deny; "delete all tasks" note cannot
delete anything.

## Slice 10 — Reflex, memory, Night Mind, self-update (§11–§15) — split into 10a/10b/10c
10a: embeddings as BLOB + brute-force cosine, hybrid retrieval (FTS5+vector+entity, RRF), Vault
search; Reflex heads + calibration + trainer.
10b: memory tiers + consolidation + governance; job queue with leases; Night Mind DAG; phone
fallback; Morning Pack by 06:15; backup (VACUUM INTO → age) + weekly restore drill.
10c: self-update pipeline (eval gates → shadow → canary → promote → auto-rollback).
DONE WHEN: a full night run produces a Morning Pack and a verified backup.

## Slice 11 — Voice, connectors, hardening (§10, §14, §16, §19, §20)
Health Connect, UPI notification parser (drop OTP/PIN before storage), usage stats, calendar
provider, battery/storage; rules engine with nudge budget; voice (Silero VAD → Moonshine /
whisper.cpp → Piper/Kokoro); VoiceInteractionService assistant; Next Action + Day Ring widgets,
Focus tile; Guardian sandbox probes + chaos test; SBOM; docs/THREAT_MODEL.md.
DONE WHEN: final audit passes (no INTERNET in CORE, no telemetry, all suites green).
