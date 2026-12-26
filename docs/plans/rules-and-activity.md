# Owner rules + Activity log (owner decision 2026-12-26)

The owner can add his own rules in plain words, and sees a readable log of what happened.

## 1. Owner rules

**Builder (shared Compose, phone More → Rules, Desk More → Rules).**
WHEN `time of day` (+ Every day / Weekdays / Weekend) **or** a signal with a threshold:

| Signal id | Fact key | Test | Source |
|---|---|---|---|
| `task_overdue` | `tasks.overdue_count` | ≥ N | open tasks with `due_at < now` |
| `habit_missed` | `habits.missed_yesterday` | ≥ N | active habits scheduled yesterday, not ticked |
| `focus_long` | `focus.minutes` | ≥ N min | latest started plan block today |
| `sleep_short` | `sleep.last_night_h` | < N h | Health daily aggregate |
| `low_energy` | `energy.last` | ≤ N | energy check-in in the last 3 h |
| `laptop_drift` | `distraction_min` | ≥ N min | Desk `work.drift` signal (laptop only) |
| `screen_time` | `screen.today_min` | ≥ N min | usage daily total |

AND an optional time window (Any time / Morning / Daytime / Evening) and weekdays.
THEN `remind` (notification, budgeted) · `task` (create_item through the gates + quiet card) · `habit` (create_habit, always
Ask → approval queue + quiet card) · `nudge` (quiet card only, no notification, no budget). At most once per
30 min / 1 h / 3 h / day / week. Runs on phone or laptop (`runsOn`), so a synced rule fires on one device only.

**Storage.** `rule.created{spec}` ⇄ `rule.deleted{spec}`, `rule.updated{before, after}`, `rule.enabled.set{before, after}`;
all USER, Undoable, entity `rule`. No table: `UserRuleFold` folds the events (like `SkillFold`), so no migration and
`rebuildProjections()` has nothing to wipe. Undo guard: field `spec` (spec without `enabled`) and `enabled`.

**Engine.** `UserRuleCompiler` turns a spec into the existing `Rule` (`AtTime`, new `OnTick`, or `OnSignal(work.drift)`;
conditions `AllOf(Cmp, weekday AnyOf, minute window)`). `RulesEngine.activeRules()` = shipped + enabled owner rules for
this device; same cooldown (`local_rule_state`), mute, budget, quiet hours and gates; actor `rule:<id>`. Quiet nudges write
a card in `local_rule_nudges`; tool-only firings write a closed record there so "fired N× this week" counts every firing.
`dryRun` / `dryRunSpec` evaluate against current data and write nothing (blockers: off, other device, muted, cooldown,
quiet hours, budget full, not matching).

**Templates.** Evening walk, Overdue sweep, Focus break (laptop), Short sleep, Low energy walk, Screen time cap, Missed
habit, Weekly review, Back to plan (laptop).

## 2. Activity log

`ActivityService.view(lang, filter, query, days)` reads the last 7 days of events (hides signals, captures, money, agent
traces), the device-local rule firings, Guardian incidents and night runs, and `ActivityFormatter` turns each into one
sentence (EN/TE/HI) with an actor (You / Saathi / Rule · <title> / Your phone / laptop / System), category and Undo ids.
Titles appear only for USER-provenance rows (items, habits, goals, reminders → item); everything else uses neutral
words. Bursts collapse: same kind within 15 min ("Re-planned 3 blocks"), other-device bursts ("12 changes came from
your phone"). Filters: All · Tasks · Plan · Rules · Sync · System. Search over text/detail/who. Undo = `Command.Undo`
for each id (newest first; refused/conflict rows stay). System health: open problems, last sync (> 24 h = attention),
last night run.

## 3. Wiring and tests

- Phone: `MainActivity` → `rulesDestination` / `activityDestination`; More rows `NAV_RULES`, `NAV_ACTIVITY`; engine =
  `PhoneComposition.rules` (ticks from `GuardianWorker` every 15 min).
- Desk: `DeskApp` replaces the old Rules panel with the shared screen on `desk-rules`; Activity in the More hub; engine =
  `DeskController.rulesEngine` (sensor loop ticks).
- Tests: `RulesAndActivityTest` (UI intent → events → engine on synthetic facts/signals → gated task/approval → Activity
  rows → Undo; device affinity; validation; undo conflict; formatter provenance, grouping, days, TE), `EventCodecTest`
  samples, `DeskNavTest`. UI selftest shots: Desk `rules`, `rules-builder`, `activity`, `activity-1024` (light + dark);
  phone `rules`, `rules-builder`, `activity` (light + dark), `activity-320-font13`, `lang-te-rules`.

## PARTIAL / DEVICE-PENDING

- Phone rules fire on GuardianWorker ticks (15 min) — the exact minute of a time rule can slip up to 15 min. DEVICE-PENDING.
- Undo of a `reminder.*` row from the log appends the inverse event; OS alarms re-arm on the next re-arm trigger.
