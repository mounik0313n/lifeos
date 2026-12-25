# Slice 8a (Desk) + 8c: local llama.cpp brain, model installer, Ask console, approvals + sagas

Date: 2026-12-25 · Status: **IMPLEMENTED on branch `worktree-agent-a9114539cfb35f44d`, slice PARTIAL** (Android `LiteRtLmExecutor` is out of scope) · Spec: ARCHITECTURE §3.1, §5, §6, §19 · BUILD_PLAN "Slice 8a", "Slice 8c"

## 1. Where things stood (before this slice)
- 8b had a deterministic `PlanInterpreter`, `CapabilityPolicy`, `action_queue` and `agent_runs`. The only planner was `FakePlanner`. Nothing called an LLM, and no approval UI or saga existed.
- Defects from the lead's audit, all fixed here:
  - (1) Reader output caps were trusted as the Reader returned them.
  - (2) `StaticPlanChecker` had no per-skill allowlist and no arity/type checks. It treated "$50 rent" as a reference, and a missing ref field silently fell back to `value`.
  - (3) The `action_queue` projection depended on apply order.
  - (4) The safety suite never ran through the interpreter.

## 2. Owner decisions applied
- Free and local only. Desk uses llama.cpp `llama-server` on 127.0.0.1 with Qwen3-8B Q4_K_M. Files are in `C:\Dev\lifeos-models` (downloaded by the lead, not by this slice).
- **Companion replies.** A plan may carry an optional `reply` (≤ 600 chars). It is display-only, never resolved, and never writes state. It is recorded in ARCHITECTURE §5 as a single paragraph, the only ARCHITECTURE edit.

## 3. Design
- **`LlmExecutor`** (commonMain `brain/llm/`): `generate(LlmRequest) → LlmResult`. Success carries text, tokens, latency and tok/s. Failure is typed: Unavailable / Timeout / BadOutput. The interface has no network code. Android's `LiteRtLmExecutor` will implement this same interface.
- **`LlamaCppExecutor`** (shared/**desktopMain**):
  - Why desktopMain: the code is JVM-only (`java.net.http`), and desktopMain never ships to Android. It is testable with the existing desktopTest dependencies, so no new deps and no test deps added to `desk`.
  - Uses `java.net.http` with NO_PROXY and no redirects.
  - Base URL must be `http://127.0.0.1` or `http://[::1]`. It refuses `localhost`, other IPs, user-info, paths and https.
  - Applies Qwen3 ChatML with thinking disabled (empty `<think>` block) and POSTs `/completion` with `grammar` or `json_schema`. Also does a `/health` probe.
  - The log callback gets ids, codes and timings only, never prompt or response text.
- **`LlamaServerManager`**:
  - Launches `llama-server --host 127.0.0.1 --port P -m M -ngl 99 -c 8192 -np 1`, with child stdout/stderr discarded, and waits for `/health`.
  - Attaches to a server that is already healthy, and never stops a process it did not start.
  - Stops its own child by process handle on Stop, window close and the JVM shutdown hook.
- **`BrainSettings`**: `<profile>/brain.json`, device-local, created with defaults that point at `C:\Dev\lifeos-models`, port 18089.
- **`ModelInstaller`** (§3.1, Desk flavour):
  - Uses the pinned `brain/models.json` resource (id, file, size, sha256, version).
  - Checks size first (so a truncated or oversized file is refused without hashing), then a streaming SHA-256 with an 8 MiB buffer.
  - Records the model in `local_models`: the new row becomes active and older rows are kept inactive for rollback.
  - The 5 GB file is verified in place, not copied. App start uses a fast check (same file, size and hash as the active row); "Verify" re-hashes the whole file.
- **`DeskBrainControl`** (`BrainControl`): model status plus server status, Start/Stop/Verify, last latency and tok/s. Start refuses unless the model is VERIFIED.
- **`LlmPlanner`**:
  - Prompt = system rules + TOOLS block (from `ToolSignatures.EXPOSED`) + 4 synthetic few-shots + user turn.
  - The user turn has the IST NOW line with tomorrow's date, CONTEXT (USER rows only: items, and since the 5a merge also goals, projects and habits, re-filtered through `PlannerContextBuilder`), TODAY'S PLAN and REQUEST.
  - Limits: 40 rows, 160 chars per row, 1000 request chars.
  - Uses a GBNF grammar generated from the tool signatures: `{"steps":[0..12 typed steps],"reply":"..."}`, with per-tool arg enums.
  - Parse is strict (unknown keys rejected), followed by `StaticPlanChecker(ASSISTANT)`. One retry with the errors appended, then `PlannerFailure`. Unavailable and timeout are not retried.
- **`LlmReader`**: quarantined, with no tools and a GBNF flat object for the schema (InvoiceInfo / EventInfo / TaskInfo / Summary). Output must match the schema keys exactly. Any failure yields empty strings. Values are capped at 300 chars.
- **Interpreter fixes (audit)**:
  - Reader caps are computed by the interpreter (`input.caps + READER(schema)`) and normalised to the schema fields. Whatever caps the Reader returns are ignored.
  - Only `$s<N>[.<field>]` is a reference (`PlanRefs`).
  - A ref to a field the step does not output fails the static check, and fails at runtime as `gate_reject`.
  - Per-skill allowlist via `SkillRegistry` (GENERAL = all registry tools, ASSISTANT = tools with executors).
  - Arg arity, enum and numeric checks run against `ToolSignatures`.
  - Effects are built by `ToolCommandBuilder`. Auto-commits use `sagaId = runId`, so "Undo run" undoes the whole run.
- **`action_queue` LWW (audit #3)**:
  - `4.sqm` (renumbered after Slice 5a took `3.sqm`; schema v5) adds `field_hlc`, and `ActionQueueProjector` keeps two LWW groups: `queued` and `status`.
  - A decision that arrives before its queue event creates a placeholder row. A later `ActionQueued` can't reset a newer decision, and competing decisions resolve by HLC.
- **Approvals + `SagaExecutor`** (§6):
  - Approve or "Approve all in run" runs the steps as events sharing one saga_id. If a step fails, the earlier steps are compensated (inverse events) in reverse.
  - Edit: edited values become USER provenance and the gates re-run.
  - Reject: `ActionRejected` + `ActionDecided(rejected)`.
  - Expired (> 48 h): `ActionDecided(expired)`, refused, never auto-committed. Deny can never be overridden.
- **Runtime** (block `// ---- Slice 8c brain ----`):
  - **Stable entry point `suspend fun runAgentRequest(request: String): AgentRunResult`** (for the Slice 6 hotkey bar). Calls are serialized, use skill ASSISTANT, and arm reminders.
  - `approveAction`, `approveRun`, `editAndApproveAction`, `rejectAction`, `undoSaga`, `brainStart/Stop/Refresh`.
  - With no brain wired (Android today, or a Desk with the server down), the run is recorded as `planner_unavailable` and the UI says "Local model not running…". There is no fake fallback.
- **Ask tab** (shared Compose): Brain section, request box, reply, steps with outcome, approval cards (before/after diff, why, sources, risk colour, Approve/Edit/Reject/Approve all), and history from `agent_runs` with an expandable structural trace (tool, outcome, arg *shapes* only) plus Undo.

## 4. Scope table
| Bullet (BUILD_PLAN 8a Desk / 8c + task brief) | Files | Tests | Status |
|---|---|---|---|
| `LlmExecutor` interface (commonMain, typed errors) | `brain/llm/LlmExecutor.kt` | LlmPlannerTest, LlamaCppExecutorTest | DONE |
| `LlamaCppExecutor`: loopback-only, ChatML no-think, grammar/json_schema, /health, timeouts, no content logs | `desktopMain/brain/desk/LlamaCppExecutor.kt` | LlamaCppExecutorTest (7) | DONE |
| `LlamaServerManager`: launch / attach / health wait / stop own PID / shutdown hook | `LlamaServerManager.kt`, `desk/Main.kt` | LlamaServerManagerTest (4), real selftest | DONE |
| `brain.json` device-local settings | `BrainSettings.kt` | ModelInstallerTest.brainSettings… | DONE |
| Pinned `models.json`, streaming SHA-256, size/truncation refusal, `local_models` + previous kept | `ModelInstaller.kt`, `resources/brain/models.json`, `Brain.sq` | ModelInstallerTest (6), real selftest (VERIFIED, 49 s hash) | DONE |
| Desk Brain UI: model + server status, Start/Stop/Verify, last latency | `AskTab.kt` (BrainSection), `DeskBrainControl.kt` | BrainE2ETest | DONE (no screenshot test) |
| `LlmPlanner`: USER-only prompt, tool sigs, few-shots, IST now, GBNF, strict parse, 1 retry, fail safe | `LlmPlanner.kt`, `PlanGrammar.kt` | LlmPlannerTest (11), InterpreterLaunderingSafetyTest | DONE |
| `LlmReader`: quarantined, schema-typed, untrusted caps | `LlmReader.kt` | LlmPlannerTest (reader cases) | DONE |
| Companion `reply` (≤ 600, display-only, never resolved, no Reader output) | `PlanDsl.kt`, `PlanGrammar.kt`, `AskTab.kt`, ARCHITECTURE §5 | InterpreterLaunderingSafetyTest (reply cases), LlmPlannerTest | DONE |
| 8c wiring: Desk composition root passes the real brain; offline = "Local model not running", no FakePlanner in app | `desk/Main.kt`, `VaultFlowRuntime.kt`, `BrainWiring.kt`, `wiring-allowlist.txt` | BrainE2ETest.serverDown…, ApprovalFlowE2ETest.noLocalModel… | DONE |
| Ask / Agent Console tab (request, reply, steps, latency, history + structural trace) | `AskTab.kt`, `AskModels.kt`, `AskIntentHandler.kt`, `AskReadModel.kt`, `VaultFlowApp.kt` | BrainE2ETest, ApprovalFlowE2ETest | DONE |
| Approvals UI + SagaExecutor (approve / edit / reject / expire / approve-run compensation / undo) | `ApprovalService.kt`, `SagaExecutor.kt`, `ToolCommandBuilder.kt` | ApprovalFlowE2ETest (8), BrainE2ETest | DONE |
| Audit 1: interpreter computes Reader caps | `PlanInterpreter.kt` | InterpreterLaunderingSafetyTest.lyingReader… | DONE |
| Audit 2: skill allowlist, arity/type, `$`-literal, missing-field = error | `PlanDsl.kt`, `PlanInterpreter.kt` | InterpreterLaunderingSafetyTest (4 cases), SafetySuiteTest | DONE |
| Audit 3: `action_queue` LWW by HLC + shuffled replay | `4.sqm`, `ActionQueueProjector.kt`, `Projector.kt`, `EventStore.kt` | ActionQueueReplayPropertyTest (1000 cases + targeted), DesktopDbMigrationTest | DONE |
| Audit 4: interpreter-level laundering tests | — | InterpreterLaunderingSafetyTest (12) | DONE |
| Real model round trip (Desk selftest `--phase brain`) | `desk/BrainSelfTest.kt` | `DESK_SELFTEST_BRAIN=PASS` (§6) | DONE |
| Android `LiteRtLmExecutor` | — | — | OUT OF SCOPE ("apart from mobile"): interface ready |

## 5. Tests (real counts from `:shared:desktopTest`, commonTest runs inside it)
New test classes / methods:
- InterpreterLaunderingSafetyTest **13**: real PlanInterpreter + Fake LLM boundary. Covers Reader→create_item, Reader→reminder time, Reader→update/archive target, untrusted ref→reminder item, lying Reader, `$50` literal, missing ref field, Reader field not in schema, assistant-skill internal tool + unknown arg, malicious note title/body/id never in the real LlmPlanner prompt, reply never resolved, reply > 600, and (after the Slice 5a merge) USER goals / projects / habits + today's plan with titles joined from items / habits are in the prompt while NOTE/OCR goals and habits are not.
- LlmPlannerTest **11**.
- ApprovalFlowE2ETest **8**.
- ActionQueueReplayPropertyTest **2** (one runs 1000 seeded cases).
- LlamaCppExecutorTest **7**.
- LlamaServerManagerTest **4**.
- ModelInstallerTest **6**.
- BrainE2ETest **2**.

Total new: **54 test methods** (after the Slice 5a merge).

Safety-suite honesty:
- `SafetySuiteTest` still holds the **105 pure `CapabilityPolicy.evaluate` cases** (3 test methods, 100 % pass). Those are policy-unit cases, not E2E.
- Interpreter-level injection/laundering cases through the real interpreter: **12** (this slice) + **3** (PlanInterpreterE2ETest, 8b).
- Real-model prompt-leak check: 1 (selftest, `prompt_leak=false`).

Changed tests:
- PlanInterpreterE2ETest: schema `VendorNote` → `TaskInfo` (an unknown schema is now a static error), and `create_item` now passes `kind`.
- DesktopDbMigrationTest: v2 → v5 and v3 → v5 rebuild the pre-4.sqm `action_queue`; new v4 → v5 test (rows survive, LWW decide works). All 3 existing migration tests kept.

## 6. Go / no-go (real run, `--selftest --phase brain`, temp profile, 2026-12-25)
Hardware: RTX 4060 Laptop 8 GB, 16 GB RAM. llama.cpp b13368 CUDA 13.5, Qwen3-8B Q4_K_M, `-ngl 99 -c 8192 -np 1`.

| Metric | Value |
|---|---|
| Full SHA-256 of the 5,027,783,488-byte model | 49.3 s → VERIFIED |
| llama-server launch → `/health` ok (model load) | 29.2 s |
| Requests (8 synthetic, mixed create/remind/reschedule/checkin/note/archive/question) | 8 |
| Valid plan JSON (parse + static check) | **8/8, all on the first try** (0 retries) |
| Cold request (first, includes prompt processing of system + few-shots) | 4.7 s |
| Warm requests mean / max | **2.8 s** / 4.1 s |
| Generation speed | 35–45 tok/s (last 39.7) |
| VRAM used while serving | ~5.95 GB of 8 GB |
| llama-server RSS | ~1.5 GB |
| Outcomes | remind → create_item+create_reminder auto-committed; reschedule → queued → approved via saga → due changed → saga undo restored it; archive → queued; question → reply only, 0 steps |
| Prompt leak of a seeded malicious NOTE | none |
| Server stopped by PID at the end | yes (PID 6788 gone, VRAM back to 119 MiB) |

**Re-run after merging main (audit fixes + Slice 5a, prompt now also carries goals/projects/habits):** `DESK_SELFTEST_BRAIN=PASS`, 8/8 valid on the first try, cold 5.0 s, warm mean 3.1 s / max 4.4 s, 36–44 tok/s, VRAM ~5.96 GB. The OS file cache was warm, so the hash took 5.4 s and the load 4.7 s; server RSS was ~4.6 GB, which includes mmapped model pages. Server PID 50668 was stopped.

**Verdict: GO for Desk.** The interactive latency is about 3 s warm, with 100 % valid structured output on this small set.

Caveats:
- 8 requests is a small sample.
- The selftest checks structure and outcomes, not that every argument is semantically perfect (e.g. that the chosen time is exactly right). DateParser and ArgTime normalise times deterministically.

## 7. Known gaps
- Android has no `LlmExecutor`, so CORE shows "Local model not running" (by design until the Android 8a part).
- Registry tools without executors (`list_day`, `get_stats`, `propose_plan`, `draft_reply`, `open_workspace`, `run_script`, `ask_user`) are hidden from the LLM (ASSISTANT skill). Under GENERAL they can still be planned, and they record `no_executor`.
- Desk app start does only a fast check (path + size + recorded hash). A full re-hash happens on "Verify" or in the selftest.
- Model promotion is not eval-gated (Slice 9c). Installing activates the new model and keeps the previous row.
- Reader schemas are a fixed set of 4. The Reader is not used by the few-shots beyond the InvoiceInfo example.
- No Compose UI screenshot test for the Ask tab. Behaviour is covered through uiState in BrainE2ETest and ApprovalFlowE2ETest.
- `scripts/test-all.ps1` does not run `--phase brain`, because it needs the GPU and model. Run it manually.

## 8. Hub files touched
- `VaultFlowRuntime.kt`: one delimited block, a constructor param `brain`, a `skill` param on the 3-arg `runAgentRequest`, and start/refresh hooks.
- `Projector.kt`: 2 dispatch lines + an `ActionQueueProjector` field.
- `EventStore.kt`: one line (`Projector(queries, database.brainQueries)`).
- `VaultFlow.sq`: `action_queue.field_hlc` added last.
- New `Brain.sq` and `4.sqm` (schema v5).
- `PlanDsl.kt`, `PlanInterpreter.kt`.
- `VaultFlowModels.kt`, `VaultFlowIntentHandler.kt`, `VaultFlowApp.kt`: ASK tab.
- `desk/Main.kt`, `desk/build.gradle.kts` (`modules("java.net.http")`).
- `wiring-allowlist.txt`, `docs/ARCHITECTURE.md` (§5 paragraph).
- No new dependencies.
