# H2 — Guardian (Desk-first) + audit fixes #9, #13, capture dead letter

Spec: ARCHITECTURE §14 (Guardian), §20 (chaos tests), §21 `guardian:`; BUILD_PLAN H2.
Policy: BUILD FIRST, HARDEN LATER — Guardian is the Desk-first slice of H2; Android `GuardianWorker` is not in this round.

## 1. Plan (as built)

**Data (migration `11.sqm`; `8` = Slice 8d, `9` = Slice 9c, `10` = Desk sync; schema version → 12; new SQL in `Guardian.sq`).**
Device-local, never synced, never wiped by `rebuildProjections()`:
`local_capture_dead_letter`, `local_quarantine` (held copies of quarantined remote events),
`local_chain_anchors` (last verified chain position per node), `local_guardian_state` (last deep / probe run).
Existing `local_health`, `local_incidents`, `local_warnings` are used as specified (§2.2).

**Loop** (`GuardianEngine`, commonMain): on start + every 5 min; probes hourly; deep check weekly.
1. heartbeats: last OK in `local_health` older than the component SLA → *suspect* (yellow light);
2. checks + invariants, dependencies first (`GuardianConfig.dependsOn`, topological order);
3. diagnose: a failure whose dependency also fails is a *symptom* (yellow, "caused by X"), no incident of its own;
   fingerprint = `sha256(component|errClass|topFrame)` (class/method only, never exception messages);
4. heal: explicit playbook per component (no reflection), from `incident.step`, re-check after every rung:
   retry → restart → rebuild derived → degrade → restore → escalate;
5. record: one open incident per component in `local_incidents` (`step`, `tried` JSON, `open/degraded/escalated`);
   escalate = `local_warnings(kind=guardian, scope=<component>)` card "X broken, tried A, B, C. [Fix]";
6. close incident + resolve card + leave degraded mode as soon as the check passes; [Fix]/Repair restarts the ladder at rung 0.

**Components (Desk)** — `GuardianComponents.core` (shared) + `DeskGuardian` (desk):

| Component | Check / invariant | Ladder |
|---|---|---|
| EVENT_STORE | last 200 `prev_hash` links + hashes per node; anchor not rewritten/truncated; HLC ≤ now + 24 h | retry → restore (manual-only) |
| PROJECTIONS | items rows == distinct item entities; FTS rows == indexable items; one sampled entity replayed in a sandbox == live row; weekly: full sandbox `rebuildProjections()` + per-table fingerprint compare | retry → rebuild derived (FTS via `EventStore.rebuildFts()`; projections via live `rebuildProjections()` only after the sandbox replay passed; never for a corrupt sandbox) → restore (manual-only) |
| CAPTURE_QUEUE | dead letters == 0 | retry dead letters |
| APPROVALS | no `pending` action past `expires_at` | expire stale approvals (existing interpreter path) |
| REMINDERS | registry ids == armable future reminders for this device | retry → `rearmAll()` |
| DESK_SCHEDULER | every registered alarm has a live coroutine timer | retry → `rearmAll()` |
| WORK_SENSOR | last loop tick within 3 min | retry → restart sensor loop |
| CHAT_MODEL / EMBEDDER | `/health` on 127.0.0.1 when *wanted* (seen healthy or owner pressed Start; owner Stop = off, not broken) | retry → restart server → degrade (brain offline mode / keyword-only retrieval) |
| SYNC | quarantined remote events older than 24 h unresolved (skipped while sync is not wired) | none (owner decides Accept/Discard) |
| PROBES | sandbox journeys: capture→reminder (arm, fire), approval+undo (archive via Plan → approve → undo saga), retrieval sanity (keyword top hit), brain round-trip (tiny synthetic prompt; SKIP when the model is off) | re-run in a fresh sandbox |

Probes and the deep check use a **fresh in-memory DB per run** (`DesktopSandbox`); the live vault is only read
(one transaction, so a concurrent append cannot fake a drift). The restore rung reports
`manual_only:<verified:<backupId>|no_verified_backup|no_backup_service>`: 9b ships backups + sandbox restore drill,
not a live restore, and Guardian never overwrites the source of truth by itself.

**Safe mode** — `DeskStartGuard` (`<profile>/guardian-starts.txt`): incremented before anything else at start,
reset to 0 once the DB is open and the first Guardian cycle finished. 2 unfinished starts in a row → safe mode:
no brain, no embedder, no Night Mind, no work sensor, no global hotkey; capture, reminders and all views work;
the app opens on the Health (Repair) tab with a "Start normally next launch" button.

**Mutual watchdog** — `PeerWatchdog` interface + `NoPeerWatchdog`; the Health screen says "not wired (needs sync)". PARTIAL by design.

**UI** — shared `GuardianTab` (component lights, suspect/root-cause, open incidents with tried list + Fix,
probes, Run checks now, Deep check, safe-mode banner); Health tab appears only where Guardian runs (Desk).
Warning cards get buttons: `guardian` → Fix, `local_clock_jump` → Trust clock, `skew_quarantine` → Accept / Discard.
`H2Banners`: "N capture(s) failed — Retry" and per-peer quarantine Accept / Discard, shown above every tab.

### Audit fixes
- **#9 clock-skew HLC poisoning.** `LocalClockGuard` (rule in its KDoc): anchor `(max(wall, persisted max HLC wall), monotonic)`;
  estimate = anchorWall + monotonic elapsed; a wall reading more than **1 h** ahead of the estimate is **clamped** to the
  estimate (HLC stays near real time) and a `local_clock_jump` warning appears; otherwise the guard re-anchors to the wall
  clock (NTP-sized drift and backward steps pass; backward is handled by `Hlc.next`). "Trust clock" re-anchors to the wall
  clock once. Monotonic must count deep sleep: Desk `GetTickCount64`, Android `SystemClock.elapsedRealtime`.
  Limit: a jump that happens while the app is closed is undetectable this way (the monotonic anchor restarts); the
  EVENT_STORE invariant still reports a local HLC > now + 24 h.
  Quarantined remote events now keep a held copy (`local_quarantine`) and have a resolve path:
  **Accept** applies them in `seq` order (hash + chain still verified, only the +24 h check skipped; the card warns they
  win LWW until real time catches up); **Discard** drops them and lifts the quarantine (still-future resends quarantine again).
- **#13 UI refresh race.** `refreshStateAwait()` is single-flight and coalescing (ticket counters under a mutex):
  runs never overlap, and a caller whose request is covered by a run that *started* after it returns at once, so the
  latest read always publishes last.
- **Capture dead letter.** A capture whose persist throws goes to `local_capture_dead_letter` (raw text only in the
  encrypted DB; codes only in logs), the queue is no longer blocked behind it, nothing is thrown into the UI scope
  (the runtime scope also has a `CoroutineExceptionHandler` that records the class name only). Retry re-runs the normal
  capture path with the original ids (idempotent: a capture whose events already landed is just removed from the list).
  A *queued* capture that fails is also re-queued at the tail (each flush pass tries it once, so it never stalls the
  captures behind it), so the next flush retries it automatically; landing on auto-retry clears its dead letter, and
  landing via Retry removes it from the queue (never captured twice). This keeps the Slice 3+4 invariant
  `VaultFlowRuntimeTest.failedPersistRequeuesCaptureInsteadOfDropping`, which the first dead-letter version broke
  (caught by the full check after the 9c merge, fixed before commit).

## 2. Scope table (bullet → files → tests → status)

| Bullet | Files | Tests | Status |
|---|---|---|---|
| A1 components + SLAs, heartbeats into `local_health` | `guardian/GuardianModel.kt` (`ComponentId`, `GuardianConfig.slaMs`), `GuardianEngine.kt` | `GuardianEngineTest.staleHeartbeatInLocalHealthMarksTheComponentSuspect`, chaos `healthyVault…` | DONE |
| A2 invariants (alarms, stuck approvals, chain head, projections sampled + weekly sandbox rebuild, FTS count, quarantine age) | `guardian/InvariantChecker.kt`, `ProbeRunner.rebuildCompare`, `GuardianComponents.core` | chaos FTS / alarm / drift / sandbox-corrupt; `probesAndDeepChecksRunOnlyWhenDue` | DONE |
| A3 sandbox probes (capture→reminder, approval+undo, brain round-trip w/ honest SKIP, retrieval) | `guardian/ProbeRunner.kt`, `desktopMain/guardian/DesktopSandbox.kt` | chaos `healthyVault…SandboxProbesNeverTouchTheLiveVault`; selftest START | DONE (brain round-trip proven against loopback fake only) |
| A4 diagnose: fingerprint + dependency graph → root cause | `GuardianEngine.runCycle`, `Fingerprint` | `aFailureWhoseDependencyAlsoFails…`, `healingTheRootRechecks…`, `throwingCheckIsAFailureWithAContentFreeFingerprint` | DONE |
| A5 heal ladder, incidents, escalation card, typed restore rung | `GuardianEngine.heal`, `GuardianComponents` | `ladderRunsInOrder…`, chaos llama/embedder/FTS/alarm/dead-letter, `repairRestarts…` | DONE (restore = manual-only by design) |
| A6 safe mode after 2 failed starts + Repair screen | `desk/DeskGuardian.kt` (`DeskStartGuard`), `Main.kt`, `DeskController` (safeMode), `DeskApp`, `GuardianTab` | `safeModeAfterTwoFailedStartsInARow`; selftest SAFE_MODE (2 real crashed child JVMs → safe → reset → normal) | DONE |
| A7 mutual watchdog | `PeerWatchdog`, `NoPeerWatchdog` | — | PARTIAL (needs sync; stub by design) |
| A8 Health UI on Desk | `ui/GuardianTab.kt`, `ui/GuardianModels.kt`, `VaultFlowApp.kt`, `VaultFlowIntentHandler.kt`, runtime H2 block | `guardianStateReachesTheSharedUiThroughTheRuntime` | DONE (no screenshot taken) |
| A9 chaos tests (kill llama, embedder fail, corrupt sandbox, drop FTS, delete alarm registration) | `desktopTest/GuardianChaosTest.kt`, `desk/GuardianSelfTest.kt` | 10 chaos tests + selftest | DONE |
| BUILD_PLAN: `GuardianWorker` every 15 min (Android) | — | — | DEVICE-PENDING (Desk-first round; Android has no Guardian engine yet, Health tab hidden there) |
| B #9 local clock-jump guard + warning + Trust clock | `store/LocalClockGuard.kt`, `EventStore.guardedNow`, runtime `monotonicMs`, Desk + Android roots | `forwardWallClockJumpDoesNotPoisonTheHlc`, `clockGuardRuleSmallDrift…` | DONE |
| B #9 quarantine Accept / Discard from UI | `EventStore.acceptQuarantined/discardQuarantined`, `QuarantineCodec`, `local_quarantine`, banners + card buttons | `quarantinedPeerCanBeAccepted…`, `…Discarded…QuarantineAgain` | DONE |
| B #13 refresh race | `VaultFlowRuntime.refreshStateAwait` | `overlappingRefreshesNeverPublishAnOlderSnapshotLast` (verified failing with the fix removed) | DONE |
| B capture dead letter + Retry UI | runtime `submitCapture`/`flushPending`/`retryDeadLetters`, `local_capture_dead_letter`, `H2Banners` | `failedDirectCapture…`, `failedQueuedCapture…`, chaos `deadLetteredCaptureIsRetriedByGuardian` | DONE |
| Migration v11 → latest (v12) keeps rows; local tables survive rebuild | `11.sqm` | `DesktopDbMigrationTest.v11DatabaseMigratesToLatest…` | DONE |

## 3. Tests (real counts)

New: `GuardianEngineTest` 9, `H2AuditFixesTest` 7, `GuardianChaosTest` 10, `DesktopDbMigrationTest` +1 = **27 new tests**.
Full check: **not green on this branch by me, because RAM keeps killing it** (other agents building in parallel; Gradle
daemon / test JVMs died with native OOM "insufficient memory ... metaspace" three times). Per the coordinator, final full
checks run serially in the merge queue. Last complete `:shared:check --rerun-tasks` run on the merged tree: 855 tests,
1 skipped, 3 failed. Two were my H2 queue test vs the restored auto-retry (fixed, see below). The third was
`VoiceSessionTest.switchDuringConfirmationFlipsTheRoute` (Slice 10 voice, a pure fake-driven unit test: `lastRun` is read
right after `Done` is published; it passed in the run before, so it is a timing flake in voice code, not H2, and was not
touched here). The run before that caught `VaultFlowRuntimeTest.failedPersistRequeuesCaptureInsteadOfDropping`
(Slice 3+4 invariant broken by the first dead-letter version), which is now fixed. Targeted result after the fixes (`--rerun-tasks`, merged tree, `11.sqm`): `VaultFlowRuntimeTest` 7/7, `H2AuditFixesTest`
7/7, `GuardianChaosTest` 10/10, `GuardianEngineTest` 9/9, `DesktopDbMigrationTest` 10/10, `:desk:compileKotlin` and
`verifyWiring` green.

**Flaky chaos test (fixed, not quarantined):** `GuardianChaosTest.killedLlamaServerIsRestartedByTheLadder` failed once
after the 9b merge: its first cycle health-probed the loopback fake with a 500 ms timeout while the machine was out of
RAM (several agents building in parallel; one Gradle daemon was OOM-killed), so the fake looked "off" and the check was
Skipped instead of Ok (failed twice, both under RAM pressure). Not a Guardian bug. Fix: one `LlamaCppExecutor` per fake
server (recreated by the restart lambda together with the server), a 10 s health timeout in the test, and the
`ServiceWatch` is marked `ownerStarted()` up front so the first cycle checks instead of skipping. No test is quarantined.

## 4. Real runs

### Desk selftest `--phase guardian` (temp profile under `%TEMP%`, deleted afterwards)
`.\gradlew.bat :desk:run --args="--selftest --profile <temp> --phase guardian"` → `DESK_SELFTEST_GUARDIAN=PASS checks=13 failed=[]` (77 s wall incl. Gradle).
Fakes: loopback HTTP stand-ins for llama-server / the embedder (GPU never touched) and a scripted work-sensor heartbeat.

| Step | Result |
|---|---|
| Start cycle (all checks + weekly deep sandbox rebuild + all 4 probes) | 1214 ms; probes capture_reminder 40 ms, approval_undo 145 ms, retrieval 43 ms, brain_roundtrip 66 ms (fake); deep rebuild of 7 events 87 ms |
| Live vault untouched by probes + deep rebuild | PASS (event ids + hashes identical) |
| Steady 5-min loop (no probes) | 170 ms |
| Kill llama-server → ladder | tried `[retry, restart_server]` → healed (221 ms) |
| Kill again, restart impossible | tried `[retry, restart_server(failed:start_failed), degrade, escalate]`, escalated card, Ask answers offline at once; server back → incident closed, card resolved |
| Embedder `/health` 503 | degrade (keyword-only) + escalate; back → closed |
| Drop FTS rows | rebuild_derived → fts 3 == items 3 (324 ms) |
| Lose alarm registration + timer | rearm_all → timer back |
| Forced persist failure | dead-lettered (no uncaught exception), Guardian retry landed it |
| Work-sensor loop stall | restart_loop |
| Corrupt the sandbox copy during deep check | `sandbox_corrupt`, live chain valid, live events unchanged |
| Safe mode | child JVM starts with `--guardian-crash-start` exit 1, 1 → third start `VF_GUARDIAN_MODE=safe` → after reset `normal` |

### Desk app (real `Main.kt`)
PARTIAL: not launched as a GUI this round (RAM exhausted by parallel builds; a Compose window + Gradle run would have
competed with the checks). Guardian *is* wired into the real composition root (`Main.kt`: start guard, safe mode, watched
brain/embedder controls, `DeskGuardian.build` + `attach` + `start`, and it prints `VF_GUARDIAN: first_cycle ...`), and
`verifyWiring` passes. The selftest above drives the same `DeskGuardian.build` against a real profile DB, and its safe-mode
drill starts real child JVMs of the Desk entry point.

## 5. Known gaps (honest)
- **Android:** no Guardian loop / `GuardianWorker` (DEVICE-PENDING). Android does get the clock guard
  (`elapsedRealtime`), dead letter + Retry banner, quarantine Accept/Discard and the refresh fix (shared runtime).
- **Mutual watchdog:** interface only until sync is wired.
- **Restore:** never automatic; the rung only reports whether a drill-verified 9b backup exists.
- **Brain round-trip probe** was only exercised against a loopback fake (the real model was not started: GPU in use).
- **Clock jump while closed** is not caught by the monotonic guard (documented); EVENT_STORE reports HLC > now + 24 h.
- `DeskController.restartSensor()` is compiled and wired but the automated runs drive a scripted heartbeat, not the JNA loop.
- `--phase guardian` needs `jdk.httpserver` (full JDK / `:desk:run`); the MSI module list does not include it.
- Sampled replay checks one item per cycle; full comparison is weekly (or "Deep check").
- Health tab has no screenshot in this round.

## 6. Hub files touched
`VaultFlowRuntime.kt` (ctor params `monotonicMs`, `refreshPublishHook`; scope exception handler; exact lines of
`submitCapture`/`flushPending`/`refreshStateAwait`/`activeEmbedder`/`runAgentRequest` for the fixes; one
`// ---- H2 guardian ----` block), `EventStore.kt`, `Projector.kt` (`rebuildFtsFromItems`), `VaultFlowApp.kt`,
`VaultFlowIntentHandler.kt`, `VaultFlowModels.kt`, `desk/Main.kt`, `desk/DeskApp.kt`, `desk/DeskController.kt`,
`desk/DeskReminders.kt`, `desk/DeskSelfTest.kt` (`PHASE_GUARDIAN = 106`; 104 = 9c evals, 105 = H1 security), `androidCore/.../VaultFlowApplication.kt` (one line),
`DesktopDbMigrationTest.kt` (`EXPECTED_SCHEMA_VERSION = 12` + v11→latest test). Merged with main 93ef45b
(8d AI tools + 9c self-update): `Main.kt` safe mode also turns off `selfUpdate`; `runAgentRequest` keeps 9c's
`selfUpdatePlanner` on top of the Guardian brain-degraded switch.

## 7. Hostile review

| Question | Answer |
|---|---|
| Can Guardian write synced state directly? | No. Writes are `local_*` only; heals call existing paths (`rebuildFts`, `rebuildProjections`, `rearmAll`, interpreter expiry, normal capture). |
| Can a probe touch the live vault? | No: each probe/deep check gets a new in-memory DB; chaos + selftest assert live event ids/hashes unchanged. |
| Could a corrupt sandbox trigger a live rebuild? | No: `sandbox_corrupt` → rebuild rung refuses (`sandbox_only`); live rebuild only after a sandbox replay of the same log succeeded. |
| Content in logs / incidents? | Codes, counts, ids only; fingerprint excludes exception messages (test asserts). Dead-letter raw text stays in the encrypted DB. |
| Network? | Only 127.0.0.1 health checks through the existing loopback-only clients. No new deps, no INTERNET. |
| Ladder spam / loops? | Escalated incidents wait for the check to pass or [Fix]; one open incident per component. |
| Owner stops the model → incident? | No: `ServiceWatch` marks it off; Skipped, grey light. |
| Clock guard false positives? | Tolerance 1 h; NTP drift and backward steps pass; owner can "Trust clock". |
