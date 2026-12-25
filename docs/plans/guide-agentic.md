# GUIDE: "what should I do now?" + agentic routines (2026-12-26 overnight)

Owner ask: *"look over all my plan and schedule, help me what to do, I should not get confused, guide me, fully agentic …
digital wellbeing, work-life."* This round adds a deterministic, explainable **guide** that ranks what to do NOW across
the whole day, detects days that don't fit, runs morning / midday / shutdown / weekly routines that produce cards and
DRAFTS only, scores work-life balance, and answers "what should I do now?" in Ask in EN / TE / HI with no LLM.

Hard rules kept: AI never writes state (the guide is not AI; it is deterministic code); every write is an existing
command through `EventStore.append()`; agentic writes (routines, overload fix) go through `ToolCommandBuilder` +
`CapabilityPolicy` exactly like the rules engine, so MUTATE / DELETE land in `action_queue` and nothing changes until
the owner approves; untrusted titles never appear in guide text (`[from note]` / `[from notification]` /
`[from calendar]` / `[from scan]` markers via `GuideText.safeLabel`). No new tables, no migration, no new dependency.

## Scope table

| Bullet | Files | Tests | Status |
|---|---|---|---|
| 1. Next-best-action engine (plan blocks, due/overdue, meds, habits, time slots, meeting prep 10 min, energy/sleep, screen time, shutdown, no break in 90 min, weekend work, skills, approvals) → 1 primary + ≤ 2 alternatives with "why" + one-tap buttons | `guide/NextBestAction.kt`, `guide/GuideModels.kt`, `guide/GuideSnapshotReader.kt` | `GuideEngineTest` g01–g29 (29 golden cases) | DONE |
| One-tap Start / Done / Snooze / Move to tomorrow / Break / Taken / Work anyway / Close the day, via existing calls | `ui/GuideIntents.kt` (`startBlock`, `doneBlock`, `setTaskDone`, `setHabitDoneToday`, `reschedule` builder, `checkin.recorded` kind `break`) | `GuideE2ETest.now_guide_ask_and_provenance_end_to_end` (Done), `close_the_day_tomorrow_pin_and_undo` (Tomorrow + Undo) | DONE (Taken = meds port, no-op until the meds lane wires it) |
| 2. Now hero = guide output with why | `guide/GuideViews.kt` (`GuideSection`), `ui/NowTab.kt` (5-line swap) | Desk compile; UI render not screenshot-tested | DONE (UI owner note below) |
| "I'm stuck" → deterministic 3-step next-hour plan + "Break into 3 subtasks" (create_item ×3 through the gates, one saga, undoable) | `guide/GuideAskRouter.kt` (`StuckPlan`), `GuideService.splitTask` | `stuck_plan_three_steps_with_meeting_cut`, E2E split | DONE (offline split is generic "Outline / First part / Finish"; LLM refinement = owner types it in Ask) |
| 3. Overload & conflicts: over capacity, double-booked, deadlines that can't be met, > 3 top-priority (P3), med × meeting clash; one "Your day doesn't fit" card; fix = move N tasks to tomorrow as queued approvals ("Accept fix" = ApproveRun) | `guide/OverloadDetector.kt`, `GuideService.proposeFix`, `GuideViews.OverloadCard` | 6 pure overload tests, `overload_fix_is_a_draft_until_approved` | DONE |
| 4. Routines: morning (day start → 11:00) briefing + today's draft plan (+ overload fix queued); midday (13–16) progress + re-plan draft if behind; shutdown (end − 30 min) close-out + tomorrow's draft; weekly (Sunday 18:00+) review + Monday draft. Cards device-local, drafts via `propose_plan` gate, once per day, quiet hours, nudge budget (shared `local_nudges`), per-routine toggle | `guide/GuideRoutines.kt`, `GuideService.tick`, Desk `DeskController` sensor loop, phone `PhoneComposition.periodic` | `routines_windows_toggles_quiet_and_once_per_day`, `routines_make_cards_and_drafts_only_and_respect_budget` | DONE on Desk; phone DEVICE-PENDING. Routine text is code-built (no LLM phrasing yet) |
| Close the day (scope add): each leftover → Tomorrow / Pick day / Someday / Done / Drop; tomorrow's top 3 → pinned (planner `userPin`, now wired); tomorrow draft; wind-down line | `GuideService.moveToDay/someday/drop/pinTop`, `GuidePins`, `DayPlanService` (+3 lines), `GuideViews.CloseDayCard` | `close_the_day_tomorrow_pin_and_undo` (moved task is in tomorrow's draft, pin read by the planner path, Drop only queued) | DONE |
| 5. Work-life score (work vs prorated target, after-hours, longest stretch, sleep, steps, screen; missing data excluded) + gentle shutdown nudge + protect evening (default ON; "Work anyway" per evening) | `guide/WorkLife.kt`, `WorkLifeScoreSource` (dashboard interface), NBA shutdown rules | `work_life_score_parts_and_missing`, g16–g18 | DONE (targets are defaults; editing them is not built) |
| 6. Ask routing "what should I do now" / "nenu ippudu emi cheyyali" / "ab kya karu" (+ Telugu/Hindi script, "I'm stuck") → deterministic reply, no planner, nothing written | `guide/GuideAskRouter.kt`, `VaultFlowRuntime.runAgentRequest` (1 line) + `guideAnswer` | `ask_routing_*`, `ask_reply_*`, E2E Ask | DONE |
| 7. Tests + Desk selftest `guide` (id 113) + phone harness entry | `GuideEngineTest` (commonTest), `GuideE2ETest` (desktopTest), `desk/GuideSelfTest.kt`, `docs/PHONE_TESTS.md` | — | DONE / phone DEVICE-PENDING |

## Interfaces (for the other lanes; defaults are no-ops)
- `GuidePorts(meds: GuideMedsPort, skills: GuideSkillsPort, slots: GuideTimeSlotsPort)`: new optional last
  constructor parameter `guidePorts` of `VaultFlowRuntime`. Ports return raw rows **with caps**; the guide makes the
  labels provenance-safe. `GuideMedsPort.markTaken` is what the "Taken" button calls.
- `WorkLifeScoreSource.workLifeToday(nowMs): WorkLifeScoreView` — `runtime.workLifeSource()` (dashboard lane).
- `runtime.guideTick(sink)`, `runtime.guideRunRoutine(routine)`, `runtime.guideService()`.
- `GuideAskRouter.match(request)` (brain owner: this is the ONLY change on the Ask path — `runAgentRequest(request)`
  first line returns the guide answer on a match; outcome `"guide"`, no `agent_runs` row, no self-update shadow run).
  Only "now" questions match; anything mentioning tomorrow / kal / repu / a weekday still goes to the planner.

## Touches outside `guide/` (all small)
- `store/VaultFlowRuntime.kt`: ctor param, service creation, refresh publishes `uiState.guide`, Ask routing line, guide methods block.
- `store/DayPlanService.kt`: `userPinned = row.id in GuidePins.pinnedFor(...)` (pins were never set before).
- `ui/VaultFlowModels.kt` (`guide` field), `ui/VaultFlowIntentHandler.kt` (1 dispatch line), `ui/GuideIntents.kt` (new; must be in `ui` because `VaultFlowIntent` is sealed there), `ui/NowTab.kt` (guide replaces the hero when it has a primary).
- `desk/DeskController.kt` (tick in the sensor loop), `desk/DeskSelfTest.kt` (phase), `androidCore/PhoneComposition.kt` (tick in `periodic`).

## Notes for the UI owner
- Now: `GuideSection` replaces `HeroCard` whenever the guide has a primary (always, once the DB is open: the CLEAR
  action is the empty state). The old hero item now shows in "Up next". Desk routine cards also appear in the Desk
  rules panel (same `local_rule_nudges` table, `rule_id` prefix `guide.`): filter them there if that is noisy.
- The "Health" sidebar item (system health) was not touched.

## Honest gaps
- Phone: nothing run on a device (DEVICE-PENDING); the phone has no work sensor, so "no break in 90 min" and
  after-hours minutes only work on Desk (phone work minutes = elapsed time of started/done task blocks).
- Routine wording is code-built; optional LLM phrasing is not wired. Targets (work 8 h, screen 3 h, break 90 min,
  sleep 7 h, steps 7 000) are defaults with no settings screen.
- Snooze and "Work anyway" are in-memory (lost on restart). Pins are synced `checkin.recorded` events (kind
  `pin:<itemId>`, latest wins).
- Morning trigger is the first tick after 06:30 (Desk sensor loop / phone 15-min worker), not literally "first unlock".
- Meds / skills / time slots show nothing until those lanes implement the ports.
