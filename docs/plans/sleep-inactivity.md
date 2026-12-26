# Sleep from phone inactivity (lane `sleep-inactivity`, 2026-12-26)

Owner request: "sleep also should be tracked when mobile is inactive (digital wellbeing)". Owner pre-approved,
not available: decisions below are recorded, not asked.

## What it does
- The phone works out last night from **when its screen was off**: bedtime, wake time, minutes asleep, wake-ups,
  confidence. No app names, no content, nothing leaves the device except the night itself over the normal sync.
- If a sleep app / watch writes a **Health Connect sleep session**, that session wins (start / end only).
- Shown as a **Sleep card** at the top of My health (phone + Desk): "7h 12m", "23:40 → 06:52", wake-ups,
  7 bars against the goal (dashed line), average, "Goal 7h · 4/7 nights", "Bedtime ±25 min", source line, and
  **Fix times** (bed / wake steppers, 10 min) or **Add last night** on Desk; "Not sleep" removes a wrong night.
- A **sleep goal** ("Sleep 7 hours", or the health profile's sleep target) gets measured progress in Goals:
  "5/7 nights ≥ 7h". Health dashboard, Life dashboard, coach day features and patterns use tracked nights when
  Health Connect has no total.
- No usage access: a calm card "Allow usage access to track sleep automatically" opens the system Usage-access
  screen through the existing `ConnectorPermissions` helper (already allow-listed; no new outbound intent).
  Coming back with access granted runs the first pass immediately.

## Design
| Piece | Where | Notes |
|---|---|---|
| Raw moments | `androidCore/AndroidSleepSensor.kt` (64 lines) | UsageEvents `SCREEN_INTERACTIVE` → ON, `SCREEN_NON_INTERACTIVE` / `DEVICE_SHUTDOWN` → OFF, `KEYGUARD_HIDDEN` → UNLOCK; package names never read. HC sessions via `HealthConnectConnector.sleepSessions` (start/end only). |
| Timeline + estimator | `shared/sleep/SleepEstimator.kt` | Pure, deterministic, no clock / LLM. |
| Store / read | `shared/sleep/SleepService.kt` | `SleepService` (writes events), `SleepReadModel` implements `SleepRepository` (read interface for the overnight day review: `lastNights(n, nowMs)`, `night(day)`), `SleepGoals`. |
| Runs | `SleepTracker` from `ConnectorHub.pull` whenever USAGE is pulled: app start + the existing hourly `ConnectorWorker` (so a morning run always lands) + `DebugSleepReceiver` (`SLEEP_ESTIMATE`, `SLEEP_DUMP`, synthetic `--es synthetic "720-700u,410-407,95-0u"`). |
| UI | `shared/sleep/SleepCard.kt`, wired in `HealthScreen` via `HealthAction.Sleep`; `HealthController(sleepPlatform = PhoneSleepPlatform)` on the phone, none on Desk. |

### Estimator rules
- Screen-off gaps between screen-on stretches, over the last 48 h (`LOOKBACK_MS`; 36 h was the brief, 48 h also
  covers yesterday's window when the app first opens late).
- Gaps are joined across **short wakes** (< 10 min screen-on). A short wake counts as a wake-up only if the phone
  was unlocked or the screen stayed on ≥ 1 min (a notification lighting the screen is not a wake-up).
- The night ending on IST day D = the joined block with the **most overlap with [D−1 20:00, D 12:00)**, at least
  3 h, ended (screen came on after it), bedtime inside the data (not censored), wake between 23:00 the evening
  before and 18:00 on D. Minutes asleep = block − short-wake minutes.
- Confidence 0.1–0.9: −0.05 per wake-up beyond 2, −0.15 under 4 h, −0.25 over 12 h, −0.2 bedtime 12:00–19:00,
  −0.15 wake 13:00–20:00. ≥ 0.75 high, ≥ 0.5 medium, else low (shown as "rough guess").
- Health Connect: sessions joined across ≤ 60 min gaps; the one with most window overlap ≥ 3 h wins (0.95);
  wake-ups/awake minutes still come from screen unlocks inside the session.
- Known limit: checking the phone for < 10 min after the real wake-up and then leaving it merges into the night;
  "Fix times" corrects it.

### Data (no schema change)
Reuses the synced, event-sourced `health_records` read model (no migration → no clash with other lanes):
`id = sleep:<YYYY-MM-DD>` (night's end date, deterministic → idempotent across runs and devices),
`kind = sleep`, `subkind = screen | health_connect | manual`, `at = wake (UTC ms)`, `v1 = minutes in bed`,
`v2 = minutes asleep`, `v3 = wake-ups`, `label = high | medium | low`, sensitivity `health`.
- Device estimate: `health.record.added`, actor `system`, caps `SENSOR:android.usage` (or `SENSOR:android.health`).
  Never USER, so never planner context (HealthPlannerContext reads conditions/allergies/targets/vitals only).
- HC upgrade of a screen night: `health.record.updated` (system, SENSOR caps).
- Owner Fix times: `health.record.updated` (USER) with per-field before/after → Undoable via the existing undo.
  A fixed night (`manual`) or a removed one (tombstone) is never touched by automatic runs.
- Times are UTC ms; IST only in the estimator windows and display.

## Tests
- `SleepEstimatorTest` (17): typical night, time check, notification light-up, long wake split, late night,
  afternoon wake (medium), nap, still asleep, < 3 h, censored bedtime, many wake-ups, HC wins / joins / ignored,
  two nights from one look-back, raw timeline, 300 random synthetic nights, IST helpers.
- `SleepFlowE2ETest` (5): sensor → tracker → EventStore → projector → read model → `HealthView.sleep`, dashboard
  minutes, idempotency, provenance, planner-context exclusion; goal measure; fix + undo + remove + manual add +
  validation; HC upgrade; rebuild + Desk replay converge.
- UI shots: Desk `my-health*`, phone `my-health` (dark + light), `my-health-sleep-allow`, `my-health-320-font13`.

## Status
| Bullet | Status |
|---|---|
| Android screen on/off + unlock moments, thin | DONE (compiles); DEVICE-PENDING on a real phone |
| Shared deterministic estimator, HC preferred | DONE |
| Event once per night, idempotent, owner fix undoable, synced | DONE |
| Runs: app start, hourly worker, debug hook | DONE; DEVICE-PENDING |
| UI card phone + Desk, 7-night bars, consistency, Fix times | DONE |
| Goal progress from tracked nights | DONE (Goals tab) |
| `SleepRepository.lastNights(n)` for the overnight review | DONE |
| Usage-access card → system screen | DONE (existing allow-listed call); DEVICE-PENDING |
