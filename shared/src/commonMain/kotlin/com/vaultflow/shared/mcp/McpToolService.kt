package com.vaultflow.shared.mcp

import com.vaultflow.shared.brain.AgentRunResult
import com.vaultflow.shared.brain.ContextRow
import com.vaultflow.shared.brain.Effect
import com.vaultflow.shared.brain.Plan
import com.vaultflow.shared.brain.PlanInterpreter
import com.vaultflow.shared.brain.PlanStep
import com.vaultflow.shared.brain.Planner
import com.vaultflow.shared.brain.Reader
import com.vaultflow.shared.brain.RunOptions
import com.vaultflow.shared.brain.SkillRegistry
import com.vaultflow.shared.brain.TaggedValue
import com.vaultflow.shared.brain.ToolRegistry
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.retrieval.HybridRetriever
import com.vaultflow.shared.retrieval.RetrievalCaller
import com.vaultflow.shared.store.VaultFlowDatabase

/**
 * MCP tool executor (owner decision 2026-12-26). Every call becomes a one-step Plan run through the SAME
 * [PlanInterpreter] (static check → schema/semantic validation → CapabilityPolicy → risk) with skill `mcp`, actor
 * `mcp:<client>` and [RunOptions.approvalForAll]: every effect, even a CREATE, lands in `action_queue` as
 * `needs_approval` for the owner (Desk Ask tab). Nothing is committed by an MCP client.
 *
 * Read results are rendered here from the read models with the planner's provenance rule: only rows whose caps are
 * entirely `USER` are shown; anything else is a `[from note]` / `[from notification]` marker (never its text).
 */
class McpToolService(
    private val database: VaultFlowDatabase,
    private val interpreter: PlanInterpreter,
    private val clockNowMs: () -> Long,
    private val retriever: HybridRetriever? = null,
) : McpBackend {
    override suspend fun call(client: String, tool: String, args: Map<String, String>): McpCallResult {
        if (tool !in SkillRegistry.MCP_TOOLS) return McpCallResult("Unknown tool.", isError = true, status = "unknown_tool")
        val actor = "mcp:" + McpServer.sanitizeClient(client)
        val plan = Plan(listOf(PlanStep("s1", tool, args)))
        val fixed = object : Planner {
            override val modelName: String = actor
            override suspend fun plan(request: String, context: List<ContextRow>): Plan = plan
        }
        val result = interpreter.run(
            rawRequest = "$actor $tool",
            planner = fixed,
            reader = NoReader,
            skill = SkillRegistry.MCP,
            skillVer = "1",
            options = RunOptions(
                actor = Actor(actor),
                approvalForAll = true,
                approvalReason = "requested by MCP client '${McpServer.sanitizeClient(client)}': owner approval required",
                checkTargets = false,
            ),
        )
        val step = result.trace.firstOrNull { it.stepId == "s1" } ?: result.trace.firstOrNull()
        val runIds = listOf("run=" + result.runId.value)
        return when {
            result.outcome == "static_check_failed" -> McpCallResult("Rejected: " + (step?.note ?: "invalid arguments"), isError = true, status = "invalid", ids = runIds)
            step?.decision == "gate_reject" -> McpCallResult("Rejected by ${com.vaultflow.shared.AppBrand.NAME} gates: ${step.note}", isError = true, status = "gate_reject", ids = runIds)
            step?.decision == "deny" -> McpCallResult("Denied by ${com.vaultflow.shared.AppBrand.NAME} policy: ${step.note}", isError = true, status = "denied", ids = runIds)
            result.queuedActionIds.isNotEmpty() -> McpCallResult(
                "Queued for the owner's approval in ${com.vaultflow.shared.AppBrand.NAME} on the laptop (Ask tab → Approvals). Nothing has changed yet; it " +
                    "expires in 48 h if not approved. action_id=${result.queuedActionIds.joinToString(",")}",
                status = "pending_approval",
                ids = runIds + result.queuedActionIds.map { "action=$it" },
            )
            ToolRegistry.TOOLS.getValue(tool).effect == Effect.READ -> render(tool, args, result).copy(ids = runIds)
            else -> McpCallResult("Not queued (${result.outcome}).", isError = true, status = result.outcome, ids = runIds)
        }
    }

    private suspend fun render(tool: String, args: Map<String, String>, result: AgentRunResult): McpCallResult = when (tool) {
        "get_item" -> getItem(args["id"].orEmpty())
        "search_vault" -> search(args["query"].orEmpty(), args["days"]?.toLongOrNull())
        else -> {
            val r = result.toolResults.firstOrNull()
            if (r == null) {
                McpCallResult("No result.")
            } else {
                // Display lines: USER rows verbatim; any other row becomes a marker (its title may be note text).
                val lines = r.lines.map { if (it.trusted) it.text else MARKER_NOTE }
                McpCallResult((listOf(r.summary) + lines.map { "- $it" }).joinToString("\n"))
            }
        }
    }

    private fun getItem(id: String): McpCallResult {
        val row = database.vaultFlowQueries.selectItemById(id).executeAsOneOrNull()?.takeIf { it.deleted == 0L }
            ?: return McpCallResult("No item with that id.", isError = true, status = "not_found")
        val caps = EventCodec.decodeCaps(row.caps)
        if (!CapSource.isTrustedOnly(caps)) return McpCallResult("id=${row.id}\n${marker(caps)}")
        return McpCallResult(
            buildList {
                add("id=${row.id}")
                add("kind=${row.kind} status=${row.status} priority=${row.priority}")
                add("title: ${row.title}")
                if (row.body.isNotBlank()) add("body: ${row.body.take(MAX_BODY)}")
                row.due_at?.let { add("due: " + IstTime.toLocalDateTime(it).toString().take(16) + " IST") }
                row.estimate_min?.let { add("estimate_min: $it") }
            }.joinToString("\n"),
        )
    }

    private suspend fun search(query: String, days: Long?): McpCallResult {
        val nowMs = clockNowMs()
        val since = days?.takeIf { it in 1L..3650L }?.let { nowMs - it * DAY_MS }
        val hits = retriever?.search(query, RetrievalCaller.skill("search_vault"), sinceMs = since)?.hits.orEmpty().take(MAX_HITS)
        if (hits.isNotEmpty()) {
            return McpCallResult(
                "Top ${hits.size}:\n" + hits.joinToString("\n") { h ->
                    if (CapSource.isTrustedOnly(h.caps)) "- id=${h.itemId} ${h.row.title}" + h.row.body.trim().replace('\n', ' ').take(SNIPPET).let { if (it.isEmpty()) "" else " — $it" }
                    else "- ${marker(h.caps)}"
                },
            )
        }
        // No retriever / nothing found: keyword scan over USER rows only (never matches inside untrusted text).
        val q = query.lowercase().split(' ', ',').filter { it.length >= 2 }
        val rows = database.vaultFlowQueries.selectActiveItems().executeAsList()
            .filter { CapSource.isTrustedOnly(EventCodec.decodeCaps(it.caps)) }
            .filter { r -> q.isEmpty() || q.any { w -> "${r.title} ${r.body}".lowercase().contains(w) } }
            .filter { r -> since == null || r.created_at >= since }
            .take(MAX_HITS)
        if (rows.isEmpty()) return McpCallResult("Nothing matching that in the vault.")
        return McpCallResult("Top ${rows.size}:\n" + rows.joinToString("\n") { "- id=${it.id} ${it.title}" })
    }

    private object NoReader : Reader {
        override suspend fun extract(input: TaggedValue<String>, schema: String): TaggedValue<Map<String, String>> =
            throw IllegalStateException("query_reader is not available over MCP")
    }

    companion object {
        const val MARKER_NOTE = "[from note]"
        const val MARKER_NOTIF = "[from notification]"
        private const val MAX_HITS = 5
        private const val MAX_BODY = 1_000
        private const val SNIPPET = 120
        private const val DAY_MS = 24L * 60L * 60L * 1000L

        fun marker(caps: Collection<CapSource>): String = if (caps.any { it.tag.startsWith("NOTIF:") }) MARKER_NOTIF else MARKER_NOTE
    }
}
