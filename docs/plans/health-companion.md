# Health profile + companion (overnight round, 2026-12-26)

Owner ask: "take bmi, medical condition etc whatever needed … this app ecosystem should be like a companion to me".
This round adds a private health profile, a vitals log with gentle out-of-range cards, condition-aware reminders,
daily check-ins and a weekly "how you're doing" summary. Everything is deterministic; nothing diagnoses or doses.
Every screen carries "Not medical advice — confirm with your doctor."

## Design in one paragraph
Two new event-sourced, synced, rebuildable read models (`health_profile`: one row per field, LWW by HLC;
`health_records`: vitals / conditions / allergies / visits / check-ins with `field_hlc` + tombstones) written only by
`HealthProjector` from four **Undoable** events (`health.profile.updated`, `health.record.added` ⇄
`health.record.removed`, `health.record.updated`). Reminders reuse the existing engine: a routine is one recurring
`reminder.scheduled` on a `note` item with sensitivity `health` (deterministic ids, so phone and laptop converge).
Health data reaches the Planner **only** through `HealthPlannerContext`, which returns nothing unless the owner
flips "Let Ask use my health info" (default off); `PlanInterpreter.plannerContext` now also drops every item whose
sensitivity is not `normal`. Journal lines are `intimate` health records: never in the Planner context (even with
consent), never items, never an input to memory consolidation, so never promoted to facts.

## Scope table

| Bullet | Files | Tests | Status |
|---|---|---|---|
| Profile: height, weight log, BMI (WHO + Asian cut-offs, default Asian), waist, age/sex, activity | `health/HealthProfile.kt`, `health/HealthMath.kt`, `health/HealthService.kt` (`setProfile`, `view`) | `bmiMathAndCategoriesWhoVersusAsian`, `profileUpdateIsUndoableAndBmiUsesLatestWeight` | DONE |
| Conditions (presets + free text), allergies, blood group, emergency contact (name + relation; phone only if typed) | `HealthProfile.kt` (`ConditionPresets`, `HealthFields`), `HealthService.addCondition/addAllergy/removeRecord`, `HealthScreen.kt` | consent test adds condition + allergy; E2E undo | DONE |
| Doctor visits + follow-up reminder | `HealthService.addVisit` (task + one-shot reminder 09:00 IST on the follow-up day) | — (path shares the engine code tested below) | PARTIAL: no dedicated test |
| Derived targets as suggestions (steps, water, protein g/kg, sleep) with formula + disclaimer; kidney/heart → "ask your doctor" | `HealthMath.suggestTargets`, `HealthService.acceptTarget` | `targetSuggestionsShowFormulaAndNeverDoseWithKidneyCaution` | DONE |
| Vitals log: BP (sys/dia/pulse), sugar fasting/post/random, weight, SpO2, temp (°F→°C), pulse, mood/energy 1–5 | `health/Vitals.kt`, `HealthService.logReading/quickLog` | E2E test, replay test | DONE |
| Trends (Canvas sparkline, 30 days) | `HealthScreen.kt` (`VitalsCard`, `Sparkline`) | UI selftest renders | DONE (render only) |
| Out-of-range flags as gentle cards; user-set ranges override; condition-aware sugar targets | `Vitals.kt` (`VitalRanges`), `HealthService.view().cards` (last 72 h) | `outOfRangeFlagsAreGentleConditionAwareAndUserOverridable`, `quickLogE2eEventStoreToReadModelToCard…` | DONE |
| Condition-aware reminders (diabetes → fasting sugar 07:00, hypertension → BP evening, weekly weigh-in, check-ins) via the existing reminder engine | `health/HealthRoutines.kt`, `HealthService.setRoutine` | `conditionRoutineArmsAndDisarmsThroughReminderEngine` (real `ReminderEngine`, fake OS alarm) | DONE (Desk/phone device fire: DEVICE-PENDING) |
| Deterministic quick-log parser incl. Tenglish/Hinglish ("bp 130/85 vachindi") — NEW file | `health/HealthQuickLog.kt`; capture-bar hook `VaultFlowIntentHandler(healthQuickLog = …)` | `quickLogParsesEnglishTenglishAndHinglish`, `quickLogLeavesOrdinaryCapturesAloneAndRejectsTypos` | DONE |
| Daily check-in card (morning sleep/energy, evening mood + 1-line journal) | `companion/Companion.kt` (`CheckinCards`), `HealthService.checkIn`, `HealthScreen.CheckinCard` | `checkinsAndWeeklySummaryAreGentleAndJournalFree` | DONE |
| Weekly summary across health, mood, sleep (check-in + Health Connect), vitals adherence | `companion/Companion.kt` (`WeeklyCompanion`), `HealthService.weekly` | same | DONE |
| Companion LLM may phrase text only from USER numbers | `CompanionPhraser` (gets USER-source facts only) | facts carry `FactSource` | PARTIAL: interface only, no model wired (brain package owned by the brain agent) |
| Health/conditions never reach Planner context without explicit consent (§12) | `health/HealthPlannerContext.kt`; 2-line change in `brain/PlanInterpreter.kt` | `healthNeverReachesPlannerContextWithoutConsentAndJournalNever`, `untrustedHealthRowIsDroppedEvenWithConsent` | DONE |
| Journal = USER provenance, sensitivity `intimate`, kept in the vault, never promoted to facts | `HealthService.checkIn` | consent test (no facts, no items contain journal text) | DONE |
| UI (shared; Desk sidebar + phone More → "My health"): profile, BMI gauge, trends, condition chips, emergency card, check-in sheet | `health/HealthScreen.kt`, `HealthController.kt`; wired in `desk/DeskApp.kt`, `androidCore/MainActivity.kt` | `ui` selftest shot `my-health` at Desk 1280×800 (light+dark) and phone 412×915 | DONE (phone device: DEVICE-PENDING) |
| Projector replay of the new events | `HealthProjector.kt` | `liveEqualsReplayEqualsShuffledReplayEqualsRebuild` (60 seeds incl. undo) | DONE |
| Migration | `19.sqm.pending (rename to 19.sqm once 13–18 land)` (inert until renamed) | — | OWNER-PENDING → lead renumbers at merge |

## Interfaces for the coach / dashboard (other agents)
- `HealthReadPort.view(nowMs): HealthView` — implemented by `HealthService`. Deterministic numbers for display:
  `profile`, `latestWeightKg`, `bmi` (`BmiResult`: value, category, standard, band edges), `suggestions`,
  `conditions` / `allergies` / `visits` (`HealthRecordView`), `vitals` (`VitalSeries`: points + latest + flag),
  `cards` (`HealthCard`: gentle out-of-range notes), `routines` (`RoutineView`), `morningToday` / `eveningToday`,
  `checkinDue`, `weekly` (`WeeklySummary`: headline, lines, `CompanionFact`s with `FactSource`).
- `HealthService.weekly(nowMs)` for a weekly card alone.
- **LLM context:** a coach that prompts a model must use `HealthPlannerContext.rows(db)` (empty unless consent),
  and a phraser must only receive `CompanionFact`s with `FactSource.USER`. Never put `HealthRecordView.note`
  (journal) into any prompt.
- Writes: only through `HealthService` methods (all append Undoable events and return `HealthOutcome.eventIds`
  for undo). `HealthController` is the UI state holder (`HealthUiState`, `HealthAction`).
- Shared files touched outside `health/` + `companion/` (merge-sensitive, all additive):
  `events/HealthEventPayload.kt` and `store/HealthCommands.kt` (sealed hierarchies force these packages),
  `store/Projector.kt` (+1 constructor param, +1 branch, +clear), `store/EventStore.kt` (+1 dispatch, +2 undo-guard
  branches), `brain/PlanInterpreter.kt` (sensitivity filter + consented health rows), `ui/VaultFlowIntentHandler.kt`
  (optional `healthQuickLog` hook), `desk/DeskApp.kt`, `desk/UiSelfTest.kt`, `androidCore/MainActivity.kt`.

## Honest gaps
- **Migration pending:** an existing Desk profile (schema v13) has no health tables until `19.sqm.pending (rename to 19.sqm once 13–18 land)`
  is renumbered to the next free `.sqm` (+ `EXPECTED_SCHEMA_VERSION` bump in `DesktopDbMigrationTest`). Until then
  opening "My health" on a real profile fails (fresh/test DBs are fine).
- ~~Notification **Done** on a recurring routine cancels the series~~ — stale: on `main` Done already goes through the
  life lane's recurring path (`ReminderEngine.markOccurrence`: one occurrence only). Verified by the final audit
  (`FinalAuditIntegrationTest.healthRoutineDoneAcknowledgesOneOccurrenceAndKeepsTheSeries`: fire → Done, Snooze → Done,
  early Done, Reschedule → Done; the series stays armed). Follow-up still open: Done on `health:rem:*` could also mean "logged today".
- Health reminder notes appear in Inbox (kind `note`, not ranked in Now, not planned).
- Check-in energy is not yet fed into the Plan energy curve (`logEnergy`); morning check-in is separate.
- No LLM phrasing wired; no medication tracking here (owned by the life/* agent); no Health Connect write-back.
- Sensitive re-auth for the screen is not wired (app lock / re-auth are opt-in and OFF by default anyway).
- "Kept local" for the journal means: inside the encrypted vault and synced only between the owner's paired devices
  like every event; it is never exported to a model, the Planner, facts or Morning Pack.
- Two sidebar entries contain "Health": Guardian's system "Health" and this "My health". Suggest renaming
  Guardian's to "System health" at merge.
