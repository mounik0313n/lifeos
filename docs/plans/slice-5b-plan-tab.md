# Slice 5b (completion) — DayPlanner → real Plan tab

Date: 2026-12-25 · Status: **APPROVED (Q1–Q4 = recommended) and IMPLEMENTED — see MILESTONES Slice 5b (Plan tab)** · Spec: ARCHITECTURE §2.2, §6, §8, §18 · BUILD_PLAN "Slice 5b"

## 1. Where things stand (verified in code, not docs)
- `DayPlanner` (`shared/.../engines/DayPlanner.kt`) is a pure engine with 12 golden-day tests. **No app calls it**: it is on `wiring-allowlist.txt`.
- There is **no Plan tab**. `VaultFlowTab` has `NOW` and `INBOX` only. `PlanTab.kt`, listed in `slice-5a-5b.md`, was never written.
- `plan_blocks` table exists, with only `selectAllPlanBlocks`/`deleteAllPlanBlocks` queries. No event writes it, and it has no `field_hlc`/`deleted` columns, so it can't merge LWW.
- **The 5a planner inputs don't exist.** There are no tables, events or commands for goals, projects, habits, check-ins or fixed events.
- Captured items have `estimate_min = NULL`. `DayPlanner` drops tasks with `estimateMin <= 0`, so **wired as-is it would plan nothing**.
- `Projector.apply` ends in `else -> Unit`, so a new payload type with no handler is silently not projected. That would hide bugs in this slice.
- Intent handling is copy-pasted in `androidCore/MainActivity.kt` and `desk/Main.kt`. Adding Plan intents to both doubles the drift risk.

## 2. Scope (recommended), with what's deferred and why
| # | Bullet | In this slice? |
|---|---|---|
| 1 | Plan tab: today's timeline (IST), blocks with title/time/kind, "Not today" list with reason | YES |
| 2 | Lock / unlock a block (→ event, undoable) | YES |
| 3 | Drag a block on the timeline, snapping to 15 min (→ event, undoable). Plus "−15 / +15" buttons as an accessible fallback | YES |
| 4 | Event-sourced plan: `PlanProposed`, `PlanBlockUpdated` → `plan_blocks` (LWW, rebuildable, shuffled-replay safe) | YES |
| 5 | Planner inputs it actually uses: **fixed events** ("calendar-lite": add/delete) and **energy check-in 1–5** | YES |
| 6 | Candidate tasks from `items` (`kind=task`, `status=open`, not deleted); default estimate **30 min** when `estimate_min` is NULL | YES (owner Q2) |
| 7 | Re-plan triggers: manual "Re-plan" button; first open of a day with no plan; fixed event added/removed; energy check-in ≤ 2 | YES |
| 8 | Re-plan triggers: task overrun > 50%, block skipped twice | **DEFERRED**: needs block start/done/skip tracking that doesn't exist. Marked `PARTIAL` |
| 9 | Goals / projects / habits (5a) | **DEFERRED** (owner Q1). The planner only reads `goalLinked: Boolean`; no engine needs them yet |
| 10 | LLM explanation per moved block (§8 step 7) | **DEFERRED** to 8c (no real model yet) |

Slice 5a+5b stays **PARTIAL** after this, with the deferred rows listed. It won't be marked DONE.

## 3. Design

### 3.1 Events (`shared/.../events/EventPayload.kt`)
| Payload | Kind | Fields | Inverse |
|---|---|---|---|
| `PlanProposedPayload` (`plan.proposed`) | Irreversible | `day`, `blocks: List<PlanBlockSnapshot>`, `supersededBlockIds: List<String>`, `notToday: List<NotTodaySnapshot>` | — (re-plan is a new proposal; individual block edits are undoable) |
| `PlanBlockUpdatedPayload` (`plan.block.updated`) | Undoable | `blockId`, `changes: Map<String, FieldChange>` (fields: `locked`, `startAt`, `endAt`) | swap before/after (same pattern as `ItemUpdatedPayload`) |
| `FixedEventCreatedPayload` (`fixed.created`) | Undoable | `snapshot{title,startAt,endAt}` | `FixedEventDeleted` |
| `FixedEventDeletedPayload` (`fixed.deleted`) | Undoable | `snapshot` | `FixedEventCreated` (affects only `deleted=0`, same rule as items) |
| `CheckinRecordedPayload` (`checkin.recorded`) | Irreversible | `kind="energy"`, `value 1..5`, `at` | — (a later check-in supersedes; owner Q3) |

All go through new `Command`s → `EventStore.append()`. No direct writes.

### 3.2 Read models (`VaultFlow.sq` + new migration `2.sqm`)
- `plan_blocks` gains `field_hlc TEXT NOT NULL DEFAULT '{}'`, `deleted INTEGER NOT NULL DEFAULT 0`, `title TEXT`.
- New `fixed_events(id, title, start_at, end_at, caps, field_hlc, deleted)`.
- New `checkins(id, kind, value, at)` (matches §2.2).
- Projector rules (all timestamps from event HLC, never `now()`):
  - `PlanProposed`: upsert each block per field, but **only where `event.hlc > field_hlc[field]`**. Tombstone `supersededBlockIds` (`deleted=1`, LWW), **never a locked block**. "Not today" goes in a per-day row. This keeps replay order-independent.
  - `PlanBlockUpdated`: per-field LWW, like items.
  - `when` in `Projector.apply` becomes **exhaustive** (remove `else -> Unit`; list the non-projected Irreversible payloads explicitly), so the compiler catches a missing handler.
- `rebuildProjections()` clears and rebuilds the new tables; `local_*` untouched.

### 3.3 Engine fixes found while reading `DayPlanner.kt`
- An in-progress unlocked block (`start < now < end`) gets re-placed on re-plan. Spec: "moves only blocks that aren't locked and are still in the future". Fix: treat started blocks as immovable.
- Locked `task` blocks count toward deep-work minutes whatever their energy need. Fix: count only blocks whose item has `energyNeed >= 4`.
- Add `DayProfile.defaultEstimateMin = 30`.
- Each fix gets a new golden-day test. The existing 12 must still pass unchanged.

### 3.4 Runtime + one shared intent handler
- `VaultFlowRuntime` gains `planDay(day, trigger)`, `setBlockLocked`, `moveBlock`, `addFixedEvent`, `deleteFixedEvent`, `logEnergy`. Each reads the read models → runs `DayPlanner` → appends events → `refreshState()`. All run on `ioDispatcher`.
- New shared `VaultFlowIntentHandler` (commonMain) owns **all** intents, old and new. `MainActivity` and Desk `Main.kt` forward to it (this removes the duplicated `when` blocks). Lines stay well under 150 per Android component.
- `DayPlanner` comes off `wiring-allowlist.txt` because the Plan tab really calls it through the runtime.

### 3.5 UI (`shared/.../ui/PlanTab.kt`, commonMain Compose)
- Tab row: Now · **Plan** · Inbox.
- Vertical 06:30–22:30 timeline with 15-min grid. Fixed events are grey and immovable. Task blocks have a lock icon and drag handle (`detectVerticalDragGestures`, snap to 15 min, drop → `MoveBlock`). A move that hits an overlap or deadline is rejected with an inline message and no event.
- Header: energy check-in chips 1–5, a "Re-plan" button, and "+ Fixed event" (title, start, end in IST).
- "Not today" section with the reason in plain words.
- Undo snackbar for lock/move (reuses the existing undo path).

## 4. Files to touch
**New:** `shared/src/commonMain/kotlin/com/vaultflow/shared/ui/PlanTab.kt`, `.../ui/VaultFlowIntentHandler.kt`, `.../store/PlanReadModel.kt` (read-model → planner inputs mapping), `shared/src/commonMain/sqldelight/com/vaultflow/shared/store/2.sqm`, tests listed in §5.
**Changed:** `EventPayload.kt`, `Command.kt`, `EventStore.kt` (command → payload), `Projector.kt`, `VaultFlow.sq`, `DayPlanner.kt`, `DayProfile.kt`, `VaultFlowRuntime.kt`, `VaultFlowModels.kt`, `VaultFlowApp.kt`, `androidCore/.../MainActivity.kt`, `desk/.../Main.kt`, `wiring-allowlist.txt`, `docs/FLOWS.md` (row E), `docs/PHONE_TESTS.md`, `scripts/phone-test.ps1` (if a debug-receiver hook is needed), and on close-out `MILESTONES`/`PROGRESS`/`HANDOFF`/`CHANGELOG`.
**New dependencies:** none.

## 5. Tests
| Test | What it proves |
|---|---|
| `PlanFlowE2ETest` (commonTest, real `EventStore` + SQLDelight + `Projector`, fake clock only) | capture "write report" → item → `planDay` → `plan_blocks` row → `uiState.planBlocks` shows it. Lock → re-plan keeps it in place. Add an overlapping fixed event → the unlocked block moves and the locked one doesn't. Energy 1 → deep task goes to "Not today" with `energy_mismatch` |
| `PlanProjectionPropertyTest` (Kotest, ≥ 1000 cases) | random `PlanProposed`/`PlanBlockUpdated`/`FixedEvent*` logs: live == replay == shuffled replay. A locked block is never tombstoned. `inverse(inverse(e)) == e` for the new Undoable payloads |
| `PlanUndoTest` | undo of move/lock restores before-values; undo conflict → `local_warnings` |
| `DayPlannerTest` (+3) | in-progress block immovable; deep-work count uses energy need; default 30-min estimate |
| `DesktopDbMigrationTest` (desktopTest) | a v2 DB with Slice 2–8b data migrates to v3, keeps every row, and gains the new tables/columns |
| `VaultFlowIntentHandlerTest` | every intent (old + new) maps to the right runtime call |
| Desk `--selftest` phase 3 | real Desk profile dir (temp): capture → plan → `DESK_SELFTEST_PLAN=PASS` |
| Phone (`DEVICE-PENDING`) | exact steps in `PHONE_TESTS.md`: open Plan, drag, lock, add fixed event, re-plan, kill + reopen app → plan persists |

## 6. Risks
- **Migration on your phone DB:** the first real `2.sqm`. Mitigation: additive only (`ALTER TABLE ADD COLUMN` with defaults, `CREATE TABLE IF NOT EXISTS`), plus a migration test on a populated v2 DB.
- **Drag in Compose Multiplatform** behaves slightly differently on touch and mouse. Mitigation: ±15 buttons are the fallback, and drag logic is a pure function `snap(offsetPx, pxPerMin) → minutes` that's unit-tested.
- **Plan churn:** every re-plan writes a `PlanProposed` event, and those stay in the log forever. Mitigation: skip appending when the new plan equals the current one.
- **Sync:** the new events sync like any other. Phone and laptop planning the same day can both propose; LWW per block field settles it deterministically.

## 7. Questions for the owner
1. **Q1:** Defer goals/projects/habits (5a) to a later slice? *(recommended: yes)*
2. **Q2:** Default estimate of **30 min** for tasks without one? *(recommended: yes; editing estimates comes with the item editor)*
3. **Q3:** Energy check-in as Irreversible (latest wins), not undoable? *(recommended: yes)*
4. **Q4:** OK to defer the "overrun > 50%" and "skipped twice" triggers? *(recommended: yes, with Slice 5b left PARTIAL)*

## 8. Self-review (`docs/REVIEW_CHECKLIST.md`)
| Check | Result | Note |
|---|---|---|
| INTEGRATED (reachable from `androidCore` + `desk`) | PASS | Plan tab → intent handler → runtime → `DayPlanner`; allowlist entry removed |
| END-TO-END test through EventStore → Projector → read model → engine → UI state | PASS | `PlanFlowE2ETest` |
| CONTRACTS via `shared/` interfaces | PASS | roots only forward intents to the shared handler |
| `docs/FLOWS.md` row E updated | PASS | planned; ends `PARTIAL` (§2 rows 8–10) |
| Desk selftest / phone harness extended | PASS | Desk phase 3; phone steps `DEVICE-PENDING` |
| Stable deps only / no new deps | PASS | none added |
| commonMain free of `java.*`/`android.*` | PASS | Compose MP + kotlinx-datetime only |
| Guards untouched (no INTERNET/outbound intents/backup) | PASS | no manifest change |
| All state via `EventStore.append()`; every event Undoable/Irreversible; Undoable has `inverse()`; updates carry before/after | PASS | §3.1 |
| Projector uses HLC not `now()`; shuffled replay identical | PASS | §3.2 + property test |
| `local_*` not event-sourced / not wiped | PASS | no `local_*` changes |
| Provenance (no untrusted text in LLM planner context) | PASS (n/a) | `DayPlanner` is deterministic, not the LLM Planner; no context builder change |
| UTC ms storage, IST only for display/scheduling | PASS | day boundaries via `IstTime` |
| Synthetic test data only | PASS | |
| Every DONE WHEN item mapped to a test | **PARTIAL** | "Plan screen: drag, lock" and "re-plan triggers" are mapped; overrun/skip triggers deferred (Q4) |
| No unflagged stubs/TODOs | PASS | deferrals listed in §2 |
