# Slice 5a+5b Plan — Planning inputs + Day planner

Date: 2026-12-25
Spec refs: `docs/ARCHITECTURE.md` §2.2, §8
Defaults (owner-approved): day `06:30–22:30` IST, `deep_work_max = 240 min`, energy high `09–12` (5), dip `14–16` (2), medium `16–19` (3).

## Files
- `shared/src/commonMain/kotlin/com/vaultflow/shared/engines/DayProfile.kt` — default profile + hourly energy curve (editable config).
- `shared/src/commonMain/kotlin/com/vaultflow/shared/engines/DayPlanner.kt` — deterministic free slots, scoring, hard constraints, greedy + seeded local search (≤ 200 iters), `"Not today"` reasons, invariants.
- `shared/src/commonTest/kotlin/com/vaultflow/shared/DayPlannerTest.kt` — 12 golden-day tests + overlap/deadline/determinism invariants.
- `shared/src/commonMain/kotlin/com/vaultflow/shared/ui/PlanTab.kt` — minimal shared Compose Plan view (timeline, lock toggle, `"Not today"` list, energy check-in).

## Risks
- Keeping `VaultFlow.sq` backward-compatible with existing Slice 2–4 DBs without breaking migration tests — planning inputs and `plan_blocks` use pure additive `CREATE TABLE IF NOT EXISTS` or existing `plan_blocks`.
