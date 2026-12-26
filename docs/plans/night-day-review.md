# Night: review the day, draft tomorrow (2026-12-26)

Owner request: "overnight it should analyse the day whole data completion rate and plan next day". The owner had pre-approved
this and was away, so the decisions below were made without asking. They are recorded in ARCHITECTURE §11.

## What it does
1. **Day review** (`night/DayReview.kt`, `DayReviewEngine`). Pure and deterministic, with no LLM, clock or DB. It reads one IST day's
   facts and computes:
   - tasks planned (distinct task-block items) vs done, and done tasks that were not in the plan;
   - completion % (null when nothing was planned);
   - blocks done / skipped / moved;
   - what slipped, each with a reason: skipped / not started / started / overdue;
   - carry-overs, ordered by planner urgency;
   - habits hit;
   - focus minutes (time on task blocks that were done or started);
   - work minutes from the laptop;
   - sleep through `DayReviewSleepSource`. Default: Health Connect daily (`HealthDailyReader`); the sleep lane can plug in its own source;
   - alignment % through `DayReviewAlignmentSource`. Default: none; the work-alignment lane plugs in;
   - average energy check-in;
   - 7-day completion trend;
   - **learned capacity**: average tasks really finished on reviewed days, +1 after a ≥ 90 % day, clamped 1..10.
2. **Event.** `RecordDayReviewCommand` → Irreversible `day.reviewed` (numbers + ids only, no titles; actor SYSTEM, caps USER)
   → Projector → `day_reviews` (migration 19, per-day LWW by HLC, so Run again or two devices converge; rebuildable).
3. **Next-day draft** (`DayReviewService.draftNextDay`). This is the real `DayPlanService.computeProposal` (same solver, energy curve,
   habits and fixed events), with a task selector `DayReviewEngine.pick`:
   - carry-overs come first (most urgent first), then the planner score;
   - pinned tasks are always kept;
   - it stops at capacity. Tasks dropped for capacity go to Not today with reason `capacity`.

   It is stored as `plan.draft` `nightdraft:<day>` (deterministic id). Accept / Not now / Undo use the existing draft flow; acceptance
   locks the blocks. A draft the owner already accepted or rejected is never replaced. When the day opens and the plan is redone, an
   accepted night draft keeps its capacity cut (`acceptedNightDraftCapacityOut`), while new captures and pinned tasks still come in.
4. **Triggers.**
   - Desk Night Mind step **E0 "Review the day"**: soft deps A1, A2, A3, B. Step E drafts tomorrow; step J's pack starts with the review.
   - Phone **Goodnight** (no Night Mind there): review + draft right away.
   - **Catch-up**: at app start and in the watcher loop, after 04:00, if yesterday had activity but has no review.
5. **Morning briefing.** `PackEntryKind.YESTERDAY_REVIEW` comes first ("Yesterday: 62% done · 5 of 8 tasks · 2 carried over ·
   plan 6 today"). PLAN_PREVIEW shows the open night draft's blocks when no plan is committed yet.
6. **Night screen redesign** (`ui/NightTab.kt`, Desk + phone, Night shows on the phone now):
   - hero ring "Yesterday · 62 % done" with deterministic explanation lines ("You finished 5 of 8; planning 6 tomorrow, 2 carried over.");
   - 4 bento tiles: Tasks · Focus · Habits · Sleep;
   - the draft card with Accept / Not now (Undo once accepted);
   - 7-day completion bars;
   - What slipped, with reason and "carried over" chips;
   - the Overnight prep card: Goodnight / Run again plus a done/failed list of steps, folded on the phone;
   - the memory browser behind a disclosure.

   Backups and the recovery key moved to **Settings → Your data → Backups**. The key shows only behind Reveal, and the key file path
   is no longer shown.

## Decisions (owner away)
- Focus = minutes on task blocks, because no separate focus events exist yet.
- Capacity counts unplanned done tasks too: it measures what the owner really finishes.
- The review payload holds ids, never titles. The UI looks titles up in `items` and leaves out deleted or done ones.
- The phone shows the review and draft even without Night Mind. Only the overnight run's step list is Desk-only.
- English runtime messages became `S.REV_MSG_*` (EN / TE / HI).

## Tests
- `commonTest/night/DayReviewEngineTest`: synthetic days (completion, slipped reasons, urgency order, no-plan / empty days, trend gaps,
  capacity stretch and clamp, pick order / pins / determinism, explanation lines).
- `desktopTest/DayReviewE2ETest`: a real runtime goes through tasks → plan → done / skip / habit → Goodnight intent → `day.reviewed` →
  `day_reviews` → night draft (carry-overs first, done tasks not re-planned) → `uiState.night` → Accept intent → tomorrow's plan blocks;
  plus a catch-up test.
- `NightMindE2ETest`: 14 jobs, E0 DONE, a review row, the draft `nightdraft:2026-12-26`, and the review leading the morning pack.
- Desk UI selftest: `night` (desk dark / light), phone `night` dark / light and `night-320-font13`.
