# Slice 5a: goals, projects, habits, task editing, block Start/Done/Skip triggers

Date: 2026-12-25 · Spec: ARCHITECTURE §2.2, §2.3, §6, §8, §18 · BUILD_PLAN "Slice 5a+5b" · Branch `worktree-agent-a575cd3df52cbe07c`

This finishes the 5a planning inputs and the two re-plan triggers that 5b left PARTIAL (overrun > 50 %, skipped twice).
It also fixes three defects the lead's audit found in the 5b code (§6).

## 1. Plan

| # | Bullet | Approach |
|---|---|---|
| 1 | Goals / projects / habits, event-sourced and editable | New `Goals.sq` (`goalsQueries`) with `goals`, `projects`, `habits`, `habit_checkins`, `plan_block_progress`, one migration `3.sqm` (schema v3 → v4). Payloads in `GoalEventPayload.kt`. A new `internal GoalsProjector` applies per-field LWW (`field_hlc`) with `deleted` tombstones. Create/update/archive are all Undoable, and updates carry per-field before/after. |
| 2 | Goals screen | Shared Compose `GoalsTab` with list/add/edit/archive for goals, projects under goals (plus "projects without a goal"), and habits with a "done today" checkbox and a streak. |
| 3 | Task ↔ project link | `items.project_id` through an undoable `item.updated` (task editor "Project" picker). |
| 4 | Task essentials | `TaskItemCard` on Now/Inbox has Done/Reopen (undoable `item.updated status`) and an inline editor: priority 1–3, energy 1–5, estimate minutes, due date (`YYYY-MM-DD HH:mm`, or anything the deterministic `DateParser` understands, e.g. "kal 5 baje"), and project. Done tasks leave the plan on the next re-plan, even if their block is locked. A task marked done that still had a future block today triggers re-plan `task_done`. |
| 5 | Planner uses the inputs | `goalLinked` means the task's project is active and non-deleted **and** its goal is active and non-deleted. Habits get `habit` blocks on schedule days (movable/lockable like tasks; id `plan:<day>:habit:<habitId>`). An overdue task gets urgency 1.0, is placed first in the earliest feasible slot, is still bound by energy and the deep-work cap, has reason `overdue`, and the UI marks it OVERDUE. It no longer goes to "Not today". |
| 6 | Block Start / Done / Skip + triggers | `BlockActionService`. Done more than 50 % over the planned duration (actual = finish − (startedAt ?: block start); exactly +50 % does not count) → re-plan `overrun`. A second skip of the same block → re-plan `skipped_twice`, and the task or habit goes to Not today with reason `skipped_twice`. |

### Habit schedule format (documented in `HabitSchedule.kt`)
- `daily`: every day.
- `weekdays`: Monday to Friday.
- A comma list of `mon,tue,wed,thu,fri,sat,sun` (any case and order, spaces allowed). It is normalised to week order, e.g. `FRI,mon` → `mon,fri`.

The day of the week comes from the IST calendar day. Anything else is rejected with "Schedule must be daily, weekdays, or days like mon,wed,fri."
The streak counts consecutive *scheduled* days that were done, going back from today. Today not done yet doesn't break it, and unscheduled days are skipped.

### Decision: block Start / Done / Skip are **Undoable** (`plan.block.progress`)
A mis-tap must be revertible, like lock and move. Irreversible stays reserved for facts about the world (capture received, reminder fired, energy check-in, acks).
Done on a task block also appends `item.updated status → done`. Done on a habit block appends `habit.checkin.set`. Skip on a locked block also appends `plan.block.updated locked → false`.
All events of one action go in one `append` transaction. The snackbar's Undo reverts all of them, newest first (`PlanUndoPrompt.alsoUndo`).

### Skip semantics
- **First skip:** the block is marked `skipped` and unlocked, with no re-plan. The next re-plan may re-place it, and its status resets to `planned` (skip count kept). A skipped block that isn't re-placed is superseded.
- **Second skip:** automatic re-plan `skipped_twice`, and the item is in "Not today: skipped twice" for the rest of that day.

### Re-planning moves only unlocked future blocks
These are immovable: `done` and `started` blocks (history), locked blocks, and blocks that have already begun.
These may move: `skipped` blocks, and on an `overrun` re-plan, unlocked never-started blocks that aren't over yet (the overrun ran into them).
These leave the plan even if locked: future blocks whose task is done or whose habit is checked in or archived.

## 2. Scope table (final)

| Bullet | Files | Tests | Status |
|---|---|---|---|
| goals/projects/habits tables + migration | `Goals.sq`, `3.sqm` | `DesktopDbMigrationTest` (v2→v4 and v3→v4, populated DB, new tables accept events) | DONE |
| Undoable create/update/archive, per-field before/after, LWW `field_hlc`, tombstones | `GoalEventPayload.kt`, `GoalCommands.kt`, `GoalsProjector.kt`, `Projector.kt`, `EventStore.kt` | `GoalsProjectionPropertyTest` (1000 random logs, 2 nodes, undos: live == replay == shuffled == rebuild; 1000× inverse(inverse) for all 11 payloads), `EventCodecTest` (sample per payload) | DONE |
| Goals screen (goals, projects under goals, habits + done today + streak) | `GoalsTab.kt`, `GoalsModels.kt`, `GoalsIntents.kt`, `VaultFlowApp.kt`, `VaultFlowRuntime.kt`, `GoalsService.kt` | `GoalsFlowE2ETest` (intents → handler → runtime → store → projector → uiState), `HabitScheduleTest` | DONE (UI compiled on Desk and Android; **no UI/screenshot test**, and the Compose layout was not hand-checked on a device: DEVICE-PENDING for the phone visual check) |
| Task ↔ project link via undoable item.updated | `GoalsService.editTask`, `TaskEditor.kt` | `GoalsFlowE2ETest.goalProjectTaskHabitFlowThroughIntents` | DONE |
| Mark done / reopen (undoable) | `GoalsService.setTaskDone`, `TaskEditor.kt`, runtime | `GoalsFlowE2ETest` (done → leaves plan, `task_done` re-plan, undo reopens) | DONE |
| Edit priority / energy / estimate / due / project | `GoalsService.editTask`, runtime `editTask`, `TaskEditor.kt` | `GoalsFlowE2ETest.editorValidationNaturalDueAndUndo` | DONE |
| Goal-linked = active project with active goal | `Goals.sq selectGoalLinkedProjectIds`, `DayPlanService` | `GoalsFlowE2ETest` (score boost, removed when goal archived) | DONE |
| Habit blocks on schedule days, movable/lockable | `DayPlanner.kt`, `DayPlanService.kt`, `HabitSchedule.kt` | `DayPlannerTest.golden19–21`, `GoalsFlowE2ETest`, `BlockActionsE2ETest.habitBlockDoneChecksTheHabitIn` | DONE |
| Overdue tasks scheduled first, marked overdue | `DayPlanner.kt`, `DayPlanService.view`, `PlanTab.kt` | `DayPlannerTest.golden16–18`, `GoalsFlowE2ETest.overdueTaskIsScheduledFirstAndFlaggedOverdue` | DONE |
| Block Start / Done / Skip events | `BlockActionService.kt`, `PlanTab.kt` | `BlockActionsE2ETest` (4 tests) | DONE |
| Re-plan on skipped twice | `BlockActionService.skip`, `DayPlanService` | `BlockActionsE2ETest.skippedTwiceReplansAndMovesTaskToNotToday` | DONE |
| Re-plan on > 50 % overrun | `BlockActionService.done`, `DayPlanService` | `BlockActionsE2ETest.overrunMoreThanHalfReplansAndDisplacedBlockMoves`, `finishingWithinFiftyPercentDoesNotReplan` | DONE |
| Re-plan moves only unlocked future blocks | `DayPlanService.planTodayLocked` | existing `PlanFlowE2ETest`, `BlockActionsE2ETest`, `PlanAuditFixesTest` | DONE |
| Desk self-test | `desk/.../GoalsSelfTest.kt`, `Main.kt` (2 lines in the phase switch) | phases 5 (goal → project → linked task + habit → plan has both blocks) and 6 (fresh process: all survived reopen) | DONE (see §4 for the run) |
| Phone harness | — | — | DEVICE-PENDING (no phone harness steps added for Goals; the shared UI is the same code path) |

## 3. Test counts (from `shared/build/test-results/desktopTest/*.xml` and `testAndroidHostTest`)
`.\gradlew.bat check --no-daemon` is **green** (2026-12-25). It includes the iOS test compile, which caught a JVM-only `Runnable` import.

| Suite | Classes | Tests | Failures |
|---|---|---|---|
| `shared:desktopTest` | 38 | 204 | 0 |
| `shared:testAndroidHostTest` | 30 | 192 | 0 |

New or extended classes, each running on both desktop and Android host unless noted:
- `GoalsProjectionPropertyTest`: 2 tests (1000 random logs, plus 1000× inverse∘inverse over 11 payloads).
- `GoalsFlowE2ETest`: 3.
- `BlockActionsE2ETest`: 4.
- `HabitScheduleTest`: 3.
- `PlanAuditFixesTest`: 4.
- `DayPlannerTest`: 15 → 21 (golden16–21).
- `DesktopDbMigrationTest` (desktop only): 1 → 2 (v3 → v4).
- `EventCodecTest` (desktop only): +11 payload samples.

**Negative check:** I temporarily removed the mutex from `setLocked` and `PlanAuditFixesTest.lockRacingReplan…` failed ("A concurrent re-plan moved a block that was just locked"). I then restored the mutex.

## 4. Desk self-test
I ran all six phases as separate processes against a fresh temp `--profile` (never the real `%APPDATA%` profile), with `.\gradlew.bat :desk:run --args="--selftest --profile <tmp> --phase N"`, on 2026-12-25:

```
DESK_SELFTEST_PHASE1=PASS
DESK_SELFTEST_PHASE2=PASS items=1 events=2
DESK_SELFTEST_PLAN_PHASE3=PASS ... locked=true
DESK_SELFTEST_PLAN_PHASE4=PASS ... locked=1        (now finds the block via its item: plan events carry ids only)
DESK_SELFTEST_GOALS_PHASE5=PASS steps=[goal, project, link, habit] taskBlock=plan:2026-12-25:<task> habitBlock=plan:2026-12-25:habit:<habit>
DESK_SELFTEST_GOALS_PHASE6=PASS goal=<id> project=<id> habit=<id> blocks=4
```
`scripts/test-all.ps1` now also runs phases 5 and 6.

## 5. Hub files touched and why
- `store/Projector.kt`: a constructor parameter `goalsQueries`, an exhaustive `when` branch that routes the 11 new payloads to `GoalsProjector` (no `else`), `goals.clear()` in `clearSyncedReadModels`, and two read helpers for undo-conflict checks.
- `store/EventStore.kt`: builds `Projector(queries, database.goalsQueries)`. A single `is GoalsCommand ->` dispatch line. Undo-conflict detection also understands `FieldUpdatePayload` and `HabitCheckinSetPayload`.
- `store/VaultFlowRuntime.kt`: one delimited block `// ---- Slice 5a goals/habits ----`. Outside it, `refreshStateAwait` maps the new item / block fields, hides done items from Now, and fills `uiState.goals`. These mapping lines can't live elsewhere.
- `ui/VaultFlowModels.kt`: the `GOALS` tab, new optional fields on `ItemUiModel` and `PlanBlockUiModel`, `PlanUndoPrompt.alsoUndo`, and `VaultFlowUiState.goals` (all with defaults).
- `ui/VaultFlowApp.kt`: the Goals tab button and content, and `TaskItemCard` replaces the private `ItemCard` (deleted to avoid an unused-code warning).
- `ui/VaultFlowIntentHandler.kt`: `is GoalsIntent -> handleGoalsIntent(...)`. `UndoPlanChange` now undoes multi-event actions.
- `store/Command.kt`: **not touched**. `GoalsCommand` is a sealed sub-interface in `GoalCommands.kt`.
- Other touched files: `DayPlanner.kt`, `DayPlanService.kt`, `PlanTab.kt`, `PlanMessages.kt`, `PlanEventPayload.kt` (audit fix), `engines/ReminderEngine.kt` (audit fix), `desk/Main.kt` (phase switch, plus phase 4 now finds the block via its item).

## 6. Audit fixes (requested by the lead during this slice)
1. **Provenance breach in `plan.proposed`.** Chosen fix: **plan events carry ids only**. New events write `title = ""` (the field stays, defaulting to `""`, so old events still decode), and the view joins `items` / `habits` by id.
   The event's `caps` is also the union of the caps of every task or habit it places or lists, so a plan built from a NOTE-provenance task is labelled `NOTE:<id>`, not `USER`.
   - *Why not a `caps` column on `plan_blocks`:* with no copied text, there is no untrusted content in the read model to label. Ids, times and reasons are system-computed. It also fixes stale titles: a renamed task used to keep its old title in the plan until the next re-plan.
   - Test: `PlanAuditFixesTest.noteProvenanceTaskNeverYieldsUserLabelledPlanEventOrCopiesItsTitle` (hostile title absent from payload bytes, caps contain `NOTE:n-1`, USER-only plan stays USER).
2. **DayPlanService race.** Every read-check-append now runs under one mutex: `ensurePlanned` (check and plan atomically), `planToday`, `setLocked`, `moveBlock`, add/delete fixed event, `logEnergy`, `undo`, and through `underPlanLock` also `BlockActionService` start/done/skip and runtime task/habit done (with their `task_done` re-plan).
   The mutex isn't reentrant, so internal re-plans call the private `planTodayLocked`.
   - Tests: `PlanAuditFixesTest.lockRacingReplanKeepsTheLockedBlockWhereTheUserLockedIt` and `moveRacingReplanKeepsTheUsersMove`. They are deterministic: a gate dispatcher on the EventStore parks the edit inside its append while a re-plan is launched. Before the fix, the re-plan read the block as unlocked and moved it off the user's lock.
3. **Reminder "Done" only cancelled the reminder.** `ReminderEngine.markDone` (shared path only, no Android receiver changes) now also appends an undoable `item.updated status → done` for the linked task, in the same transaction.
   This applies only to a **one-shot** reminder on an open, non-deleted task. A recurring reminder's Done still cancels the series (existing behaviour) and does not complete the task.
   - Test: `PlanAuditFixesTest.reminderDoneCompletesTheLinkedTaskUndoably`.

## 7. Known gaps (honest)
- **Editing a task's due date does not reschedule its reminder.** The reminder keeps its old `fire_at`. This needs a reminder/item due-sync rule that isn't specified yet.
- **A past block that was never started still pins its task** (existing 5b rule: blocks that have begun are history). The task isn't re-placed later in the day unless the user presses Skip. This is a design gap, not a crash.
- A recurring reminder's notification "Done" cancels the whole series (pre-existing behaviour, unchanged here). It probably should complete only the current occurrence. Flagged for the reminders owner.
- Habit `target` is free text (e.g. "20 pages"). There is no numeric progress tracking, only done / not done per day.
- No Compose UI tests or screenshots. The Goals screen and the task editor are covered only through intents/state. The visual layout on a phone is DEVICE-PENDING.
- The LLM explanation per moved block (§8 step 7) is still deferred to 8c.
- No energy-curve learning: the planner still uses the profile's default curve plus the latest check-in.
