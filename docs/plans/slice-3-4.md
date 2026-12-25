# Slice 3+4 Plan — Capture → item → Now screen + Reminders

Date: 2026-12-25
Spec refs: `docs/ARCHITECTURE.md` §2, §4, §7, §18, §19, §21; `docs/HANDOFF.md` §6
Status: Low-risk combined slice — proceeding autonomously; stops after host work for phone test session.

## 1. Scope & Architecture

### A. Stable per-install `node` id (carry-over c)
- `NodeId` helper in `commonMain`: validates `[a-zA-Z0-9_]+`, generates deterministic-format random id `n_<hex12>` via `CryptoRand` (already in deps).
- Platform persistence (device-local, NOT in `events`):
  - Android: `SharedPreferences("vaultflow_device_local")` key `"node_id"`.
  - Desk: `<appDataDir>\node_id.txt`.
- Passed into `EventStore(db, nodeId, clockNowMs, ioDispatcher = Dispatchers.IO)` so `seq` continues across restarts.

### B. Async DB open & Capture Queue (`VaultFlowRuntime`, carry-over f, h)
- `VaultFlowRuntime` opens DB **once** off the main thread on `ioDispatcher` (`Dispatchers.IO` on Android and Desk).
- Capture **never** waits on DB open or any AI.
- Each capture assigns `itemId` and `captureId` **immediately at capture time** (before enqueue).
- If DB is `Opening`, capture is stored in `pendingCaptures` in memory and immediately visible in `uiState` (with zero duplication once flushed).
- Undo of a still-queued capture removes it from `pendingCaptures` (or cancels it before flush) so it is never persisted or disappears immediately.
- Once DB becomes `Ready`, queued captures flush FIFO through `CaptureHandler` → `EventStore.append()`.

### C. `DateParser` (`shared/.../capture/DateParser.kt`, carry-over e)
- Pure, deterministic, `Asia/Kolkata` (`TimeZone.of("Asia/Kolkata")`), injectable `nowMs` and `DateParserConfig`:
  - `ambiguousHourPmRange: IntRange = 1..7` (`"5 baje"` no am/pm → 1–7 PM, 8–11 AM, 12 noon)
  - `sameWeekdayNextWeek: Boolean = true` (same-weekday → +7 days)
  - `nextWeekdayIsComing: Boolean = true` (`"next <weekday>"` → next coming occurrence; if `false`, +7 days past coming)
  - `dateOnlyHour: Int = 23`, `dateOnlyMinute: Int = 59` (date without time → 23:59 IST, `hasExplicitTime = false`)
- Rules:
  - Past bare time (no explicit date, e.g. `"5pm"` when it is 19:00 IST) → tomorrow.
  - `"raat 12"` / `"midnight"` → 00:00 **next day**.
  - Ambiguous expressions (e.g. `"sometime"`, `"soon"`, `"maybe tomorrow"`, `"kal ya parso"`, bare `"5"` without baje/am/pm) → `null` (no `dueAt`).
  - Relative: `today`, `aaj`, `tonight`, `tomorrow`, `tmrw`, `tmr`, `kal`, `day after tomorrow`, `parso`/`parson`, `in <N> min/hr/day/week`, `in an hour`, `in half an hour`.
  - Weekdays: `(this|next|coming)? <weekday>` (full & short).
  - Explicit dates: `dd/mm`, `dd/mm/yyyy`, `dd-mm`, `dd-mm-yyyy`, `<d> <month>`, `<month> <d>`.
  - Times: `at 6pm`, `6:30 pm`, `18:00`, `09:30`, `5 baje`, `5:30 baje`, `subah 8 baje`, `dopahar 12/2 baje`, `shaam 5 baje`, `raat 9/12 baje`, `morning`/`afternoon`/`evening`/`night`/`noon`/`midnight`.
- Uses `shared/src/commonTest/resources/date_phrases.txt` (non-personal phrases only; **never** reads `golden.md`). Reports exact coverage.

### D. `CaptureHandler` (`shared/.../capture/CaptureHandler.kt`)
- Rule-based classifier (`task` default, `note`, `reminder` hint if `dueAt != null`).
- Appends atomically in one `EventStore.append()` call:
  1. `Command.RecordCapture(captureId, raw, source, caps)` (irreversible)
  2. `Command.CreateItem(itemId, snapshot, caps)` (undoable)
- `caps = listOf(CapSource.USER)` for app/widget/tile captures.
- Spoofed intent guard: `LaunchIntentFilter` only accepts `EXTRA_OPEN_CAPTURE == true`; any text extras (`EXTRA_TEXT`, `android.intent.extra.TEXT`, etc.) are ignored.

### E. Reminders Engine (`shared/.../engines/ReminderEngine.kt`, `Rrule.kt`, carry-over i)
- `Rrule`: deterministic IST recurrence calculator for `DAILY`, `WEEKDAYS`, `WEEKLY` (supports `FREQ=DAILY`, `FREQ=WEEKLY;BYDAY=MO,TU,WE,TH,FR`, `FREQ=WEEKLY`).
- `VaultFlow.sq`: add `selectArmableReminders` query excluding placeholder rows (`fire_at <= 0` or `field_hlc` missing `fireAt`), cancelled rows (`cancelled = 1`), past rows (optional param `nowMs`), and wrong `device_affinity`.
- `ReminderEngine`:
  - Pure `stableRequestCode(reminderId: String): Int` (deterministic FNV-1a 32-bit hash, non-negative).
  - `PlatformAlarmScheduler` interface: `canScheduleExactAlarms()`, `scheduleExactAlarmClock()`, `scheduleExactWhileIdle()`, `scheduleInexactWhileIdle()`, `cancelAlarm()`.
  - Fallback when `canScheduleExactAlarms() == false`: calls `scheduleInexactWhileIdle()` and writes a `local_warnings` row (`kind = "exact_alarm_fallback"`).
  - `rearmAll(nowMs)`: reconciles `local_alarm_registry` against `selectArmableReminders(deviceAffinity, nowMs)`.
  - `checkInvariant(nowMs)`: returns `ReminderInvariantResult(expectedCount, armedCount, ok)`.
  - `onFired(reminderId, firedAtMs)`: appends `RecordReminderFired`; if `rrule != null`, computes next IST occurrence and appends `ScheduleReminder` + arms it.
  - Notification action helpers: `markDone(reminderId)`, `snooze10m(reminderId, nowMs)`, `reschedule(reminderId, newFireAtMs)`.

### F. Shared MVI UI (`shared/.../ui/`)
- `VaultFlowModels.kt`, `VaultFlowController.kt`, `VaultFlowApp.kt`:
  - Tabs: **Now** and **Inbox**.
  - Quick capture bar with instant submit → `SUBMIT_TO_ROW` latency measured & emitted (`VF_CAPTURE_LAT`).
  - **Undo** snackbar submitting `Command.Undo(createdEventId)` (or removing queued capture if DB not open yet).
  - Separate sections for synced `cards` and device-local `local_warnings`.
  - Provenance chip (`USER`, etc.) and `Asia/Kolkata` formatted `dueAt`.

### G. AndroidCore (`androidCore/`)
- Add `androidx.glance:glance-appwidget:1.2.0` (verified latest stable via Maven metadata; `1.3.0-alpha02` skipped).
- `VaultFlowApplication` (`src/main/`): loads persistent `node_id`, opens DB once off main thread on `Dispatchers.IO`, initializes `VaultFlowRuntime` + `ReminderEngine`.
- `DebugProbeApplication` (`src/debug/`): extends `VaultFlowApplication` so debug builds still run `VF_DB_PROBE` on a throwaway DB.
- `MainActivity` (< 150 lines): hosts `VaultFlowApp`, reads only `EXTRA_OPEN_CAPTURE` boolean (ignores all text extras), requests `POST_NOTIFICATIONS` on Android 13+, logs `VF_CAPTURE_LAT` (`TAP_TO_INPUT` and `SUBMIT_TO_ROW`).
- `CaptureWidget` + `CaptureWidgetReceiver` (Glance, < 150 lines): single-tap opens `MainActivity` with `EXTRA_OPEN_CAPTURE=true` + `EXTRA_TAP_START_NS`.
- `CaptureTileService` (`BIND_QUICK_SETTINGS_TILE`, < 150 lines): opens `MainActivity` with `EXTRA_OPEN_CAPTURE=true` + `EXTRA_TAP_START_NS`.
- `AndroidAlarmScheduler`, `ReminderReceiver`, `ReminderActionReceiver`, `SystemEventsReceiver` (`BOOT_COMPLETED`, `TIME_SET`, `TIMEZONE_CHANGED`, `MY_PACKAGE_REPLACED`).
- Manifest permissions added: `USE_EXACT_ALARM`, `POST_NOTIFICATIONS`, `RECEIVE_BOOT_COMPLETED`. Never `INTERNET`.
- Document every merged-manifest change brought by Glance/WorkManager in `MILESTONES.md` with 1-line justification each.
- Guard allowlist entries strictly scoped (file + symbol + 1-line justification); never loosen guard regexes.

### H. Desk (`desk/`)
- Persistent DB under OS user app-data dir (Windows: `%APPDATA%\VaultFlow\vaultflow.db`), persistent `node_id.txt`.
- Opened once off main thread with `Dispatchers.IO`.
- Renders the same `VaultFlowApp`.

## 2. New Dependencies (with maven-metadata `<release>` proof)
- `androidx.glance:glance-appwidget:1.2.0`
  - Proof: `https://dl.google.com/dl/android/maven2/androidx/glance/glance-appwidget/maven-metadata.xml` returned `<release>1.3.0-alpha02</release>` with latest stable `1.2.0`.
  - Transitives include `androidx.work:work-runtime-ktx:2.7.1`, `androidx.datastore:*:1.0.0`, `androidx.core:core-remoteviews:1.1.0` (all stable). Will record in `gradle/verification-metadata.xml` and run `verifyNoPrereleaseDeps`.

## 3. Tests Written First
- `DateParserTest.kt` (`commonTest`): ≥ 60 deterministic tests covering all rules above + `"5 baje"` ambiguity + IST conversion + year rollover.
- `DatePhrasesCoverageTest.kt` (`desktopTest`): reads `shared/src/commonTest/resources/date_phrases.txt` and reports exact coverage.
- `CaptureHandlerTest.kt` (`commonTest`): atomic `RecordCapture` + `CreateItem`, `USER` caps, undo → `ItemDeleted`, spoofed intent filter ignores text extras.
- `VaultFlowRuntimeTest.kt` (`commonTest`): queued capture while DB opening (no block, immediate optimistic row, no duplicate on flush), undo of queued capture removes it, node id persistence + `seq` continuity.
- `ReminderEngineTest.kt` (`commonTest`): `selectArmableReminders` excludes placeholder/cancelled/wrong-affinity rows, `stableRequestCode` deterministic, `canScheduleExactAlarms()==false` fallback writes `local_warnings`, RRULE daily/weekdays/weekly in IST, invariant check.
- `DeskPersistenceTest.kt` (`desktopTest`): Desk app-data DB + `node_id` survives restart with continuing `seq`.

## 4. Risks
- Glance pulls in `androidx.work:work-runtime-ktx:2.7.1` which merges `SystemJobService`, `ConstraintProxy`, etc. into the merged manifest — we will inspect the merged manifest directly and verify `verifyNoInternet` and `verifyNoOutboundIntents` pass cleanly (only scoped allowlist entries if truly required).
- `verifyNoOutboundIntents` flags `startActivity(` — Glance `actionStartActivity` avoids raw calls; tile/activity calls will be strictly allowlisted if flagged.
- Pre-commit hook & PGP verification for new Glance artifacts — if any key is unreachable, record SHA-256 fallback and report ignored-PGP-key count delta.
