# Slice 6 — Desk work sensor, timeline, drift nudge, tray, hotkey bar, focus, Desk reminders

Date: 2026-12-25 · Status: **IMPLEMENTED — PARTIAL (see §2)** · Spec: ARCHITECTURE §2.2 (`signals`), §7 (Flow D), §10 (signals, nudge budget), §17 (Desk work sensor), §18 (Desk mirrors screens + hotkey command bar), §21 (nudges config) · BUILD_PLAN "Slice 6" ("DONE WHEN: a day of laptop use produces a correct work timeline")

## 1. Where things stood (verified in code before starting)
- `WorkSensor` existed only as a pure aggregation helper with tests; no probe, no persistence, no caller. It was on `wiring-allowlist.txt`.
- There was no `signals` table, no signal event, no Desk tray, hotkey, focus window, Desk reminders or settings file. Desk `Main.kt` opened one window with the shared `VaultFlowApp` and ran self-test phases 1–4.
- Reminders on Desk: `VaultFlowRuntime` already had `deviceAffinity` and an `onReminderScheduled` callback, but Desk used affinity `phone` and nothing armed timers, so Desk captures with a time never fired on Desk.
- At branch time there was no "mark task done" runtime command (Slice 5a) and no real brain wired into Desk (Slice 8a/8c). After merging main (Slice 5a + lead audit fixes), `/done` uses the new `runtime.doneBlock`; `/ask` still has no brain.
- **Merge with main (Slice 5a + audit fixes):** main's `3.sqm` is Slice 5a (schema v4) and `4.sqm` is Slice 8c (schema v5), so this slice's migration is **`5.sqm` (schema v5 → v6)**. Main's Slice 8a+8c brain is merged too: Desk passes `DeskBrainControl.wiring()` as `brain`, and `/ask` uses `runtime.runAgentRequest(request)`. Plan events now carry ids only, so Desk resolves block titles from `items`/`habits` by id (`blockTitle()` in `WorkDrift.kt`). Desk self-test phases 5/6 are main's goals phases; this slice's phases are **7, 8, 9**.

## 2. Final scope table
| # | Bullet | Files | Tests | Status |
|---|---|---|---|---|
| 1a | Foreground window + process exe + idle (JNA, Windows) behind `ForegroundWindowProbe` | `desk/.../JnaForegroundWindowProbe.kt`, `shared/.../engines/WorkSensor.kt` | `DeskSelfTest` phase 7 (real JNA probe, non-empty window, prints lengths/sha8 only); fakes in `WorkFlowE2ETest` | DONE (Windows). macOS/Linux probe: not built — the JNA probe returns `null` off Windows, so the sensor records nothing there |
| 1b | 30 s samples → 5-min buckets → `work.activity{app, title\|titleHash, repo, branch, seconds, minutes}`; idle > 2 min = no activity; private apps hashed (SHA-256), no repo | `WorkSensor.kt` (`WorkBucketing`, `WorkSensor`) | `WorkSensorTest` (6), `WorkFlowE2ETest` | DONE |
| 1c | Git repo/branch from `.git/HEAD` of configured repo roots (no process spawn; `gitdir:` pointer for worktrees); repo matched to window title by whole-token name | `JnaForegroundWindowProbe.kt` (`GitHeadReader`), `DeskSettings.kt` (`GitHead`) | `DeskSettingsTest.gitHeadParsing`, `repoMatchingUsesWholeTokensAndLongestName`, E2E repo assertions | DONE |
| 1d | Persist via Irreversible `signal.recorded` → `signals` read model with `ttl_until`; untrusted provenance `SENSOR:desk.work` | `events/SignalEventPayload.kt`, `store/SignalCommand.kt`, `store/SignalProjector.kt`, `Work.sq`, `5.sqm`, `Projector.kt`/`EventStore.kt` (dispatch only) | `SignalProjectionPropertyTest` (1000 cases), `EventCodecTest` sample, `DesktopDbMigrationTest` (v2→v5, v3→v5, new v4→v5) | DONE |
| 1e | WorkSensor wired into the Desk composition root; removed from `wiring-allowlist.txt` | `desk/.../Main.kt` → `DeskController.kt` → `WorkSensorRunner` | `verifyWiring` (in `check`), self-test phase 8 | DONE |
| 2 | Desk-only Work tab: today's buckets merged into spans (private titles as `#hash8`), planned vs actual per plan block | `shared/.../engines/WorkTimeline.kt`, `desk/.../WorkPanel.kt`, `DeskApp.kt` | `DriftRuleTest.timelineMerges…`, `plannedVsActual…`, `WorkFlowE2ETest` | DONE (logic + UI code); on-screen rendering OWNER-PENDING (M3) |
| 3a | Drift rule: current plan block whose task has a project (or an active focus session on it) + ≥ 10 min distraction in the last 15 min → nudge | `shared/.../engines/WorkDrift.kt` (`DriftRule`, `DriftNudgeEngine`), `WorkSensorRunner.kt` | `DriftRuleTest` (8 drift tests), `WorkFlowE2ETest` (3) | DONE (logic). With Slice 5a merged, the TaskEditor can link a task to a project, which arms the rule; otherwise only an active focus session does (G1) |
| 3b | Distraction list (defaults `youtube`, `reddit`, `x.com` in browser titles), budget ≤ 3/day, quiet hours 22:30–06:30 IST, counted in device-local `local_nudges` | `WorkDrift.kt`, `DeskSettings.kt`, `Work.sq` | `budgetOfThreePerDayIsEnforced`, `quietHoursWrapMidnightInIst`, E2E `budgetCapsAtThree…`, `quietHoursAndIdle…` | DONE |
| 3c | "Stop suggesting this" per distraction key (`local_nudge_mutes`), undo via "allow again" in the Work tab | `WorkDrift.kt`, `DeskTray.kt`, `WorkPanel.kt` | `mutedKeyIsIgnored…`, E2E mute/unmute | DONE (logic); tray click OWNER-PENDING (M2) |
| 3d | Tray notification for the nudge | `DeskTray.kt` (`TrayState.sendNotification`) | none automatable | OWNER-PENDING (M2) |
| 4 | Tray with current block (title + time left); menu Open / Quick capture / Start focus / Quit; closing main window hides to tray | `DeskTray.kt`, `DeskApp.kt` | none automatable | OWNER-PENDING (M1) |
| 5a | Global hotkey (default Ctrl+Alt+Space, configurable), JNA `RegisterHotKey` on a dedicated message-loop thread | `desk/.../GlobalHotkey.kt`, `DeskSettings.kt` (`HotkeyParser`) | `DeskSettingsTest.hotkeyParsing`; self-test phase 7 registers + releases the real hotkey | DONE (mechanism proven). **On this laptop the default Ctrl+Alt+Space is already owned by another app** (phase 7: `RegisterHotKey` fails with Win32 error 1409 = ERROR_HOTKEY_ALREADY_REGISTERED; the fallback Ctrl+Alt+Shift+F11 registers + releases fine). Desk shows a "Hotkey unavailable" notice; the owner must pick another combo in `desk-settings.json` or free it. Key press → window OWNER-PENDING (M4) |
| 5b | Command bar: plain text = capture (existing `submitCapture`), `/plan` = re-plan, `/focus`, Esc closes | `shared/.../engines/DeskCommand.kt`, `desk/.../CommandBarWindow.kt` | `DeskCommandHandlerTest`, `DeskSettingsTest.commandParsing` | DONE (logic); window OWNER-PENDING (M4) |
| 5c | `/done` = mark the current plan block done via Slice 5a `runtime.doneBlock` (block progress + task done + re-plan trigger, undoable); stops focus on that block | `DeskCommand.kt`, `DeskController.kt` | `DeskCommandHandlerTest` (task status `done`, block progress `done`, focus stopped) | DONE (after merging main) |
| 5d | `/ask <text>` → `runtime.runAgentRequest(text)` (Slice 8a+8c, assistant skill, serialized); shows the reply, the run summary, or "Local model not running" when the brain is offline | `DeskCommand.kt` (`askBridge`), `DeskController.kt` | `DeskCommandHandlerTest` (null bridge → honest message, bridge → forwarded) | DONE (wiring). The real model round trip is covered by main's `--phase brain` self-test, not by this slice |
| 6 | Focus overlay: always-on-top title + countdown, Pause/Resume/Stop; no new state outside events (timer is in-memory only) | `shared/.../engines/FocusSession.kt`, `desk/.../FocusOverlayWindow.kt` | `DeskSettingsTest.focusTimerStartPauseResumeStop` | DONE (logic); window OWNER-PENDING (M5) |
| 7a | Desk `AlarmScheduler` on coroutine timers (wall-clock re-checked every ≤ 30 s, so sleep/clock jumps are caught) | `shared/.../engines/CoroutineAlarmScheduler.kt` | `DeskReminderFlowTest` (3) | DONE |
| 7b | Fire → existing `ReminderEngine.onFired` (ReminderFired event, recurrence re-arm) + tray notification | `desk/.../DeskReminders.kt` | `DeskReminderFlowTest`, self-test phase 8 | DONE (engine path); tray notification rendering OWNER-PENDING (M2) |
| 7c | Desk node uses `device_affinity = desk`; Desk captures schedule with `desk`; phone reminders never armed on Desk; re-arm all on start; missed reminders shown once | `Main.kt`, `DeskReminders.kt` | `DeskReminderFlowTest.rearmAllArmsOnlyDeskAffinityAndReportsMissedOnce`, self-test phases 8–9 (two processes) | DONE |
| 8 | Settings JSON in the profile dir (`desk-settings.json`): hotkey, repo roots, private apps, distraction apps, browser apps, quiet hours, budget (hard-capped at 3), drift threshold, sample interval; defaults written if missing, broken file never overwritten, errors shown | `shared/.../engines/DeskSettings.kt`, `desk/.../DeskProfile.kt` | `DeskSettingsTest` (4 codec tests) | DONE |

| 9 | Lead-audit fix 1 — ghost reminders: armable/missed queries and `onFired`/`armSingle` skip (and disarm) reminders whose item is deleted; capture batches carry saga id = capture id, and `undoCapture` also undoes the batch's `reminder.scheduled` (→ `reminder.cancelled`, `undo_of` set) and calls the new `onReminderCancelled` runtime callback (Desk disarms its timer) | `VaultFlow.sq`, `5.sqm` (`ev_saga` index), `ReminderEngine.kt`, `CaptureHandler.kt`, `VaultFlowRuntime.kt`, `DeskReminders.kt`, `Main.kt` | `ReminderSafetyTest.deletedItemReminderIsNeverArmedFiredOrMissed`, `undoCaptureAlsoUndoesItsReminderAndDisarms` | DONE in shared + Desk. **Android: PARTIAL** — `androidCore` (not edited, per instruction) does not wire `onReminderCancelled` and `ReminderReceiver` posts its notification without checking `onFired`'s new `Boolean`; the ghost's OS alarm is dropped at the next `rearmAll`, but until then a fire still shows "Reminder due" on the phone. Two-line follow-up in androidCore |
| 10 | Lead-audit fix 2 — concurrency: one `Mutex` around arm / disarm / rearmAll / onFired / markDone / snooze / reschedule; `onFired` idempotent (already-fired occurrence, cancelled, deleted item, or delivery > 1 min before current `fire_at` → returns `false`, records nothing); missed scan ignores reminders due in the last 2 min (`MISSED_GRACE_MS`) and arms them instead (fire at once, never "missed") | `ReminderEngine.kt`, `VaultFlow.sq` | `ReminderSafetyTest.reminderDueWithinGraceIsFiredNotMissed`, `concurrentOnFiredAndRearmAllRecordExactlyOneFire` (60 rounds on `Dispatchers.Default`: 2× rearmAll + 5 concurrent fires → exactly one `ReminderFired` per reminder, recurring series advanced once) | DONE. Mutex is per engine instance (one per process on both apps) |

**Slice status: PARTIAL.** Logic, persistence and wiring are done and tested; everything that only a human can see (tray, notifications, hotkey press, overlay, close-to-tray) is OWNER-PENDING with the steps in §7; `/ask` depends on the local model running; drift nudges need a project on the task (TaskEditor, Slice 5a) or an active focus session.

## 3. Design

### 3.1 Event + read model
- `SignalRecordedPayload` (`signal.recorded`, **Irreversible**): `source`, `kind`, `at`, `data: JsonObject`, `ttlUntil`, `sensitivity`. A recorded observation cannot be "undone"; it expires by TTL.
- `RecordSignalCommand` is a new `Command` subclass in its own file; `EventStore` gets one `when` branch (entity `signal`), `Projector` one dispatch branch to the internal `SignalProjector` and one `clear()` call in `clearSyncedReadModels`. Both `when`s stay exhaustive.
- `signals(id PK, source, kind, at, data, ttl_until, node, sensitivity, hlc)`. Projection is an upsert where the **earliest HLC wins** on an id collision, so in-order, shuffled and duplicate replays converge (property-tested). Timestamps come only from the payload/HLC, never `now()`.
- Caps: every work signal carries `SENSOR:desk.work`, i.e. not USER provenance — window titles can never reach planner context.
- Device-local, not event-sourced, not wiped by `rebuildProjections()`: `local_nudges` (one row per shown nudge; the per-IST-day budget counts rows) and `local_nudge_mutes` (per distraction key).
- Migration `5.sqm` (schema 5 → 6, after main's Slice 5a `3.sqm` and Slice 8c `4.sqm`) only creates the three tables + indexes (+ `ev_saga` on `events`).

### 3.2 Sensor pipeline (one tick every `sampleIntervalSec`, default 30 s)
`JnaForegroundWindowProbe.sample()` → `ForegroundSample(app exe, title, idleMs)` → `WorkSensorRunner.tick()` adds repo/branch (`GitHead.matchRepo` over `GitHeadReader.heads()`), feeds `WorkSensor.onSample` (closes the previous bucket when the bucket changes, or on `closeIfStale`), which appends one `RecordSignalCommand` per `(bucket, app, title|hash, repo, branch)`. The runner then asks `DriftNudgeEngine.evaluate` with projected + live (still open) activities.
Private apps: title replaced by SHA-256 hex before it leaves `WorkBucketing.sanitize`, and repo dropped (it is derived from the title). The plaintext never enters an event (asserted in tests and self-test phase 8).

### 3.3 Drift rule (`DriftRule.decide`, pure)
Order: no current block → no project and no focus → quiet hours (IST, wraps midnight) → budget used (≥ 3) → count distraction seconds per key in `[max(blockStart, now − 15 min, lastNudgeAt), now]`, ignoring muted keys → nudge if any key ≥ threshold (10 min). Window starting at the last nudge gives a natural cooldown. A distraction = app name equals a key, or a browser app whose title contains a key; hashed titles can never match.

### 3.4 Desk composition
`Main.kt` (≈50 lines): profile → node id → `DeskNotices` → `DeskReminders` → `VaultFlowRuntime(deviceAffinity = "desk", onReminderScheduled = reminders::onScheduled)` → `DeskController(JnaForegroundWindowProbe())` → `DeskApp` (main window with VaultFlow | Work tabs, tray, command bar, focus overlay). `DeskController` owns the sensor loop, hotkey, focus timer and reminder start-up; it writes only device-local tables and the settings file directly.

### 3.5 Desk reminders
`CoroutineAlarmScheduler` implements the existing `PlatformAlarmScheduler` with one actor coroutine; each armed reminder is a job that sleeps `min(remaining, 30 s)` and re-checks the wall clock (laptop sleep / clock change safe). Exact vs inexact are the same on Desk. On fire → `ReminderEngine.onFired` (existing ReminderFired path, recurrence re-arm) → tray notice. On start → `rearmAll` (missed reminders reported once, because `onFired` marks them fired).

## 4. Files
New shared: `events/SignalEventPayload.kt`, `store/SignalCommand.kt`, `store/SignalProjector.kt`, `sqldelight/.../Work.sq`, `sqldelight/.../5.sqm`, `engines/{WorkDrift,WorkTimeline,WorkSensorRunner,FocusSession,DeskCommand,DeskSettings,CoroutineAlarmScheduler}.kt`; rewritten `engines/WorkSensor.kt`.
New desk: `DeskApp.kt`, `DeskController.kt`, `DeskProfile.kt`, `DeskReminders.kt`, `DeskSelfTest.kt` (phases 1–4 moved verbatim from `Main.kt`, + 5–7), `DeskTray.kt`, `CommandBarWindow.kt`, `FocusOverlayWindow.kt`, `GlobalHotkey.kt`, `JnaForegroundWindowProbe.kt`, `WorkPanel.kt`.

### Hub files touched (and why)
| File | Change | Why |
|---|---|---|
| `shared/.../store/Projector.kt` | ctor takes `WorkQueries`; 1 dispatch branch; 1 `signals.clear()` | project `signal.recorded`; rebuild clears signals like other synced read models |
| `shared/.../store/EventStore.kt` | 1 `when` branch for `RecordSignalCommand`, `ENTITY_SIGNAL`, pass `workQueries` | append the new command |
| `desk/.../Main.kt` | rewritten as thin composition root | wiring; self-test moved to `DeskSelfTest.kt` |
| `desk/build.gradle.kts` | `implementation(libs.jna)`, `implementation(libs.jna.platform)` | Win32 calls (desk only) |
| `gradle/libs.versions.toml` | `jna = "5.19.1"` + 2 libraries | pinned version |
| `gradle/verification-metadata.xml` | +2 components (jar + pom sha256 each) | dependency verification |
| `wiring-allowlist.txt` | removed `WorkSensor` | now wired |
| `shared/src/desktopTest/.../DesktopDbMigrationTest.kt` | schema version 4, drop Slice 6 tables when building old shapes, new v3→v4 test | migration coverage |
| `shared/src/desktopTest/.../EventCodecTest.kt` | `SignalRecordedPayload` sample | every payload subtype must round-trip |
| `shared/src/commonTest/.../WorkSensorTest.kt` | rewritten for the new API | old API removed |
| `scripts/test-all.ps1` | runs Desk self-test phases 7–9 (after main's goals phases 5–6) | slice self-test |
| `shared/.../engines/ReminderEngine.kt` | Mutex, idempotent `onFired(): Boolean`, ghost skip, missed grace, `disarm`; `armSingle` now `suspend` (androidCore already calls it inside a coroutine, so it compiles unchanged) | lead-audit fixes 1 + 2 |
| `shared/.../capture/CaptureHandler.kt` | `sagaId = captureId` on the capture batch | find the batch's reminder on undo |
| `shared/.../store/VaultFlowRuntime.kt` | `onReminderCancelled` param (last, default null); `undoCapture` undoes the batch's reminders | lead-audit fix 1b |
| `shared/.../sqldelight/.../VaultFlow.sq` | `ev_saga` index, `selectEventsBySaga`, `isReminderItemDeleted`; deleted-item + already-fired filters on `selectArmableReminders`, deleted-item filter on `selectMissedReminders` | lead-audit fixes |

### New dependency
`net.java.dev.jna:jna:5.19.1` and `net.java.dev.jna:jna-platform:5.19.1` (latest stable on Maven Central at time of writing), desk `runtimeClasspath` only. Recorded with `.\gradlew.bat --write-verification-metadata sha256,pgp --dry-run :desk:dependencies --configuration runtimeClasspath`; the generated dry-run file was diffed against the committed one — the only difference was the four jna artifacts, which were copied in (same "A key couldn't be downloaded" origin note as the existing jna 5.6/5.9 entries); the dry-run file was deleted. SHA-1 of the cached jars/poms was cross-checked against Maven Central's published `.sha1` files (Central publishes no `.sha256`).

## 5. Tests (real counts, this branch)
New/changed test classes (all in `:shared:desktopTest`, i.e. commonTest run on the JVM):
| Class | Tests | What it proves |
|---|---|---|
| `WorkSensorTest` (rewritten) | 6 | private hashing + repo drop, defaults, bucketing, idle, app normalisation, sensor → `signal.recorded` → `signals` with SENSOR caps and TTL |
| `DeskSettingsTest` | 9 | settings codec (defaults, partial, broken/invalid + budget cap), drift/sensor config, hotkey parser, `.git/HEAD` parsing, repo matching, command parsing, focus timer |
| `DriftRuleTest` | 10 | threshold, no block / no project / focus, budget 3, IST quiet hours (wrap), mutes, window bounds + cooldown, classifier, timeline merge, planned vs actual |
| `SignalProjectionPropertyTest` | 1 (1000 cases) | live == in-order replay == shuffled replay == rebuild; `local_nudges`/mutes survive rebuild |
| `WorkFlowE2ETest` | 3 | fake probe → runner → EventStore → signals → timeline + one budgeted nudge; budget cap + mute/unmute; idle, no window, quiet hours |
| `DeskReminderFlowTest` | 3 | desk capture → desk reminder → coroutine timer → ReminderFired; only desk affinity armed, missed once, cancel; recurring re-arm |
| `DeskCommandHandlerTest` | 1 | capture, `/plan`, `/focus`, `/done` (task + block done, focus stops), honest `/ask` (no event appended), bridge forwarding |
| `ReminderSafetyTest` | 4 | lead-audit fixes: ghost reminders, undo capture cancels its reminder, grace window, concurrent fire/rearm → exactly one ReminderFired (60 rounds) |
| `DesktopDbMigrationTest` (desktopTest) | 5 (1 new) | main's v2 → v6, v3 → v6, failed-migration rollback and v4 → v6 (action_queue), plus new v5 → v6; Slice 5a + Slice 6 tables work; rebuild keeps signals and local tables |
| `EventCodecTest` | +1 sample | `SignalRecordedPayload` round-trip |

Total new/rewritten tests in this slice: **40** test methods (+1 codec sample). Desk self-test: phases 7 (real JNA probe + hotkey register/release), 8 (desk reminder fire + sensor → signals → timeline on the file DB), 9 (fresh process: persisted, missed reminder reported exactly once across two starts). Self-test run on this laptop after both merges with main (fresh temp profile): phases 1–9 all exit 0 / PASS (phase 7: probe PASS, default hotkey 1409, fallback registered; phase 9: `missedFirst=1 missedSecond=0`). Main's `--phase brain` is dispatched from `DeskSelfTest` but was not re-run here (it boots the real 5 GB model; owned by Slice 8a+8c).

Full gate: `.\gradlew.bat check --no-daemon --rerun-tasks` **BUILD SUCCESSFUL** (incl. dependency verification, `verifyWiring`, strict lint): `:shared:desktopTest` 304 tests, 0 failures (after merging main at 05c9bc6); see the commit for the final `check` run.

## 6. Known gaps / risks (honest)
- **G1 — nudges need a project or focus.** The rule requires the block's task to have a `project_id` (set in the Slice 5a TaskEditor) or an active focus session. Tasks captured without a project never nudge unless focus is on. Deliberate (§17: "plan says Project P").
- **G2 — no TTL sweeper.** Expired signals stay in the table; all reads filter `ttl_until > now`. A physical sweep must be an event-safe design (read model rebuild re-creates them) — left for Night Mind / Guardian.
- **G3 — Windows only.** `JnaForegroundWindowProbe` returns `null` on non-Windows hosts; the hotkey also uses Win32. macOS (`NSWorkspace` + AX) not built.
- **G4 — no work-project classification.** §17's "classify bucket → project (Reflex head 'project')" is not built; the timeline shows app/repo, and planned vs actual compares the block with the dominant app/repo, not a learned project.
- **G5 — `/ask`** — no automated test drives `/ask` against the real model from the command bar; the bridge is unit-tested and the brain path is main's `--phase brain`.
- **G6 — SQLITE_BUSY risk.** Device-local nudge writes happen outside the EventStore transaction on the same DB; they are wrapped in `runCatching` and retried on the next tick. Not observed in tests.
- **G7 — browser tab titles are recorded in plaintext** for non-private apps (that is what §17 specifies). They are untrusted (`SENSOR:` caps) and TTL-limited (14 days), but they are stored. Add browsers to `privateApps` to hash them (that also disables browser drift detection, since hashed titles cannot match).
- **G8 — focus timer is in-memory.** Starting focus records the existing Slice 5a "block started" event (`runtime.startBlock`); the countdown/pause state itself is not persisted (no such event exists; not invented here), so restarting Desk loses it.
- **G9 — Desk fires reminders only while Desk runs.** Missed ones are reported once on the next start.

## 7. OWNER-PENDING manual verification (Windows laptop)
Run from the repo: `.\gradlew.bat :desk:run --no-daemon --args="--profile $env:TEMP\vf-manual"` (a fresh profile; never the real one while testing).
- **M1 tray + close-to-tray:** a "VF" icon appears in the notification area; hover shows "VaultFlow" + current block. Close the main window (X) → the process keeps running and the icon stays; tray menu → **Open** brings it back; **Quit** exits the process (check Task Manager: no `java` left from this run).
- **M2 notifications + mute:** capture `test reminder in 2 mins` → after ~2 min a Windows toast "Reminder" appears. For a nudge: Plan tab → Re-plan → Desk command bar `/focus` → open a browser tab with "YouTube" in the title for 10+ minutes → a toast "Back to: …" appears; tray menu shows **Stop suggesting youtube**; click it → Work tab lists `youtube` under muted; no further YouTube nudges.
- **M3 Work tab:** after 15+ min of use, Work tab lists spans (app/repo/minutes), private apps (add e.g. `"privateApps":["notepad"]` to `desk-settings.json`, press **Reload settings**) show `#xxxxxxxx` instead of titles, and planned-vs-actual cards show for today's blocks.
- **M4 hotkey + command bar:** first set `"hotkey":"Ctrl+Alt+Shift+F11"` (or another free combo) in `desk-settings.json` — on this laptop Ctrl+Alt+Space is taken by another app (Win32 1409) — then press it from any app → small bar appears on top; type `buy milk` + Enter → closes, item visible in Inbox; reopen, `/plan` → "Re-planned today"; `/done` during a block marks it (and its task) done; `/ask hi` shows the honest "Brain not connected" message; **Esc** closes. Change `"hotkey":"Ctrl+Shift+K"` + Reload settings → new combo works, old one doesn't. If another app owns the combo, a "Hotkey unavailable" toast appears.
- **M5 focus overlay:** tray → **Start focus** during a block → small top-right window with title + countdown; Pause freezes it, Resume continues, Stop closes it; it does not steal keyboard focus.

## 8. Self-review (`docs/REVIEW_CHECKLIST.md`)
| Check | Result |
|---|---|
| Every state change is an event; read models written only by Projector | PASS — signals only via `signal.recorded`; only device-local `local_nudges`/`local_nudge_mutes` and the settings file are written directly |
| Undoable/Irreversible; exhaustive `when` | PASS — `SignalRecordedPayload` is Irreversible; no `else` added |
| Projector pure, HLC-based, shuffled-replay safe; ≥1000-case property test | PASS — `SignalProjectionPropertyTest` 1000 cases incl. duplicate ids, rebuild keeps `local_*` |
| Provenance: untrusted text never in planner context | PASS — `SENSOR:desk.work` caps on every signal; signals are not read by the planner context builder |
| commonMain: no java.*/android.*/JVM-only, no opt-in APIs | PASS — `Math.floorMod` replaced by `Long.mod`; JNA only in `desk` |
| UTC ms stored; IST only for day/quiet-hours | PASS |
| No network listener / outbound connection on Desk | PASS — this slice adds no sockets; JNA calls are local Win32 only (the brain's 127.0.0.1 client comes from Slice 8a+8c) |
| No analytics / telemetry; no INTERNET in androidCore | PASS — untouched |
| Dependency pinned + verification metadata | PASS — jna 5.19.1, see §4 |
| Integrated (`verifyWiring`) | PASS — `WorkSensor` removed from allowlist; all new engines referenced from `desk` |
| Real window titles never logged or committed | PASS — self-test prints lengths + sha8 only; tests use synthetic titles |
| Device-only behaviour not claimed PASS | PASS — tray/hotkey/overlay/notifications are OWNER-PENDING |
