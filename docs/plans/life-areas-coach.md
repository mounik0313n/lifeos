# Life areas + deterministic Coach (+ recurring-reminder audit fix)

Date: 2026-12-25 (overnight) · Owner decision recorded in ARCHITECTURE §10 · Spec: §2, §6, §7, §8, §10, §12, §17
Desk is the composition root; the phone gets the shared engine (ReminderEngine Done/Skip) as a thin hook only.

## What it does
- **Medications:** name, dose, IST times, day schedule (`daily` / `weekdays` / `mon,wed`), start/end day, doses on hand,
  "with food". One recurring Flow D reminder per time of day (`med:<medId>:<HHmm>`, channel `medication`). Notification
  **Done = `dose.taken`**, **Skip = `dose.skipped`** for that slot; the series keeps running (a snooze copy is cancelled).
  Adherence % per 7 days (a slot counts as missed only after a 2 h grace). Low-refill card at ≤ 3 days of doses.
  Missed-dose card next morning (06:30 IST). Card text never gives dosing advice ("ask your doctor or pharmacist").
- **Fitness:** workouts as Undoable `life.log.added` (area fitness, minutes; `life.log.removed` = undo) + Health Connect `health.daily`
  steps/sleep (connectors' signals) against a weekly fitness goal (`goals.area = fitness`).
- **Skills:** skill = goal (`area = skills`, target min/week) + "Practice <skill>" habit; minutes as `skill.<slug>`
  check-ins; logging minutes ticks today's practice habit (streak = existing habit streak).
- **Work:** WorkSensor `work.activity` → focus minutes per project (repo, else app), context switches/day, plan
  adherence = focused minutes inside planned task blocks / planned minutes.
- **Digital wellbeing:** screen time by category (`AppCategories`: phone packages from `usage.apps`, Desk processes +
  browser titles from `work.activity`); user-set daily limits per category (`wellbeing.limit.set`, Undoable).
- **Coach (no LLM):** (a) real-time nudges as §10 rules on bus-only `coach.*` signals — social/video ≥ 30 min inside the
  current deep-work block, over a user limit, planned workout habit block in ≤ 15 min — so the global 3/day budget,
  quiet hours (22:30–06:30), cooldowns and "stop suggesting this" (Rules panel) all apply; (b) evening review card
  (≥ 21:30): plan vs actual per area + one deterministic suggestion; (c) weekly review (Sunday ≥ 20:00): trends vs last
  week, habit streaks, what slipped. Cards are `coach.card.issued` events with deterministic ids (idempotent).
- **Capture:** `LifeCapture` (new file, DateParser untouched) understands "took my BP tablet", "gym 45 min",
  "studied Kotlin 30 min", "gym ki vellanu 45 min", "Kotlin chadivanu 30 min", "yoga chesanu 1.5 hours". Questions,
  "remind me…", "buy…", "call…" stay ordinary captures.
- **Life screen (Desk):** one row per area (today + 7-day sparkline), doses to mark (Taken / Skipped), coach cards,
  medications (adherence, doses left, Stop), add-medication form, per-category limits, quick log.

## Audit fix: recurring reminders (coordinator request)
- `Rrule.advance()` supports `FREQ=DAILY|WEEKLY|MONTHLY|YEARLY`, `INTERVAL`, `BYDAY` (weekly; daily filter), `COUNT`
  (decremented in the stored rule, missed occurrences consume it), `UNTIL` (date / IST local / `Z`). MONTHLY/YEARLY skip
  months/years without the anchor day (31st, 29 Feb). Malformed → null (one-shot), never throws. All IST.
- `ReminderEngine.markDone` no longer cancels a recurring series: it acknowledges one occurrence (an early Done ≤ 60 min
  before the fire skips that occurrence by advancing the series). One-shot Done is unchanged (cancel + complete task).
  New `markSkipped` (medications). Android receiver: `ACTION_SKIP` constant + branch (button not added yet).

## Scope table

| Bullet | Files | Tests | Status |
|---|---|---|---|
| Owner decision line | `docs/ARCHITECTURE.md` §10 | — | DONE |
| Medication events: added/updated/stopped (Undoable, per-field LWW, tombstone), dose taken/skipped (Irreversible) | `events/LifeEventPayload.kt`, `store/LifeCommands.kt`, `store/LifeProjector.kt`, `Projector.kt`, `EventStore.kt`, `Life.sq`, `13.sqm` | `LifeProjectionPropertyTest` (1000 random logs with undos: live == in-order == shuffled == rebuild; inverse∘inverse), `EventCodecTest` (+9 samples), `DesktopDbMigrationTest` (schema 14) | DONE |
| Med reminders via existing Flow D; Done = taken, Snooze 10 m, Skip; adherence %/week | `life/MedSchedule.kt`, `life/LifeService.kt` (`reconcileReminders`), `engines/ReminderEngine.kt` | `LifeFlowE2ETest.medicationScheduleArmsRemindersDoneLogsDoseAndAdherence` | DONE |
| Low-refill + missed-dose morning cards; no dosing advice | `life/CoachEngine.kt` (`morningCards`) | `LifeFlowE2ETest.missedDoseAndLowRefillGiveMorningCardsOnce` | DONE |
| Health sensitivity; planner sees only USER names + adherence | `medications.sensitivity = 'health'`; coach cards carry `SENSOR:coach` caps (never planner context) | `missedDose…` asserts caps | PARTIAL: rows are health-marked and nothing life-related enters the planner context today; a USER-only "names + adherence" planner summary is NOT wired (brain agent owns the context builder) |
| Fitness: workouts as check-ins + Health Connect steps/sleep vs weekly goal | `LifeService.logWorkout/setFitnessTarget`, `CoachEngine.day/fitnessWeek` | `eveningReviewNumbersAreCorrect` | DONE (shared); Health Connect producer = connectors agent |
| Skills: goal + practice habit + minutes, streak, weekly minutes | `LifeService.addSkill/logSkill`, `CoachEngine.weeklyCard` (streaks) | `eveningReviewNumbersAreCorrect` | DONE (no dedicated streak test beyond existing HabitSchedule tests) |
| Work: focus min per project, context switches, plan adherence | `CoachEngine.day` | `LifeFlowE2ETest` (indirect), Desk `--phase life` rows | PARTIAL: math exercised, no golden test with synthetic `work.activity` buckets |
| Digital wellbeing: categories, user daily limits | `AppCategories` (`LifeCapture.kt`), `wellbeing.limit.set`, `LifeService.setLimit` | `socialDuringDeepWorkNudges…` | DONE (phone `usage.apps` producer = connectors agent) |
| Coach (a) real-time nudges through rules engine, budget, quiet hours, stop suggesting | `CoachRules`, `CoachEngine.realtimeSignals/tick`, Desk `DefaultRules + CoachRules.ALL` | `socialDuringDeepWorkNudgesWithinBudgetAndQuietHours` (nudge, cooldown, limit, quiet, budget) | DONE |
| Coach (b) evening review, (c) weekly review | `CoachEngine.eveningCard/weeklyCard/summaryLines/suggestion` | `eveningReviewNumbersAreCorrect` | evening DONE; weekly PARTIAL (built, no dedicated test) |
| Life dashboard (Desk + phone) | `life/LifeDashboard.kt`, `ui/LifeTab.kt`, `ui/LifeScreenHost.kt` (shared host + `lifeDestination`), `DeskApp.kt` (sidebar), `MainActivity.kt` ("More" → Life) | `LifeFlowE2ETest` (model numbers) | DONE (compiled; not screenshot-verified; phone DEVICE-PENDING) |
| Deterministic capture parser, English + Tenglish; main capture box | `life/LifeCapture.kt`, `LifeHub.tryLog` (`LifeCaptureRoute`), `VaultFlowIntentHandler` (`lifeRoute`), snackbar Undo | `captureParserEnglishAndTenglish`, `mainCaptureBoxLogsLifeEntriesAndUndoRevertsThem` | DONE: only a log that was recorded is intercepted; no match / nothing due / anything else = Flow A unchanged |
| Recurring reminders audit fix (INTERVAL/COUNT/UNTIL/MONTHLY/YEARLY, Done keeps series) | `engines/Rrule.kt`, `engines/ReminderEngine.kt` | `RrulePropertyTest` (golden + 2000 random rules), `PlanAuditFixesTest` (Done keeps series), `ReminderEngineTest` | DONE |
| Desk self-test | `desk/LifeSelfTest.kt`, `DeskSelfTest.kt` `--phase life` (id **111**: 108–110 are taken by sync/sync-peer/ui) | `DESK_SELFTEST_LIFE=PASS` | DONE (PASS: phone-affinity engine: armed=2, done=taken, logs=3, evening=ok, morning=missed_card adherence=50) |
| Phone harness | `scripts/phone-test.ps1` meds section | — | DEVICE-PENDING |
| Phone wiring | `PhoneComposition.kt` (LifeHub, `CoachRules` in the phone RulesEngine, coach tick in the 15-min `periodic`), `MainActivity.kt`, `ReminderReceivers.kt` (`ACTION_SKIP`) | compile only | DEVICE-PENDING (no Skip button in the notification yet) |

## Merge notes
- Migration **13.sqm** (schema v14; the connectors work added no migration). `DesktopDbMigrationTest.EXPECTED_SCHEMA_VERSION = 14`.
- Hub files touched: `Projector.kt` (1 ctor param, 1 `when` branch, clear, undo lookup), `EventStore.kt` (ctor arg,
  1 dispatch line, limit undo check), `ReminderEngine.kt` (Done/Skip + `Rrule.advance`), `DeskController.kt`,
  `DeskApp.kt` (1 line), `DeskReminders.kt` (medication title), `DeskSelfTest.kt` (3 lines).

## Gaps (honest)
- Life logs are Undoable (`life.log.added` ⇄ `life.log.removed`, snapshot immutable, `deleted` LWW). A skill log that ticked the
  "Practice <skill>" habit is undone together with that tick (`LifeService.undoAll`). Doses stay Irreversible (latest statement wins), so a
  dose logged from the capture box shows no Undo.
- Medication reminders always have affinity `phone` (`MedSchedule.REMINDER_AFFINITY`, §7): a Desk-added medication syncs and the phone arms it on
  `ReminderEngine.reconcile()` after remote events (audit fix #5), at start, or via the Guardian re-arm. Desk never rings for meds.
- Coach runs on Desk (5-min throttle in the sensor loop) and on the phone (15-min `periodic`). Card ids are deterministic, so both
  devices converge on one card. Nudges use each device's own local budget, so a synced usage signal could nudge on both.
- Weekly card and work-area numbers have no golden tests; Life screen not visually checked.
- The planner does not see any life data (safe default). A USER-only summary (names + adherence) is a follow-up for the brain owner.

## Wave 2: Dashboard, food, ideal-week templates (2026-12-26)

| Bullet | Files | Tests | Status |
|---|---|---|---|
| Dashboard (Desk sidebar + phone More): time by area, sleep/steps/resting HR, screen vs limits, meds adherence, focus by project, skills + streaks, food, ideal week; each card opens its area | `ui/DashboardScreen.kt`, `life/LifeDashboard.kt` (`insights`), `ui/VaultFlowApp.kt` (`LocalVfNavigate`), `DeskApp.kt`, `MainActivity.kt` | LifeWave2Test, Desk `--phase ui` (`dashboard` at 1280x800 and 412x915) | DONE (phone DEVICE-PENDING) |
| Other lanes' cards (BMI / vitals, MoneySummary, work-life score) | `DashboardFeed` / `DashboardTile` contract, no-op default | compile | PARTIAL: contract only, lanes not on main yet |
| Food: offline table (~160 Indian + global foods, estimates), English/Telugu/Hindi parser, Undoable `food.logged`/`food.removed`, water, kcal/protein/water targets | `life/NutritionTable.kt`, `life/FoodCapture.kt`, `LifeService.logFood/setTarget`, `LifeHub.tryLog`, `LifeTab` Food section | LifeWave2Test (parser table, capture box + Undo, targets), property test, codec | DONE |
| Coach uses food: "little protein by 2 PM" nudge (rules engine, budget, cooldown), evening/weekly lines | `CoachEngine`, `CoachRules.LOW_PROTEIN` | LifeWave2Test | DONE |
| Ideal-week slot templates: one-line parser, Undoable `slot.template.added`/`removed`, overlap check | `engines/SlotTemplates.kt`, `LifeService.addSlotTemplate`, `LifeTab` Ideal week section | LifeWave2Test | DONE |
| DayPlanner soft reservations: matching tasks/habits placed inside (bonus), others kept out unless capacity forces; swaps never move work into a foreign slot; Night Mind preview uses them too | `engines/DayPlanner.kt`, `DayPlanService`, `PlanPreviewBuilder` | golden day + capacity test, DayPlanService E2E | DONE |
| Coach: actual vs template (kept/missed per slot, from creation time on) | `CoachEngine.slotsFor` | LifeWave2Test | DONE |
| Migration `15.sqm` (schema 16, after Takeout 14.sqm): `food_logs`, `slot_templates` | `Life.sq`, `15.sqm` | DesktopDbMigrationTest | DONE |

Honest gaps: food values are rough per-serving estimates (no portion sizes or brands); targets reuse `wellbeing.limit.set` under `target.*` (no new event type); "other" time = non-social screen time, not offline activities; deep-work kept = 50% focused minutes from Desk WorkSensor only (phone-only days show missed); no LLM explanation of template moves.

Wave 2 results (rebased on main @ cf6cab2, thermal mode): 67 targeted desktop tests in 10 classes (LifeWave2, LifeFlowE2E, LifeProjectionProperty, EventCodec, DesktopDbMigration v16, DayPlanner, PlanAuditFixes, VaultFlowIntentHandler, TakeoutImport, ProjectorReplayProperty) 0 failed; desk + androidCore compile, verifyAuditGuards, verifyWiring PASS; Desk `--phase life` PASS (food=380kcal slot=1); Desk `--phase ui --only dashboard` PASS (Desk light/dark + phone dark). Full `check` not run (thermal).

## Test results (2026-12-26, rebased on main @ d0081ea; thermal mode: one Gradle command at a time, --max-workers=2)
- `:shared:desktopTest --tests`: 73 tests in 15 classes, 0 failed. Classes: Life*, Rrule, ReminderEngine, PlanAuditFixes,
  AuditReminderApprovalFixes, DeskReminderFlow, ApprovalFlowE2E, EventCodec, DesktopDbMigration, VaultFlowIntentHandler,
  VaultFlowE2E, SyncSimulation, SyncAuditFixes, ProjectorReplayProperty.
- `:desk:compileKotlin`, `:androidCore:compileDebugKotlin`, `verifyAuditGuards`, `verifyWiring`: PASS.
- Desk `--selftest --phase life`: `DESK_SELFTEST_LIFE=PASS`.
- NOT run: the full `check`, Android unit tests, the phone harness (DEVICE-PENDING).
