# VaultFlow Local MCP server (Desk, stdio only)

Owner decision (2026-12-26), ARCHITECTURE §5: a local MCP server on Desk that exposes the existing tool registry.
MCP clients are an untrusted actor `mcp:<client>`. Every effect goes through the same Gates and needs approval.
Read tools return USER-provenance data only.

## What it is
- `VaultFlow.exe --mcp --profile <dir>` speaks the Model Context Protocol (JSON-RPC 2.0, one message per line) on
  stdin/stdout. It opens **no network socket** of any kind. The protocol code is hand-written with
  kotlinx.serialization, so there is no new dependency (`shared/.../mcp/McpServer.kt`).
- Methods: `initialize`, `ping`, `tools/list`, `tools/call`, `resources/list` (empty), `prompts/list` (empty).
  Notifications are accepted and get no response. JSON-RPC batches are refused (MCP 2025-06-18 removed them).
  Protocol versions: `2025-06-18` (default), `2025-03-26`, `2024-11-05`.
- **OFF by default.** Unless the owner turns on *Desk → Local MCP*, `--mcp` exits with code 3 and the message
  "VaultFlow Local MCP is OFF for this profile" on stderr. The switch is `<profile>/mcp.json`.

## Tools (14, all from the existing registry; no other tools exist)
| Tool | Effect | Over MCP |
|---|---|---|
| `search_vault`, `get_item`, `list_day`, `get_stats` | READ | answered; USER rows only, others as `[from note]` / `[from notification]` |
| `create_item`, `create_reminder`, `log_checkin`, `create_habit`, `propose_plan` | CREATE | **queued for approval** |
| `update_item`, `reschedule`, `move_block` | MUTATE | queued for approval |
| `cancel_reminder`, `archive_item` | DELETE (soft) | queued for approval |

Not exposed: `query_reader` (quarantined Reader), `draft_reply`, `ask_user`, `open_workspace` and `run_script`
(EXTERNAL-local). The input schemas come from `ToolSignatures`, so they always match what the gates accept.

## How a call runs
1. `tools/call` → one-step Plan → the SAME `PlanInterpreter` (static check → schema/semantic validation →
   CapabilityPolicy → risk), skill `mcp`, actor `mcp:<client>` (client name from `initialize`, sanitised).
2. `RunOptions.approvalForAll`: every effect `Allow` becomes `Ask`, so even a CREATE lands in `action_queue`
   (`needs_approval`, 48 h expiry). The owner approves / edits / rejects it in Desk → Ask → Approvals.
   An MCP client can never commit anything.
3. Reads are rendered with the planner's provenance rule: rows whose caps are entirely `USER` are shown;
   anything with NOTE / NOTIF / OCR / Reader provenance is a marker, never its text.
4. Rate limit 30 calls/min per server process; argument values ≤ 2000 chars, primitives only.
5. `<profile>/mcp-log.txt`: one line per message with client, method, tool, status and ids. No arguments, no results.

## Database access (single writer per node)
- **Desk closed:** each call takes the profile lock (`<profile>/.lock`, the same OS lock Desk holds), opens the
  SQLCipher vault with the DPAPI-wrapped key, runs, and closes it again. A Desk start during that split second
  sees "already running" and can simply be started again.
- **Desk running:** the lock is held, so the call is relayed to Desk through `<profile>/mcp-relay/`
  (`<uuid>.req` → `<uuid>.resp`, both DPAPI-protected, written via `.tmp` + rename, deleted when read). Desk runs it
  on its own EventStore, so there is exactly one writer. No answer within 20 s → a clear tool error.
- No vault in the profile yet → tool error "start VaultFlow Desk once first".

## Client configuration
Desk → Local MCP shows the exact command line and a ready-to-copy JSON block. Typical config for a local MCP client
that launches stdio servers (Claude Desktop `claude_desktop_config.json`, or any client with the same shape):

```json
{
  "mcpServers": {
    "vaultflow": {
      "command": "C:\\Dev\\VaultFlow\\VaultFlow.exe",
      "args": ["--mcp", "--profile", "C:\\Users\\<you>\\AppData\\Roaming\\VaultFlow"]
    }
  }
}
```
When Desk is started from Gradle (`:desk:run`) the command shown is the Java launcher; use the packaged exe path above.

## Tests
- `shared/src/commonTest/.../McpServerTest.kt`: JSON-RPC round trip, `tools/list` == registry subset, malformed →
  -32700 / -32600 / -32601 / -32602, effect call → pending approval and never committed (then owner approval
  commits), untrusted text never echoed, rate limit.
- `desk/src/test/.../mcp/DeskMcpTest.kt`: OFF by default, client config JSON, no-vault error, selftest id.
- `VaultFlow.exe --selftest --profile <temp> --phase mcp` (id 112): direct path + relay path on the real encrypted
  file DB, then the skill map E2E.

# Skill map + guide
- Events (all Undoable): `skill.created` ⇄ `skill.deleted`, `skill.updated` (per-field before/after),
  `skill.practice.logged` ⇄ `skill.practice.removed`, `skill.target.set`, `skill.plan.proposed` ⇄
  `skill.plan.withdrawn`, `skill.plan.status`. The read model is an in-memory fold (`SkillFold`): no table,
  no migration (only a read query in `Skills.sq`).
- Evidence (dynamic since skill-map-dynamic): the `SkillSignals` engine over logged practice, Life skill quick logs,
  USER tasks/goals/projects/habits and WorkSensor samples (app, repo, non-private title words), see
  `docs/plans/skill-map-dynamic.md`. The local model still sees only `SkillGuide.facts`.
- Gap = max(0, target − own rating); priority = gap × 1.5 when not practised for 14 days; readiness =
  Σ min(level, target) / Σ target.
- Weekly plan: `weeklyMinutes / 45` blocks (1–14) over the next 7 days, split over the top 4 gaps by priority,
  19:00 on weekdays, 10:00 at weekends. It is a DRAFT; Accept (owner) creates ordinary tasks (area `skills`).
- The local model may only re-phrase `SkillGuide.facts`: USER-provenance skill names and numbers. No repo names,
  goal titles, notes or signals.
- UI: Skills screen (shared): Desk sidebar and phone "More". Bars drawn with Canvas, gaps, "next 3 actions".
