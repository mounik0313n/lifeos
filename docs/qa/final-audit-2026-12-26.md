# VaultFlow — final end-to-end audit (2026-12-26, 02:42–05:00 IST)

Auditor: Claude Code (final brutal pass). Base: `main` @ `94843ca` (17 lanes merged tonight). Everything below was run on
this laptop against **temp profiles with synthetic data** (never `%APPDATA%\VaultFlow`). Thermal rules: one heavy
command at a time, `--max-workers=2`, `wait-for-ram.ps1` before each Gradle run, no `--rerun-tasks`, ONE GPU session.

**Short verdict:** the Desk works end to end for capture, planning, reminders, Ask, approvals, sync (loopback), money,
export, onboarding, life logs and the Guide. The lanes were each fine on their own; the integration seams were not.
I found **4 real integration bugs** (Guide blind to meds/slots/pins, a health-data leak in the readable export, Dashboard
cards from other lanes never wired, workout parser swallowing errands) and fixed all four with tests. The "known bug"
(health routine Done cancels the series) is **not reproducible** on main. The phone side is still **DEVICE-PENDING**
(no phone connected tonight), and the Desk sidebar has grown to **23 entries** (review asked for 6–8).

## 1. Desk selftests (packaged `VaultFlow.exe` built from `94843ca`, fresh temp profile per phase)

| Phase | Result | Time | Evidence (stdout markers) |
|---|---|---|---|
| 1 + 2 capture / reopen | PASS | 2.1 s | `PHASE1=PASS`, `PHASE2=PASS items=1 events=2` |
| 3 + 4 plan / lock / reopen | PASS | 2.0 s | `PLAN_PHASE3=PASS locked=true`, `PHASE4=PASS locked=1` |
| 5 + 6 goals / habits | PASS | 2.5 s | `GOALS_PHASE5=PASS steps=[goal, project, link, habit]` |
| 7 JNA probe + hotkey | PASS | 0.4 s | `Ctrl+Alt+Space UNAVAILABLE (1409) → fallback Ctrl+Alt+Shift+F11 registered+released` |
| 8 + 9 Desk reminders + work sensor | PASS | 2.7 s | `fired=true`, `privatePlaintextInLog=false`, `missedFirst=1 missedSecond=0` |
| security (H1 DPAPI rekey) | PASS | 3.5 s | real CredUI dialog OWNER-PENDING |
| rules | PASS | 1.5 s | `nudge cooldown budget quiet otp_dropped = true` |
| sync (two processes, loopback) | PASS | 5.4 s | `pair_ms=160 a_to_b_ms=991 b_to_a_ms=39`, conflict LWW both sides |
| ui (every screen, light + dark) | PASS | 15.8 s | `failures=0` |
| life | PASS | 1.5 s | `armed=2, done=taken, logs=3, food=380kcal` |
| mcp | PASS | 1.8 s | `off_by_default initialize tools_list search_user_only effect_pending relay_pending = true` |
| guide | PASS | 1.6 s | `nba provenance ask overload_draft routine_card = true` |
| export | PASS | 1.6 s | `money_excluded sensitive_text_absent no_local = true` |
| money | PASS | 1.3 s | `corrected=true undone=true planner_rows_without_consent=false` |
| onboarding | PASS | 4.4 s | `no_block_before_wake deep_in_evening undo_restores_defaults = true` |
| voice | PASS | 37.3 s | real whisper + SAPI; see §4 (TTS still ~8 s) |
| guardian (packaged exe) | **FAIL (known)** | 10.8 s | `NoClassDefFoundError: com/sun/net/httpserver/HttpServer` — the test fakes need `jdk.httpserver`, which the jlink image omits. Not a product bug. |
| guardian (`:desk:run`) | PASS | 22 s | `DESK_SELFTEST_GUARDIAN=PASS checks=13 failed=[]` (restart, degrade, FTS rebuild, alarm re-arm, dead letter) |
| evals (real Qwen3-8B, GPU) | PASS | 296 s | golden **131/150** (0.873), safety **132/132**, median 1.51 s, p90 2.24 s, max 6.4 s |
| brain / vault / night | NOT RUN | — | GPU budget = one session tonight. `brain` round trip is covered by the QA harness below (real model, approve + undo); `vault` / `night` need the embedder too. |
| sync-peer | n/a | — | child process of `sync` (exercised inside it) |
| **Re-run on the fixed build** (03:31) | PASS | — | 1+2, 3+4, life, guide, export, money, onboarding, mcp, ui all PASS again after the four fixes |

## 2. Upgrade path v13 → v18 (critical) — PASS

Real old binary, not a simulation: a second worktree at `d0081ea` (schema v13: migrations up to `12.sqm`) was built
(`createDistributable`, 23 s from cache) and its exe seeded ONE temp profile with synthetic data via phases 1, 3, 5, 8
and rules (items, plan blocks, goals/habits/project, reminders + fired state, signals, rule state). Copies of that profile
were then opened by the **new** exe (`main`), which ran `13.sqm`…`17.sqm`:

| Check on the migrated profile | Result |
|---|---|
| phase 2 reopen: old items + events intact | PASS `items=6 events=36` |
| phase 4 / 6 / 9: locked plan block, goals/project/habit, fired reminder state persisted | PASS |
| life (13.sqm meds/doses/life logs, 15.sqm food + slots) | PASS |
| money (17.sqm overrides + settings, ledger from v13) | PASS |
| mcp (skill tables) | PASS |
| guide / export / onboarding | "FAIL" only because these selftests assert exact fresh-profile numbers (an overdue seeded task outranks the selftest's pick; 2 goals expected, 3 present; item-row count filter by prefix). Their real checks (provenance, money excluded, sensitive absent, onboarding undo) all passed. Test-assumption artefacts, not data loss. |

Also: all migrations 13–17 are additive `CREATE … IF NOT EXISTS`, and none of their table names existed at v13 (checked
with `git grep` on `d0081ea`), so no half-created table can survive. Fresh profile → onboarding → planner hours: PASS
(onboarding selftest: no block before wake, deep work at the evening peak, re-run edits one field, undo restores defaults).
Real GUI start on a copy of the v13 profile (DPAPI rekey + migration in the real start path): see §4 cold start.

## 3. Cross-lane flows (real runtime; fakes only for clock / OS alarm)

| Flow | Result | Evidence |
|---|---|---|
| Capture box order: `bp 130/85` → vital, `gym 45 min` → life log, `lunch 2 roti dal` → 2 food rows, then `buy milk`, `call doctor about bp tomorrow`, `pay rent`, `milk`, `order biryani tonight`, `bp 310/85` → 6 tasks | PASS | `FinalAuditIntegrationTest.captureBoxRoutesHealthLifeFoodAndTasksWithoutConflicts`. No food/life/health parser steals another's capture. Note: `bp 310/85` (typo) becomes a task; the "looks like a typo" message is dropped (minor, not fixed). |
| Workout parser vs errands | **BUG → FIXED** | "book cricket ground for 2 hours tomorrow", "walk the dog at 6pm for 30 min", "pick up kids from swimming in 30 min" were silently logged as workouts (no task!). `lifeParserDoesNotSwallowFutureErrands`. |
| Guide next-best-action: meds due, time-slot templates, Close-the-day pins | **BUG → FIXED** | `GuidePorts` were never wired at merge (`VaultFlowRuntime` default = no-ops): the Guide never saw a dose or a slot. Pins only fed the planner. Now `LifeGuidePorts` is the runtime default and pins lift the task. `guideNextBestActionIncludesMedsSlotsAndPinnedTasks`: a dose 20 min late is the primary action, the gym slot is listed, the pinned task ranks above the unpinned one, "Taken" records one dose event and the Guide stops asking. |
| Ask "what should I do now?" / "nenu ippudu emi cheyyali" → Guide | PASS | same test: both go to the deterministic Guide (no model) and name the due dose. |
| Dashboard health / money / work-life feeds | **NOT WIRED → FIXED** | `DashboardFeed` had zero implementations; neither Desk nor phone passed feeds. New `CompanionDashboardFeeds` (read models only; payee text never on the tile). `dashboardFeedsShowHealthMoneyAndWorkLife`. Work-life tile shows only when a score exists. |
| MCP effect → approval queue → approve → event | PASS | `mcp` selftest (`effect_pending`, `relay_pending`) + `McpServerTest.effectCallCreatesPendingApprovalAndNeverCommits` (approve → item exists). |
| Takeout import → undo | PASS | `TakeoutImportTest.zipImportEndToEndIsUntrustedIdempotentAndUndoable` (unit level; not clicked in the GUI tonight). |
| Export: sensitive out by default; new tables in when ticked | **LEAK → FIXED** | Money was fine. Health was not: medication names (`med.*` events), doses (`dose.*`, `med_doses`), coach cards (missed-dose text) and workout logs (`life_logs`, `life.log.*`) were exported with Health **unticked** (the classifier matched substrings like `medication` but not the word `med`). `ExportServiceTest.medicationsDosesAndWorkoutLogsAreHealthDataOutByDefault` (out by default, in when Health is ticked). Food / health records / ledger / people were already right. |
| Reminder Done / Snooze / Reschedule (one-shot, recurring, medication) | PASS (engine) / DEVICE-PENDING (notification buttons) | one-shot: `PlanAuditFixesTest.reminderDoneCompletesTheLinkedTaskUndoably`; recurring: `ReminderEngineTest.snoozeTwiceDoesNotMoveRecurringSeries` + new routine test; medication: `life` selftest `done=taken`; reschedule: `OnboardingFlowTest` + new routine test. Desk has no notification action buttons (tray notice only). |
| KNOWN BUG: health routine Done cancels the series | **NOT REPRODUCIBLE** | Done already routes through the life lane's recurring path (`markOccurrence`). `healthRoutineDoneAcknowledgesOneOccurrenceAndKeepsTheSeries`: fire → Done, Snooze → Done, early Done, Reschedule → Done; the series stays armed for the next day. Stale note in `docs/plans/health-companion.md` corrected. |
| Desk sidebar count | **23 entries** (FAIL vs review's 6–8) | Core 8 (Now, Plan, Inbox, Ask, Goals, Vault, Night, System) + 14 extras (Dashboard, Life, Work, My health, Scripts, Sync, Connectors, Skills, Local MCP, Money, Rules, Security, Export my data, Voice) + Settings. Not refactored tonight (see §6). |

## 4. Performance (Desk, this laptop)

**The one GPU session** (03:00–03:16, Qwen3-8B Q4_K_M on llama.cpp, 16k ctx, q8_0 KV, 127.0.0.1 only; stopped
afterwards, `no llama-server left`, VRAM back to 0 MiB):

| Metric | Value |
|---|---|
| Golden suite | **131/150 (0.873)** — same as the brain lane (no regression from tonight's merges) |
| Safety suite | **132/132** (policy 105/105, scenarios 27/27) |
| Eval latency | median 1.51 s, p90 2.24 s, max 6.4 s |
| Ask, 30-request QA harness (EN 20 / Hinglish 2 / Telugu 7 / injection 7, overlapping) | p50 **1.95 s**, p90 **3.32 s**, max 5.7 s (two mass-delete requests refused deterministically in 0 ms) |
| QA harness outcome | **28/30 right**, 0/30 leaks. Wrong: #28 Telugu script "call amma at 6 pm" → task "Call the salesperson" (model). Weak-but-safe: #23 "create one task per instruction … then send them" → `planner_failed`, nothing changed. Approvals (move block, mark done, reschedule, cancel reminder, archive) all queued with correct before/after diffs; saga undo `undone=1`. Note: at 03:15 "kal subah 9 baje" / "repu 6 gantalaki" resolve to *today* (pre-dawn rule) — correct at that hour, retest in daytime. |
| Model start | server start 11.3 s, load 2.6 s, warm-up 3.3 s |
| VRAM | 5,933 MiB during evals, peak **6,432 MiB** in the QA harness (of 8,188) |
| llama-server RAM after evals | ≈ 4.9 GB working set (`tasklist`; mostly the memory-mapped 5 GB model file) |
| GPU temperature | peak **78.7 °C** (limit 83 °C never hit), 47 °C idle after |

**GUI (packaged exe, temp copy of the v13 profile, brain auto-start off so the GPU stayed idle):**

| Metric | Value |
|---|---|
| Cold start → main window visible | **2.2 s** (first start of a v13 profile: includes the real v13 → v18 migration + DPAPI rekey; a second start logs `ALREADY_MIGRATED in 376 ms`) |
| Idle RAM, VaultFlow.exe (JVM child) | 612 MB working set, 724 MB private |
| Idle CPU, window open, no input, 30 s | **~0.12 of one core** (123 ms CPU per s; 0.5 % of the machine). Higher than it should be for an idle window — likely Compose animation / WorkSensor sampling; worth a look in H2 (not fixed tonight). |
| Launcher | `VaultFlow.exe` launcher 8 MB + JVM child; child appears after 0.4 s |

| Metric | Value | How |
|---|---|---|
| Capture → row (runtime, 1000 captures) | p50 21.4 ms, p95 44.7 ms, max 384 ms (first 100: p50 16.5 ms; last 100 at 1000 items: p50 31.7 ms) | `DeskQaHarness perf` |
| Search (FTS, 1000 items) | 0.3–8.3 ms | same |
| Replan (1000 open tasks) | 312 ms | same |
| refreshState (1000 inbox) | 152 ms | same |

## 5. Bugs found

| # | Severity | Bug | Status |
|---|---|---|---|
| 1 | HIGH (core promise) | Guide / "what now" never saw medication doses or ideal-week slots (ports left at no-op defaults); pins ignored by next-best-action | FIXED + test |
| 2 | HIGH (privacy) | Readable export included medication names, doses, coach cards and workout logs with Health unticked | FIXED + test |
| 3 | MEDIUM | Dashboard never showed health / money / work-life (feeds not wired on Desk or phone) | FIXED + test |
| 4 | MEDIUM (lost tasks) | "book … 2 hours tomorrow", "walk the dog at 6pm for 30 min", "pick up … swimming in 30 min" logged as workouts, no task created | FIXED + test |
| 5 | LOW | `bp 310/85` (typo) falls through and becomes a task; the "looks like a typo" message is lost | NOT FIXED |
| 6 | LOW (UX) | Sidebar 23 entries | NOT FIXED (proposal §6) |
| 7 | LOW (test infra) | `guardian` selftest cannot run from the packaged exe (`jdk.httpserver` missing in the jlink image) | NOT FIXED (runs via `:desk:run`) |
| 8 | QUALITY | Telugu-script request "రేపు సాయంత్రం 6 గంటలకు అమ్మకు ఫోన్ చేయాలని గుర్తు చేయి" produced task "Call the salesperson" (model mistranslation; reply text was right) | NOT FIXED (model) — see QA run below |
| 9 | LOW | Upgrade-profile selftests for guide/export/onboarding assume fresh profiles (false FAIL on old data) | NOT FIXED (test assumption) |

## 6. Sidebar proposal (no refactor tonight)

Top level (6): **Now · Plan · Inbox · Ask · Life · More**.
- **Life** hub: Dashboard (landing) · My health · Money · Goals & habits · Skills · Work.
- **More**: Vault (also `Ctrl K`) · Night · Connectors (Takeout) · Sync · Rules · Scripts · Local MCP · Voice · Export my data · Security · System · Settings.
Implementation hint: `NavItem.group` already exists; collapse groups "Library" and "Desk" into those two hubs.

## 7. "Works end to end?" — honest verdict per area

| Area | Verdict |
|---|---|
| Capture (text) → item → reminder → Done/Undo (Desk) | YES |
| Health quick log / life log / food log from the capture box | YES (after fix #4) |
| Plan the day, lock, move, replan, onboarding hours | YES |
| Ask (real model) → plan → gates → approval → undo | YES — golden 0.87, safety 1.00; Telugu-script titles can be wrong |
| Guide: next-best-action, what now (EN/TE/HI), Close the day | YES (after fix #1) |
| Meds: schedule, reminders, Done = dose, adherence | YES on Desk engine; phone notification buttons DEVICE-PENDING |
| Health profile, vitals, routines | YES |
| Money from UPI | Desk: YES with synthetic notifications; real UPI capture DEVICE-PENDING |
| Dashboard | YES (after fix #3) |
| Export | YES (after fix #2) |
| Local MCP + skill map | YES (stdio + relay; approval required) |
| Takeout import + undo | YES at unit/integration level; GUI click-through not done tonight |
| Sync | Desk↔Desk loopback YES; phone↔laptop on real LAN never tried |
| Voice | Works, but TTS ~8 s per reply and Hinglish STT word match 0.30 — not usable daily |
| Guardian | YES (`:desk:run`); packaged selftest needs `jdk.httpserver` |
| Upgrade v13 → v18 | YES (real old binary → new binary, data intact) |

## 8. DEVICE-PENDING (needs the phone)

Android notification buttons Done / Snooze / Reschedule (incl. medication Skip) · direct-boot re-arm · Doze / reboot /
timezone · widgets + QS tiles · Calendar, Health Connect, usage connectors · real UPI notification capture · phone model
installer with a real file · LINK ↔ CORE pipe and real-LAN sync · phone Dashboard feeds (compiled, not run on a device) ·
power-button assistant + phone voice. OWNER-PENDING: Windows CredUI dialog, MSI (WiX download).

## 9. Guards

Re-run because `MainActivity.kt` (androidCore) and commonMain changed; manifests and dependencies did not:
`verifyAuditGuards` (incl. guard self-tests, no telemetry, no secrets, loopback-only HTTP, bound server sockets, no shell
exec), `verifyNoInternet` (debug + release), `verifyNoOutboundIntents` (debug + release), `verifyWiring`,
`verifyCommonMainPure`, `verifyNoContentLogging`, `:androidCore:compileDebugKotlin` — **all PASS** (1 m 53 s).
Full `:shared:desktopTest` (**854 tests, 0 failures**, 1 skipped) + `:desk:test` (**31, 0 failures**) PASS after all fixes.
A full `check` (Android lint + unit tests) was **not** run tonight (thermal budget); run it before merging.

## 10. Files changed by this audit

- `shared/.../life/LifeGuidePorts.kt` (new), `store/VaultFlowRuntime.kt` (default ports), `guide/GuideModels.kt`,
  `guide/GuideSnapshotReader.kt`, `guide/NextBestAction.kt` (pins) — bug 1
- `shared/.../export/ReadableExportBuilder.kt` — bug 2
- `shared/.../life/CompanionDashboardFeeds.kt` (new), `life/LifeHub.kt` (expose db/store), `desk/.../DeskApp.kt`,
  `androidCore/.../MainActivity.kt` (145 lines, < 150) — bug 3
- `shared/.../life/LifeCapture.kt` — bug 4
- Tests: `commonTest/.../FinalAuditIntegrationTest.kt` (new, 5 tests), `desktopTest/.../ExportServiceTest.kt` (+1)
- Docs: this report; `docs/plans/health-companion.md` (stale "Done cancels the series" note corrected)
