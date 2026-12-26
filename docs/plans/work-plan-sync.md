# Work-plan sync (lane work-plan-sync, 2026-12-26)

Owner ask: "in work it should check today's tasks and my behaviour of usage is in sync or not. Not rule based."

## What it does
- **Per 5-min bucket** (Desk WorkSensor `work.activity` signals): matched task / project + score, or *unrelated*, or *not work*.
- **Per day** (`DayAlignment`): aligned % of recorded time inside plan blocks, focus time (matched to any task),
  off-plan time + top off-plan apps, minutes per task vs planned minutes, plan lanes + activity lanes, labelable sessions.
- **Live status**: "In sync with X" / "Drifting: 14 min in brave during 'X'" / "On Y during 'X'" / "No block now".
- **Drift nudge**: the budgeted drift path (`DriftRule` → `work.drift` → rules engine, ≤ 3/day, quiet hours, cooldown,
  "Stop suggesting <app>") now asks the model instead of the fixed `youtube/reddit/x.com` lists. Any task block counts
  (no project needed). The legacy lists stay as the default when no classifier is wired (old tests, selftests).

## The model (deterministic, no LLM) — `shared/engines/WorkAlignment.kt`
- Features: `app:` (0.6), `repo:` (1.5), title words `tok:` (1.0; camelCase split, light stemming, stop words), private
  apps → `hash:` of the title hash only (1.5) and never words, `hour:` (0.3).
- Learning = counting feature → target associations; targets `i:<item>`, `p:<project>`, `none` (not work).
  - Owner labels: weight 4 (strong), newest per session wins, `clear` removes it.
  - Done-block evidence: every bucket overlapping a block later marked done (block Done or task done), weight 0.5 per
    5 min, last 14 days (the signals' hot-tier TTL). Buckets with a label are not double counted.
- Score(t | F) = Σ w_f·conf_f·P(t|f) / (Σ seen w_f + ¼ Σ unseen w_f), conf_f = n/(n+1).
- Task score = 1 − (1 − learned)(1 − 0.9·similarity); learned = max(item, 0.85·project); similarity = noisy-OR over
  shared task/project title words weighted by IDF among today's candidate tasks. ×1.15 for the task of the block the
  bucket lies in (tie-break). Match ≥ 0.30; "not work" ≥ 0.35 and above the best task.
- Candidates: today's planned task blocks, then other open tasks (projects first), ≤ 12.
- Learned weights are derived (rebuilt from read models, cached 5 min in memory), so `rebuildProjections()` gives the
  same result. No new table, no migration.

## Storage / events
- Labels: `signal.recorded` (Irreversible, already projected into `signals`), kind `work.label`, source
  `user.work_label`, actor USER, caps `[USER]`, TTL 1 year, data = `WorkLabelData` (app, repo, title or titleHash,
  session range, target, item/project). Synced to the phone like every signal. Correction = a newer label.
- Decision: reuse `signal.recorded` instead of a new event type + table: no migration (other lanes add migrations in
  parallel), replay/sync/hash-chain unchanged. Labels carry the window title the sensor already stored (never for
  private apps).

## Interfaces
- `WorkAlignmentService(db, eventStore, clock)`: `today(live)`, `forDay(day)`, `label(session, itemId?, notWork)`,
  `model()`, `labels()`; implements `DayAlignmentSource` (overnight review lane) and `DriftClassifier` (drift nudge).
- `DayAlignmentCalc.compute(...)`: pure day maths for tests / selftests.

## UI (shared `WorkSyncScreen`, Desk Work + phone More → Work)
- Bento: in-sync ring (aligned %), Focus, Off plan (+ top apps), Now status (+ Desk sensor state).
- "Plan and laptop": plan blocks (top lane; filled when mostly aligned, lime border when done) above laptop activity
  (bottom lane: lime on plan, grey other task, muted amber off plan), hour grid, now marker.
- "Where time went": per-task bars against planned minutes, then off plan.
- "Activity": sessions (app → matched task); tap → "This was for: [task chips] / Not work / Clear answer". Window
  titles hidden by default ("Show window titles"); private titles are never available (hash only → "private window").
- Phone: read-only summary of the synced laptop data; labels made on the phone sync back to Desk.
- Strings via `VfStrings` (`WK_*`, EN + TE + HI, machine-drafted).

## Tests
- `WorkAlignmentModelTest`: similarity, labels improve matches, not-work learning, project transfer from done blocks,
  label/clear, private features, day maths, learned drift key + budget/mute unchanged.
- `WorkAlignmentE2ETest`: probe → sensor → events → signals → model → DayAlignment + budgeted nudge on an app no fixed
  list knows; label intent → USER event → model → DayAlignment (100 % in sync); a new similar chat matches by learning;
  clear; rebuild gives the same day; done block teaches a repo to the task; `DayAlignmentSource.forDay`.
- UI shots: Desk `work`, `work-1024`, `work-1920` (light + dark), phone `work` (dark + light).

## Not done / later
- Phone has no live sensor (phone usage stays in Digital wellbeing); the phone Work view needs Desk sync.
- The Dashboard "Work" area row still uses its own focus numbers.
