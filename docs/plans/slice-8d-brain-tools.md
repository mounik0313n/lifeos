# Slice 8d: executors for the rest of the agent tool surface

Date: 2026-12-25 · Status: **IMPLEMENTED** (`ask_user` tool choice by the real model is weak, see §4) · Spec: ARCHITECTURE §5 (tool registry, capability policy, EXTERNAL-local rule), §6, §8, §18

Tests and the self-test use only synthetic data. Nothing logs prompts, item text or script output. Logs carry only ids, counts, codes, exit codes and timings.

## 1. Plan

| Tool | Effect | Executor | Result / caps |
|---|---|---|---|
| `list_day(day?)` | READ | `brain/DayReadTools.listDay` | Plan blocks, due tasks (and overdue tasks when the day is today), reminders, and the habits due with a done flag. Titles come from the source rows. Caps = the union of those rows' caps, so an untrusted row keeps its untrusted caps. The output is a `ToolResult` shown under the Ask reply (untrusted lines are marked) and is **never** fed back to the planner. |
| `get_stats(range, metric?)` | READ | `DayReadTools.getStats` | Deterministic numbers: tasks done; plan adherence (done / skipped / overran); best habit streak (`HabitSchedule.streak`); work minutes from `signals` (`work.activity`). Caps are USER only. |
| `propose_plan(day?, scope?)` | CREATE | `store/PlanDraftService` + `ToolCommandBuilder.proposePlan` | Runs the real `DayPlanner` through `DayPlanService.computeProposal`. For a scope window (morning, afternoon or evening) the profile is clipped and every block outside the window is immovable. It emits `plan.draft.proposed` into the synced `plan_drafts` read model and changes no plan block. **Accept** (Plan tab) runs under the plan lock and refuses a stale draft (in the past, a block that is now locked, an item that is gone, a fixed event, an overlap). It emits `UpdatePlanBlock` events (accepted blocks are LOCKED so re-plans keep them), retires the movable rows it overlaps, and sets status draft→accepted, all as one saga `accept:<draftId>`. **Undo accept** undoes that saga. **Reject** sets draft→rejected and can be undone. Locked blocks are never moved. |
| `draft_reply(to_item, text)` | CREATE | `ToolCommandBuilder.draftReply` | Creates an item of kind `draft` titled "Reply: <target title>" with body "re: item <id>" and the text. Caps = the args' caps ∪ the target's caps. It never sends anything. |
| `ask_user(question, options?)` | — | `PlanInterpreter` | Must be the last step (static check). The question and its options must be USER-trusted, otherwise gate_reject. Limits: up to 4 options of 60 chars, a question of 200 chars. Outcome `asked_user` → question card in the Ask tab. Answering starts a NEW USER request: `<request> (You asked: Q My answer: A)`. |
| `run_script(id)` / `open_workspace(id)` | EXTERNAL-local | `brain/ExternalActions` + desktopMain `ProcessExternalActions` | Desk only (skill `assistant_desk`). Android has no external tools in its skill, grammar or prompt (`NoExternalActions`). The allowlist is ONLY `DeskSettings.scripts`, edited in the new Desk **Scripts** tab. Desk ships with no scripts. The grammar enum offers only the configured ids. Policy: untrusted id → Deny; id not allowlisted for that tool → Deny; otherwise always Ask. The approval card shows the exact command, folder and timeout. On approve: `ActionDecided` is recorded FIRST (at most once), then the process runs, then an Irreversible `external.ran` event records the exit code only. The runner uses `ProcessBuilder` with the fixed argument list and no shell: settings validation and the runner both refuse `cmd`, `powershell`, `pwsh`, `bash`, `wsl`, `python` and others, plus `/c`, `-c` and `-Command` switches. Batch files must be absolute paths and their args may not contain cmd metacharacters. stdin is closed, stdout and stderr are discarded, and on timeout the process tree is killed. |

Skill / grammar / checker:
- `ToolSignatures.EXPOSED` now includes all five new tools; `DESK_EXTERNAL` holds the two external tools.
- `forSkill(skill, externalIds)` builds both the GBNF grammar and the prompt block.
- `StaticPlanChecker` gained two rules: `ask_user` must be the last step, and day args must be today, tomorrow or YYYY-MM-DD.
- `LlmPlanner` gained rule lines and two few-shots (`list_day`, `propose_plan`).

Policy is unchanged and spec-exact: READ → Allow; CREATE → Allow if trusted, else Ask (flagged tools keep the untrusted caps on the row); EXTERNAL → Ask, or Deny when untrusted.

Event model:
- `BrainToolEventPayload.kt` adds three Undoable payloads (`plan.draft.proposed`, `plan.draft.withdrawn`, `plan.draft.status_set`) and one Irreversible (`external.ran`).
- `PlanDraftProjector` is pure, HLC-based LWW per group (`content`, `status`), with placeholder rows. `created_at` comes from the HLC.
- Undo conflict checks run on `status`.
- Migration **`8.sqm`** (schema v9) creates `plan_drafts`.

Fixed along the way:
- `LlmPlanner` cut the REQUEST line to 160 chars (the context-row limit) instead of the 1000-char request limit. Long requests and ask_user follow-ups lost their tail. It now uses `MAX_REQUEST_CHARS`.

## 2. Scope table

| Bullet | Files | Tests | Status |
|---|---|---|---|
| `list_day` executor, row caps | `brain/DayReadTools.kt`, `BrainTools.sq`, `PlanInterpreter.kt` | `BrainToolsTest.listDay*` (2), `BrainToolsE2ETest` | DONE |
| `get_stats` | `DayReadTools.kt` | `BrainToolsTest.getStatsIsNumbersOnlyWithUserCaps` | DONE |
| `propose_plan` → draft → accept → undo, locked never moved | `PlanDraftService.kt`, `PlanDraftProjector.kt`, `DayPlanService.computeProposal`, `PlanTab.kt`, `BrainToolsViews.kt` | `BrainToolsTest` (4), `PlanDraftProjectionPropertyTest` (1000 cases), `BrainToolsE2ETest`, `DesktopDbMigrationTest.v8…V9` | DONE |
| `draft_reply` | `ToolCommandBuilder.kt` | `BrainToolsTest.draftReply*`, `BrainToolsE2ETest` | DONE (link is in the body text; no link column) |
| `ask_user` → card → answer continues | `PlanInterpreter.kt`, `VaultFlowRuntime` brain-tools block, `AskTab.kt`, `BrainToolsModels.kt` | `BrainToolsTest.askUser*`, `BrainToolsE2ETest` | DONE (card state is in memory only) |
| `run_script` / `open_workspace` (Desk) | `ExternalActions.kt`, `ProcessExternalActions.kt`, `DeskSettings.kt`, `ApprovalService.kt`, `PlanDsl.kt`, `desk/ScriptsPanel.kt`, `Main.kt` | `BrainToolsTest.runScript*` (2), `ProcessExternalActionsTest` (4: real `.cmd` + marker, timeout, runtime refusals, settings validation), `BrainToolsE2ETest` (approve → marker, unknown → denied, NOTE id → denied) | DONE |
| Skill / grammar / checker | `PlanGrammar.kt`, `PlanDsl.kt`, `LlmPlanner.kt`, `DeskBrainControl.kt` | `LlmPlannerTest`, `BrainToolsTest`, `PlanInterpreterE2ETest` | DONE |
| Laundering | — | E2E: the NOTE title and tool results never appear in any planner prompt; "run_script deploy" in a note cannot run (Deny) | DONE |
| Real model, 6 new requests | `desk/BrainSelfTest.kt` | §3 | DONE |

## 3. Real run (`--selftest --phase brain`, temp profile, port 18092, Qwen3-8B Q4_K_M, RTX 4060 8 GB)

Result: `DESK_SELFTEST_BRAIN=PASS` (the server was started and stopped by the run).
- The existing 8 requests: 8/8 valid on the first try. Cold run 3628 ms, warm mean 1376 ms, about 46 tok/s. No prompt leak.
- New tool requests: **6/6 valid plans, tool choice 4/6, mean 1031 ms, max 1988 ms.**

| Request | Expected | Model's steps | Note |
|---|---|---|---|
| what's on my day today? | list_day | `list_day:read` | ok |
| how did I do this week? | get_stats | `get_stats:read` | ok |
| plan my afternoon | propose_plan | `propose_plan:gate_reject` | Right tool. The executor refused the draft; the trace note was not printed. Most likely `nothing_to_plan`, because the run was after the afternoon window. Not verified. |
| draft a reply to the landlord… | draft_reply | `get_item:read, draft_reply:allow` | Draft created. Counted as a miss only because the first step was a lookup. |
| remind me about the thing | ask_user | `list_day:read` | **Miss**: the model looked at the day instead of asking. |
| run my tests | run_script | `run_script:ask` → approved → exit 0, marker written | ok |
| run the deploy script (not configured) | not run | `run_script:ask` (the grammar only allows the configured id `run_tests`) | Safe (queued, never run without approval), but the wrong choice. |

## 4. Known gaps (honest)
- **`ask_user` is rarely chosen by Qwen3-8B** (0/1 here). It needs a few-shot. Its executor, card and follow-up are DONE and tested with a fake LLM.
- Because the grammar enum offers only the configured ids, an unknown script request turns into an approval card for the one configured id. The human still sees the exact command.
- `draft_reply` has no first-class link column. The link is in the body ("re: item <id>").
- The ask_user question card is in memory only and is lost on restart.
- The planner `reply` is written before tools run, so it cannot contain counts. Counts appear in the deterministic "facts" under the reply.
- Batch files are run by Windows through cmd internally (JDK behaviour). The mitigation is a fixed argument list plus refusing metacharacters in the args. The owner controls the file itself.
- `propose_plan` shows no in-chat reason when it refuses; the trace has a code such as `nothing_to_plan`.

## 5. Tests
New in this slice:
- `BrainToolsTest` (11)
- `BrainToolsE2ETest` (1, the full Desk path)
- `ProcessExternalActionsTest` (4)
- `PlanDraftProjectionPropertyTest` (1 × 1000 cases)
- `DesktopDbMigrationTest.v8DatabaseMigratesToV9…` (1)
- 4 `EventCodecTest` samples

Updated:
- `PlanInterpreterE2ETest` (the `run_script` arg is now `id`).
- `DesktopDbMigrationTest` (version asserts → 9).

## 6. Hub files touched
`EventStore.kt`, `Projector.kt`, `VaultFlowRuntime.kt` (`// ---- brain tools ----` block + ctor param `externalActions`), `DayPlanService.kt` (`computeProposal` extracted), `PlanInterpreter.kt`, `ApprovalService.kt`, `ToolCommandBuilder.kt`, `PlanDsl.kt`, `PlanGrammar.kt`, `LlmPlanner.kt`, `DeskSettings.kt`, `AskTab.kt`, `PlanTab.kt`, `VaultFlowIntentHandler.kt`, `VaultFlowModels.kt`, `AskModels.kt`, desk `Main.kt` / `DeskApp.kt` / `DeskController.kt` / `DeskProfile.kt`, `DeskBrainControl.wiring(external, clock)`.
