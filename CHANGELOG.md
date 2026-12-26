# Changelog

## Unreleased — Robustness: one engine bug no longer takes the phone down (2026-12-26)
- Phone start: rules, life, connectors, sync, Guardian schedule and brain now start one by one (`EngineStarter`); a failure logs `VF_APP ENGINE id=<id> state=FAILED reason=<Class>` and the rest keep running. `rules` / `life` / `connectors` are nullable and every caller handles null. The clean-start mark runs once the DB and reminders are OK, so one engine bug no longer sends the phone into safe mode.
- Shared runtime: only the DB open fails `awaitReady()` / shows "Couldn't open your vault". Each service after it (retrieval, capture, day plan, drafts, interpreter, sync, approvals, Ask, Guide) is isolated and reported as a code (`runtime.services`).
- Life / Dashboard errors show and log the exception class only ("Couldn't load Life (<Class>). Retrying…"); messages can carry content.
- New build guard `verifyIcuSafeRegex` (in `verifyAuditGuards`, fixtures `build-logic/guard-fixtures/regex-icu`): regex literals in commonMain / androidMain / androidCore / androidLink with a bare `{` or `}` that is not a quantifier fail the build (the JVM accepts them, Android's ICU throws). Debug hooks `REGEX_CHECK` and `ENGINE_STATUS`, both in `phone-test.ps1 -Smoke`.
- Phone background work: the 15-min Guardian / coach / rules tick and the sync tick moved from a non-wakeup AlarmManager repeat (never fired in Doze) to two WorkManager periodic jobs (`vf-guardian-tick`, `vf-sync-tick` with a CONNECTED network constraint; unique names, KEEP). The old alarm is cancelled.
- Desk: a 60 s listener health check re-binds a LAN / Tailscale listener whose socket died (it only re-bound on an address change before); the accept loop no longer spins on a closed socket. Sync screen shows a one-line Tailscale firewall / network-profile hint; `docs/sync-tailscale.md` gains a checklist (Private profile, no Block rule, no sleep, open LINK once, not excluded in Tailscale, Wi-Fi-off test). No new dependency, no migration, CORE manifest still has no INTERNET.

## Unreleased — Desk feature audit fixes (2026-12-26)
- Desk reminders: the tray menu now offers Done, Snooze 10 min and Reschedule (In 1 hour / Tonight / Tomorrow morning) for the reminder that just rang (§7; Windows toasts have no buttons). Same `ReminderEngine` paths as the phone, events only, undoable.
- Rules: the nudge budget and quiet hours now come from `desk-settings.json` (were always the defaults); the Rules page shows the real quiet hours.
- Ctrl 1–9 switches to the n-th sidebar entry, as Settings already promised (only Ctrl K worked).
- Setup's last step tells the truth about a hotkey another app owns, and about Tailscale sync.
- New `DeskRestartPersistenceTest` (settings, items, language, sync, mutes, reminder re-arm + Done/Snooze/Reschedule across a restart); phase 8 checks the tray actions. Full inventory: `docs/qa/desk-feature-audit-2026-12-26.md`. No new dependency, no migration.

## Unreleased — Personal patterns + call / mail metadata (2026-12-26)
- Dashboard "Patterns": up to 3 on-device insights from your own data (e.g. "You worked out on 0 of 6 days with over 3 h of meetings…"), each with "Based on N days", Clear/Possible, an optional one-tap habit or ideal-week slot, and Hide. Before 14 days: "Learning your patterns · N of 14 days". Pure deterministic engine (`shared/patterns/`), 12 fixed tests, ≥ 14 days, ≥ 5 per group, effect size ≥ 0.5; EN/TE/HI templates; no LLM.
- Phone: call-log connector (`READ_CALL_LOG`, metadata only, numbers hashed with a device salt) and mail-notification counts (hour + app only; title/text never read). No `READ_SMS`, no `INTERNET`. Guide adds the top insight to the next action's "why" only when relevant. Desk selftest `--phase patterns` (117). No new dependency, no migration.

## Unreleased — Sync when apart, over Tailscale (2026-12-26)
- Owner decision: Desk also listens on the Tailscale interface (100.64.0.0/10, fd7a:115c:a1e0::/48, or a private address on the adapter named "Tailscale"); never 0.0.0.0 or a public address. Same port, same Noise XXpsk3 responder. Sync screen: "Reachable over Tailscale: 100.x.y.z" + on/off.
- Pairing code: optional `tsHint` (old codes without it still parse; codes without Tailscale are unchanged). LINK connect order (shared `PipeDialOrder`, IP literals only): LAN hint (2.5 s) → NSD → tailnet hint → owner-typed "Laptop address (Tailscale)" (pairing screen, only when the code has no hint). Binder TX_OPEN gains an optional trailing fallback list (backward compatible both ways).
- Triggers no longer need the LAN: a peer with only a tailnet route is dialable; Desk keeps sync on with Tailscale alone. Routes are stored in the existing `lan_hint` column (`"<lan> ts=… addr=…"`): no migration. `scripts/sync-firewall.ps1` (dry run by default), `docs/sync-tailscale.md`. CORE manifest unchanged (no INTERNET).

## Unreleased — Calm Now (2026-12-26)
- Now (phone + Desk) shows at most one banner (danger first, else the guide message with Undo), ONE primary card (the guide's action with its buttons and "I'm stuck", else the next task with one quiet due/done row, no ring), the day strip (4 pills max) and a quiet "More for today · N" row. Capture is unchanged.
- New Today page ("More for today", tab id `TODAY`): the guide's alternatives, work-life, overload, close-the-day and routine cards, Up next + "N more in Inbox", and the Morning briefing. Phone: More sheet; Desk: More hub; both: the Now row. Pure split in `ui/NowLayout.kt` (`NowLayoutTest`). Guide logic and ids unchanged; no new dependency, no migration.

## Unreleased — Telugu / Hindi UI language switch (2026-12-26)
- Settings → Language (English / తెలుగు / हिन्दी), also step 1 of setup: one Undoable `profile.set` of `language` (USER). Nav, Now hero + guide buttons, capture box, snackbar Undo, Plan headers, Inbox empty state, Ask approvals, reminder notification actions (phone) and notices (Desk), onboarding titles and friendly dates switch language; task text never changes.
- Pure commonMain string table `ui/i18n/VfStrings.kt` (about 130 ids, English fallback) + `LocalUiLang`; `HumanFormat` takes a language. Translations are machine-drafted and need a native speaker's review (`docs/plans/ui-language.md`). No new dependency, no migration, system fonts (no bundled font).

## Unreleased — Desk polish: short sidebar, quieter idle, unusual readings (2026-12-26)
- Desk sidebar 23 → 7 items + Settings: Now · Plan · Inbox · Ask · Life · Vault · More. Life and More are list pages (every old screen is one click away; ids unchanged, so deep links and selftests still work). More shows the System problem count.
- Capture box: an unusual health reading ("bp 310/85") is no longer filed as a task silently. The text stays in the box with "looks unusual; nothing saved. Fix the numbers, or press Add again to save it as a task."
- Idle: the MCP relay and the single-instance focus watcher wait on a directory WatchService instead of waking every 300 / 500 ms (coroutine parks 402 → 113 and sleeps 59 → 0 per 30 s; steady idle 0.008 → 0.005 core). The ~0.10 core seen 60–90 s after start is JIT warm-up of the first start, not a loop.
- Packaged exe: `--selftest --phase guardian` prints `SKIP` (the test-only loopback fakes need `jdk.httpserver`, which the jlink image leaves out on purpose) instead of crashing; `:desk:run` still runs all 13 checks.

## Unreleased — Final end-to-end audit fixes (2026-12-26)
- Guide / "what should I do now" now sees medication doses and ideal-week time slots (the Guide ports were left at no-op defaults after the merge); Close-the-day pins lift the pinned task in next-best-action.
- Readable export: medications, doses, coach cards and workout logs now count as Health data and stay out unless Health is ticked (they leaked before).
- Dashboard shows My health (latest BP / BMI), Money (spent today, 7 / 30 days) and Work-life score tiles on Desk and phone.
- Capture box: errands with a future time ("book cricket ground for 2 hours tomorrow", "walk the dog at 6pm for 30 min") stay tasks instead of being logged as workouts.
- Report: `docs/qa/final-audit-2026-12-26.md`. No migration, no new dependency.

## Unreleased — Offline Google bridge: Google Takeout import on Desk (2026-12-26)
- Desk → Connectors → "Import from Google Takeout" (.zip or extracted folder, optional watch folder that only offers): Tasks → task items, Calendar `.ics` → planner fixed events for 60 days (RFC 5545 subset with RRULE/EXDATE/RECURRENCE-ID, time zones → IST), Keep → notes, Fit daily CSV → `health.daily` signals (last 30 days), Contacts `.vcf` → new synced `people` table (names + relation; phone/email opt-in). Migration `13.sqm`.
- Imported rows carry `IMPORT:google.*` caps (never USER, never planner context); idempotent re-import; "Undo import" reverts the import's saga. Zip-slip, per-file/total size and UTF-8 checks; nothing extracted to disk. No network, no new dependency. Plan: `docs/plans/connectors-google.md`.

## Unreleased — Local MCP server (Desk, stdio) + skill map & guide (2026-12-26 overnight)
- `VaultFlow.exe --mcp --profile <dir>`: hand-written MCP (JSON-RPC 2.0) over stdio, no socket, no new dependency. 14 registry tools; every effect (even CREATE) is queued for owner approval with actor `mcp:<client>`; reads return USER-provenance rows only (`[from note]` markers). OFF by default (Desk → Local MCP). Per-call profile lock, or a DPAPI file relay to the running Desk. Ids-only log. Selftest phase `mcp` (112). Docs: `docs/mcp.md`.
- Skill map: `skill.*` Undoable events folded in memory (no migration), evidence from WorkSensor repos / USER habits / goals / logged practice, target presets, gap analysis, weekly practice-plan DRAFT (accept → tasks), progress, next 3 actions; Skills screen on Desk + phone (More).

## Unreleased — GUIDE: "what should I do now?", routines, close the day, work-life (2026-12-26 overnight)
- Now: "DO THIS NOW" = deterministic next-best-action across plan blocks, due/overdue tasks, meds, habits, time slots, meeting prep, energy/sleep, screen time, breaks, shutdown, weekend, skills and approvals, with a why-line, one-tap buttons and up to 2 alternatives; "I'm stuck" → 3-step next-hour plan + split into subtasks.
- "Your day doesn't fit" card (capacity, double-booking, impossible deadlines, too many P3, med × meeting) with a fix queued for approval; morning / midday / shutdown / weekly routines (cards + drafts only, nudge budget, quiet hours, toggles); Close the day (Tomorrow / Pick day / Someday / Done / Drop, pin tomorrow's top 3 → planner userPin); work-life score; protect evening.
- Ask: "what should I do now" / "nenu ippudu emi cheyyali" / "ab kya karu" answered deterministically (no LLM). Desk selftest `--phase guide`. No migration, no new dependency. Phone DEVICE-PENDING. Plan: `docs/plans/guide-agentic.md`.

## Unreleased — Health profile + companion (2026-12-26 overnight)
- New shared "My health" screen (Desk sidebar, phone More): profile (height, weight log, BMI with Asian or WHO cut-offs, waist, age/sex, activity, blood group), conditions (presets + free text), allergies, emergency card (phone only if typed), doctor visits with follow-up reminder.
- Vitals log (BP/pulse, sugar fasting/after-meal/random, weight, SpO2, temperature, mood/energy) with 30-day sparklines and gentle out-of-range cards (user-set or condition-aware ranges). Quick log from the capture bar: "bp 130/85 vachindi", "sugar 110 fasting", "weight 72.5", "mood 4" (deterministic parser; ordinary captures untouched).
- Suggested daily targets (steps, water, protein g/kg, sleep) with the formula shown and "Not medical advice"; kidney/heart conditions → ask your doctor. Condition-aware reminders (opt-in) through the existing reminder engine.
- Companion: morning (sleep, energy) and evening (mood + one private line) check-ins; weekly "how you're doing". Health data reaches Ask only with the new consent toggle (default off); journal lines never do. All events Undoable. Migration `19.sqm.pending (rename to 19.sqm once 13–18 land)` (to be numbered at merge). Plan: `docs/plans/health-companion.md`.

## Unreleased — Phone connectors: Calendar, Health Connect, Usage stats (2026-12-25 overnight)
- Calendar (CalendarContract, `READ_CALENDAR`): meetings for today + 14 days become planner fixed events (SENSOR caps, never planner context); the plan avoids them and re-plans when one is added (ContentObserver + hourly).
- Health Connect (`connect-client:1.1.0`, daily aggregates only): steps, sleep, resting HR, exercise minutes; 30-day hot tier; a short night lowers the day's energy curve by 1.
- Usage stats (`PACKAGE_USAGE_STATS`): hourly per-app minutes → daily social/video/work/other screen time.
- Morning Pack: meetings today, last night's sleep, yesterday's steps, screen time. `get_stats`: health + screen-time averages (SENSOR caps). Settings → Connectors section. Phone harness CONNECTORS section. No migration. Android parts DEVICE-PENDING. Plan: `docs/plans/connectors-health-calendar.md`; Google options: `docs/plans/connectors-google.md`.

## 0.9.0 — Desk evening round: voice, tools, self-update, sync, H1/H2/H4, rules, QA fixes (2026-12-25)
Desk-first; phone side paused (DEVICE-PENDING). Status words follow `docs/PROGRESS.md`; details in each `docs/plans/*.md`.
- Slice 9a + 9b (earlier today, no entry until now): hybrid retrieval with EmbeddingGemma + Vault tab + Reflex heads; job queue, Night Mind DAG, memory tiers, Morning Pack, age v1 backup + restore drill (PARTIAL: F/H not implemented, no phone fallback).
- Slice 10 Desk voice (PARTIAL): offline whisper.cpp STT (pinned b5907 CPU build) + SAPI TTS, deterministic voice routing, push-to-talk. Slow on CPU; selftest flaky in QA.
- Slice 8d: executors for `list_day`, `get_stats`, `propose_plan` (draft → accept/undo), `draft_reply`, `ask_user`, and Desk-only allowlisted `run_script`/`open_workspace` (always Ask). Migration `8.sqm`.
- Slice 9c (PARTIAL): versioned brain (prompts, few-shots, Reflex heads), golden/regression/safety/perf gates, owner approval, shadow → 20 % canary → promote → monitor → auto-rollback. Migration `9.sqm`.
- Slice 7b (PARTIAL): in-app Desk sync — one site-local IPv4 listener (OFF by default), QR/code pairing with one-time PSK, 5 s/15 min/syncNow triggers with backoff, conflict notes, Sync tab. Loopback-tested only. New dependency `com.google.zxing:core:3.5.4` (Desk). Migration `10.sqm`.
- H4 (PARTIAL): `docs/THREAT_MODEL.md` (T1–T38), deterministic CycloneDX SBOM in `check`, new guards (`verifyNoTelemetry`, `verifyCommonMainPure`, `verifyLoopbackHttp`, `verifyServerSocketsBound`, `verifyNoShellExec`, `verifyNoSecretsInRepo`, `verifyCoreManifestPermissions`, `verifyNoContentLogging`), `scripts/final-audit.ps1`. Fixed dependency guards that had checked zero coordinates. No reproducibility verdict.
- H1 Desk (PARTIAL): DPAPI-wrapped raw SQLCipher key with crash-safe in-place rekey, key out of the JDBC URL, app lock on start + 15 min idle, Windows password unlock, Android `FLAG_SECURE` (code only). Android Keystore not built.
- H2 Desk (PARTIAL): Guardian heartbeats, invariants, sandbox probes, heal ladder, incidents, safe mode after 2 failed starts, Health tab; audit fixes #9 (local clock-jump guard), #13 (refresh race), capture dead letter, quarantine Accept/Discard. Migration `11.sqm`. Mutual watchdog is a stub.
- Slice 10 shared (PARTIAL): rules engine with safe expressions, shared 3/day nudge budget + quiet hours, Desk drift nudges through it, UPI/bank parser that drops OTP/PIN/CVV before storage, ledger read model. Migration `12.sqm`. No Android connectors yet.
- Desk UX fixes + QA pass: single-instance lock, `awaitReady()` no longer hangs on DB failure, DateParser QA-01..04, ranked Now (max 7), Morning Pack uses today's plan, honest `--phase night` verdict, capture p50 at 1000 items 37–41 → 20.5 ms.
- Brain quality rounds 1+2 (PARTIAL): Ask on by default, dates resolved by code, replies built from real outcomes, `create_habit`/`move_block`/`cancel_reminder`, target matching, duplicate reminder/item reuse, neutral titles + phishing warning for untrusted creates. QA set ≈ 4.0/5 (self-scored), golden 122/150, safety 117/117.
- Docs: PROGRESS/HANDOFF/FLOWS rewritten for main @ `6bd1266`; MILESTONES record correction for overstated claims (8/8 valid, voice PASS, night PASS).

## 0.8.0 — Desk round: Slices 5a, 6, 8a (Desk) + 8c, audit fixes (2026-12-25)
- Audit fixes: sync cursor, key pinning, socket timeouts, DateParser false positives, atomic Desk migrations, honest replay test, ghost reminders after undo (incl. Android receiver).
- Slice 5a: goals, projects, habits + streaks, task editor + mark done, overdue tasks first, block Start/Done/Skip, skip-twice and overrun re-plan triggers.
- Slice 8a+8c (Desk): free local brain — llama.cpp `llama-server` on 127.0.0.1 + Qwen3-8B Q4_K_M, SHA-256-pinned installer, LlmPlanner/LlmReader with constrained JSON, Ask tab with companion reply, approvals + SagaExecutor.
- Slice 6 (Desk): JNA work sensor, Work tab, drift nudges, tray, global hotkey command bar, focus overlay, Desk reminders. New dependency: JNA 5.19.1 (hashes checked against Maven Central).

## 0.7.0 — Slice 5b: DayPlanner wired to a real Plan tab (2026-12-25, PARTIAL)
- Event-sourced day plan (`plan.proposed`, `plan.block.updated`, `fixed.created`/`fixed.deleted`, `checkin.recorded`), migration `2.sqm` (v2 → v3), `PlanProjector` (per-field LWW), exhaustive `Projector` dispatch.
- `DayPlanService` + shared Compose `PlanTab` (timeline, long-press drag with 15-min snap, ±15, lock/unlock, fixed events, energy 1–5, Re-plan, "Not today", undo); shared `VaultFlowIntentHandler` used by Android and Desk.
- `DayPlanner` fixes: started blocks immovable, deep-work cap counts only deep blocks, 30-min default estimate. Deferred: goals/projects/habits, overrun/skip-twice triggers.

## 0.6.1 — Slice 7: Noise XXpsk3 + Desk↔Desk TCP sync (2026-12-25, PARTIAL)
- Added `NoiseXXpsk3Handshake` (`Noise_XXpsk3_25519_ChaChaPoly_BLAKE2s` on `bcprov-jdk18on:1.87`, passes the official `cacophony.txt` vector), `DesktopTcpSyncServer`/`Client` with pinned-key check, `PairingQrPayload` codec, SQL `LIMIT` delta push, `local_warnings` on rejected events, and `DeskToDeskSyncE2ETest` (real localhost TCP + Noise).
- `androidLink` now declares `INTERNET` and a signature-guarded `PipeService` (stub only; no socket/NSD/byte pipe yet). `VaultFlowRuntime` constructs `SyncSession`, but no app invokes sync yet.

## 0.6.0 — Slice 7 (Sync protocol) & Slice 8b (Plan DSL + Safety suite) (2026-12-25)
- **Slice 7 (HOST-DONE):** Added `SyncMessage` (`Hello`/`Push`/`Ack`) and `SyncSession` enforcing gapless per-node `seq`/`prev_hash`, never advancing `last_ack_seq` past held/quarantined events, and `SyncSimulationTest` (drops, duplicates, reorder, partitions, >24h skewed clocks). Noise `XXpsk3_25519_ChaChaPoly_BLAKE2s` vectors, ZXing QR, `androidLink` `PipeService`, and LAN two-device test remain `OWNER-PENDING`/`DEVICE-PENDING`.
- **Slice 8b:** Added exact `ARCHITECTURE §5` `ToolRegistry`, loop-free/branch-free `Plan` DSL, `StaticPlanChecker`, `CapabilityPolicy` (incl. `EXTERNAL_LOCAL` script allowlist), `PlannerContextBuilder` (`USER`-only provenance isolation), and `SafetySuiteTest` (**105 cases**, **100% Ask/Deny**, incl. provenance laundering).

## 0.5.0 — Slice 6: Desk + work sensor (2026-12-25)
- Added pure `WorkSensor` (30 s → 5 min buckets, idle tracking, SHA-256 title hashing for `privateApps`, configurable `Ctrl+Alt+Space` hotkey, empty default private-app list per owner decision, drift nudge ≤ 3/day budget) and `WorkSensorTest` (4/4 passing).

## 0.4.0 — Slice 5a+5b: Planning inputs + Day planner (2026-12-25)
- Added `DayProfile` (owner defaults: `06:30–22:30` IST, `deep_work_max = 240 min`, energy high `09–12`, dip `14–16`, medium `16–19`), `DayPlanner` (free slots with 10m meeting buffers, scoring, hard constraints, greedy + seeded local search ≤ 200 iters, `"Not today"` reasons, immovable locked/past blocks), and 12 golden-day invariant tests (`DayPlannerTest`).

## 0.3.0 — Slice 3+4: Capture → item → Now screen + Reminders (2026-12-25, HOST-DONE, PHONE-PENDING)
- **Fix pass:** atomic capture→reminder for explicit future times (+ bell icon in UI); `Rrule` anchored to scheduled `fire_at` (never `firedAt`) and snooze creates a separate one-shot reminder; `selectMissedReminders` handled once on `rearmAll` (notif + `ReminderFired` + advance recurring); single-mutex `VaultFlowRuntime` flush loop + 1000-iter concurrency test + undo-during-flush await; `refreshState`/`dismissCard` off main thread + debug `StrictMode`; explicit expected IST results in `date_phrases.txt` (`53/53` exact match); dropped unused param in `LaunchIntentSanitizer`; updated `PHONE_TESTS.md` with real UI captures, missed-reminder test, and `StrictMode` check.
- Added deterministic `DateParser` (`Asia/Kolkata` via `IstTime.OFFSET`, `"5 baje"` 1–7 PM / 8–11 AM / 12 noon configurable, past bare time → tomorrow, `"raat 12"`/midnight → 00:00 next day, same-weekday → next week, `"next <weekday>"` → coming weekday, date-only → 23:59 IST `hasExplicitTime=false`, ambiguous → `null`) with 79 `DateParserTest` tests + 53/53 non-personal `date_phrases.txt` corpus coverage.
- Added `NodeId` (persistent per-install `[a-zA-Z0-9_]+`), `VaultFlowRuntime` (single encrypted DB open off main thread with `Dispatchers.IO`, non-blocking in-memory capture queue with pre-assigned `itemId`, zero-duplicate flush, undo of queued capture), `CaptureHandler` (atomic `RecordCapture` + `CreateItem`, `USER` caps), `LaunchIntentSanitizer` (ignores incoming text extras), and shared MVI `VaultFlowApp` (Now & Inbox tabs, Undo snackbar, synced `cards` + device-local `local_warnings`).
- Added `Rrule` (`DAILY`, `WEEKLY`, `WEEKLY;BYDAY=...` in IST), `selectArmableReminders` (excludes placeholder/cancelled/past/wrong-affinity reminders), and `ReminderEngine` (deterministic FNV-1a request codes, `canScheduleExactAlarms()` fallback writing `local_warnings`, `rearmAll`, `checkInvariant`, `onFired`, `markDone`, `snooze10m`, `reschedule`).
- Added Android `VaultFlowApplication`, `CaptureWidget` (Glance `1.2.0`), `CaptureTileService`, `AndroidAlarmScheduler`, `ReminderReceiver`, `ReminderActionReceiver`, `SystemEventsReceiver` (`BOOT_COMPLETED`, `TIME_SET`, `TIMEZONE_CHANGED`, `MY_PACKAGE_REPLACED`), `VF_CAPTURE_LAT` latency logging (`TAP_TO_INPUT` & `SUBMIT_TO_ROW`), and Desk persistent DB under `%APPDATA%\VaultFlow\vaultflow.db`.
- Added `docs/plans/slice-3-4.md`, `docs/TESTING_REMINDERS.md`, and `docs/PHONE_TESTS.md`.

## 0.2.0 — Slice 2: Event core (2026-12-25)
- Added `Id` (UUIDv7 in `commonMain` via `crypto-rand`), fixed-width `Hlc` (with counter-overflow bump), `Actor`, `CapSource`, compiler-enforced `Undoable`/`Irreversible` events with payload-level `inverse()`, canonical SHA-256 `EventHasher` (`"vf-event-v1"` prefix), `UpcasterRegistry`, SQLDelight `2.4.1` schema (`events`, synced read models, standalone `items_fts`, `local_*` incl. `local_warnings`), `EventStore` (single-writer mutex, 30-day undo window, `ConflictNote`, skew quarantine hold), pure per-field LWW `Projector` (placeholder row for out-of-order updates), SQLCipher drivers (`sqlcipher-android:4.22.0`, `willena:sqlite-jdbc:3.53.4.0`), persistent-keystore debug signing, configuration-cache-safe `verifyNoPrereleaseDeps`, Kotest property tests (1000 iterations each on `desktopTest` + `testAndroidHostTest`), and debug-only `VF_DB_PROBE` proven `PASS` on OnePlus 13 and Desk.

## 0.1.4 — Docs realignment v2 (2026-12-25)
- Docs-only realignment: dropped Koog in favor of our own `LlmExecutor` interface (`LiteRtLmExecutor`, `LlamaCppExecutor`); adopted persistent keystore debug signing for CORE/LINK (`check` works without keystore) and SQLCipher from Slice 2 with a dev passphrase; redesigned Event model (`Undoable`/`Irreversible`, pure `before`/`after` undo, `seq` + `v` + upcaster registry, JSON payloads, canonical hash, fixed-width HLC, skew quarantine, shuffled replay test); split device-local `local_*` tables from synced event-sourced read models; switched `items_fts` to standalone FTS5; added `caps` provenance isolation for planner context and `cards` read model; split Slices 5→5a/5b and 8→8a/8b/8c; reduced H1 scope; aligned iOS shell after Slice 5b; added hostile self-review and milestone raw-output/XML requirements.

## 0.1.3 — Chore: build-logic convention plugins + audit gaps (2026-12-25)
- Extracted `verifyNoInternet`, `verifyNoOutboundIntents`, `verifyBackupDisabled`, `verifyReleaseSigning`, and `archiveReleaseMapping` into `build-logic/` convention plugins (`vaultflow.android.app-common`, `vaultflow.android.core-guards`), slimming `androidCore`/`androidLink` build scripts. Made all custom tasks configuration-cache compatible (verified via `--configuration-cache`, not enabled by default), recorded `kotlin-dsl` plugin checksums + unreachable key `51FBF517CE6D6B80`, and documented KGP `2.4.21` deprecation in `docs/HANDOFF.md`.

## 0.1.2 — Docs realignment: build first, harden later (2026-12-24)
- Reordered build plan & progress (Slices 2–10, hardening phases H1–H4, iOS app shell after slice 5), adopted DEBUG-ONLY development rule until H3, added `docs/REVIEW_CHECKLIST.md`, wired self-review into `/build`, updated `AGENTS.md`, `docs/ARCHITECTURE.md` §0, `docs/HANDOFF.md`, `docs/MILESTONES.md`, `docs/SETUP.md`, and `docs/SIGNING.md`.

## 0.1.1 — Slice 1.1: Hardening (2026-12-24)
- Added full backup/device-transfer exclusion + checks (`androidCore`, `androidLink`), tightened outbound-intent/exported-component guard + allowlist (`androidCore`), fail-closed release signing via `C:\Dev\lifeos-keys` + `scripts/create-release-key.ps1`, R8 release builds + mapping archive, PGP signature verification + exported offline keyring, strict lint/Kotlin warnings-as-errors, vector launcher icons, git pre-commit hook scripts, `docs/SIGNING.md`, `docs/SETUP.md`, and `.gitignore` entries for `golden.md` and `/notes/`.

## 0.1.0 — Slice 1: Project skeleton (2026-12-24)
- Added KMP skeleton (`:shared`, `:androidCore`, `:androidLink`, `:desk`) with shared `NowScreen`, Gradle 9.9.4 wrapper (`distributionSha256Sum`), strict `verification-metadata.xml` (769 components), AGP 9 `verifyNoInternet` check on `:androidCore`, `withHostTest {}` on `:shared`, Compose Multiplatform 1.13.0, and `compileSdk 37.1`.
