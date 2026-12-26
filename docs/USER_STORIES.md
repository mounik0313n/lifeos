# Saathi — User Stories

Each story lists what the user wants, why, and how we know it works (acceptance criteria → the tests or
device checks that prove it). Status as of 2026-12-26 (`main` @ ce7df20).

| # | Story | Acceptance criteria | Proof | Status |
|---|---|---|---|---|
| 1 | **Capture.** As a busy person, I capture a thought in one tap so I never lose it. | Widget, quick-settings tile, share sheet, voice and Desk command bar all create an item in < 300 ms, offline; capture never waits for the language model. | `CaptureHandlerTest`, `VaultFlowRuntimeTest`, phone harness | Done |
| 2 | **Understand dates.** As an Indian user, I type "kal 5 baje", "next Fri" or "parso subah" and the right time is set. | Deterministic IST date parser; past times roll forward; notes never get dates. | `DateParserQaTest` | Done |
| 3 | **Reminders that never miss.** I get reminders on time even after reboot, time or timezone change. | Exact alarms with inexact fallback + warning; re-armed on boot/unlock/time/TZ/update; direct-boot re-arm before first unlock. | `ReminderEngineTest`, `DirectBootReconcilerTest`, device tests | Done |
| 4 | **Plan my day.** I get a realistic plan that respects energy, deadlines and fixed events, and tells me what it left out and why. | Deterministic solver; "Not today" list with reasons; re-plans on meeting added, overrun, low energy, skipped twice, item deleted/done. | `DayPlannerTest`, `PlanFlowE2ETest`, `BlockActionsE2ETest` | Done |
| 5 | **Ask in plain words.** I ask "move my gym to evening" and it happens safely. | Planner sees only my own data; plan ≤ 12 steps; creates auto-commit (undoable); edits/deletes need approval; injected text can never send anything. | `BrainE2ETest`, `SafetySuiteTest` (105 + 117 cases) | Done (Desk); phone asks relay to Desk |
| 6 | **Undo anything.** I can see everything Saathi did and undo it. | Every event is Undoable or Irreversible (compiler-enforced); Activity screen in plain sentences, grouped by day, Undo per row. | `UndoConflictPropertyTest`, `RulesAndActivityTest` | Done |
| 7 | **Sleep.** I see how long I slept last night without wearing anything. | Estimated from phone screen-off periods (notification glows ignored, short checks merged); Health Connect wins; bed → wake + wake-ups; "Fix times" is undoable. | `SleepEstimatorTest`, `SleepFlowE2ETest`; real phone: 6h 38m / 8h 04m, high confidence | Done |
| 8 | **Work vs plan.** On my laptop I see whether my time matched today's plan — learned from me, not fixed site lists. | 5-min buckets matched to tasks via my labels, finished blocks and title/project overlap; "in sync %" ring; one-tap "Was this for X?"; drift nudges within the daily budget. | `WorkAlignmentTest`, `SkillsWorkRealE2ETest` | Done |
| 9 | **Skills grow from real work.** My skill map fills from the apps, projects and tasks I already use. | Suggestions from tasks, goals, app names (Android Studio, terminal, git…) and project folders; Add/Hide; practice minutes feed goals. | `SkillsWorkRealE2ETest`, skills suites | Done (phone empty-state polish pending) |
| 10 | **Overnight review.** Every morning I see how yesterday went and accept a draft for today. | Day review (completion rate, focus, habits, sleep, laptop sync, carry-overs) runs 23:30–05:00 automatically on phone and in Night Mind on Desk; tomorrow's draft is Accept / Not now. | `DayReviewE2ETest`, `DayReviewEngineTest` | Done (first real night pending) |
| 11 | **My own rules.** I write "when X happens, do Y" in plain words. | WHEN time / overdue / habit missed / focus / short sleep / low energy / laptop drift / screen time → remind / task / habit suggestion / quiet nudge; Test = dry run; time rules fire on time (OnePlus may delay ≤ ~8 min). | `RulesAndActivityTest`, `RulesEngineTest` | Done |
| 12 | **Goals and habits.** I see real progress on my goals, not a checkbox. | Goal progress measured from sleep, focus, practice, workouts, steps, water, tasks, linked habits; 7-day value + week-over-week. | `GoalProgressEngineTest`, `GoalsFlowE2ETest` | Done |
| 13 | **Patterns.** I learn what actually helps me (e.g. sleep vs focus). | ≥ 14 days data, two-group tests with effect size, ≤ 3 plain sentences; accept creates a habit. | `PatternsEngineTest` | Done (needs 14 days of data) |
| 14 | **Phone ↔ laptop.** My phone and laptop show the same data, at home or away. | Pair once with a 6-digit code; Noise-encrypted sync over LAN or Tailscale; both directions; idempotent and convergent. | `SasPairingTest`, `SyncSimulationTest`; real two-way test passed | Done |
| 15 | **Private by design.** My data never leaves my devices. | Phone app has no INTERNET permission (build fails if added); no telemetry SDKs; encrypted database; planner never sees notification/OCR text. | `verifyNoInternet`, `verifyNoTelemetry`, `InterpreterLaunderingSafetyTest` | Done |
| 16 | **My languages.** I can use the app in English, Telugu or Hindi. | Every UI string in EN/TE/HI native script. | `StringsCompletenessTest` | Done |
| 17 | **Clean data.** Test or sample data never pollutes my real vault. | Optional starter pack is tagged and removable in one tap; "Remove test data" tombstones in one undoable saga. | `TestDataDetectorTest`, `TestDataHarnessSyncTest` | Done |
| 18 | **Self-healing.** If something breaks, the app tells me what it tried and how to fix it. | Guardian heartbeats, invariants, probes, heal ladder, incidents, safe mode after 2 failed starts. | `GuardianEngineTest`, `GuardianChaosTest` | Done (Desk); phone worker basic |

## Known gaps (honest)

- Phone Skills screen can show practised minutes while no skill is added yet (empty-state polish pending).
- Settings → Sync status and Activity can disagree on the last sync time.
- A briefing card can still show text from a removed test item.
- On-phone language model (LiteRT-LM) is approved but not built; phone questions are answered by the laptop.
- Hardening phases H1–H4 (key wrapping, release signing, reproducible builds) are not started; builds are debug.
