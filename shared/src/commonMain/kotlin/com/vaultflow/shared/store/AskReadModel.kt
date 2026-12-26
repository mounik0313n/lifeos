package com.vaultflow.shared.store

import com.vaultflow.shared.brain.AgentRunResult
import com.vaultflow.shared.brain.ApprovalService
import com.vaultflow.shared.brain.BrainGuardrails
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.brain.Plan
import com.vaultflow.shared.brain.StepTrace
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.ui.ApprovalCardUi
import com.vaultflow.shared.ui.AskMessages
import com.vaultflow.shared.ui.AskResultUi
import com.vaultflow.shared.ui.AskRunUi
import com.vaultflow.shared.ui.AskStepUi
import kotlinx.serialization.builtins.ListSerializer

/**
 * Read-side for the Ask tab: approval cards (live previews), and `agent_runs` history with a
 * structured trace. Arg VALUES are never shown in the trace, only their shape.
 */
class AskReadModel(
    private val database: VaultFlowDatabase,
    private val approvals: ApprovalService,
) {
    private val brainQueries = database.brainQueries

    fun approvalCards(nowMs: Long): List<ApprovalCardUi> = approvals.pending(nowMs).map {
        ApprovalCardUi(
            actionId = it.actionId,
            runId = it.runId,
            planStep = it.planStep,
            tool = it.tool,
            risk = it.risk,
            sources = it.sources,
            why = it.why,
            before = it.before,
            after = it.after,
            args = it.args,
            previewError = it.previewError,
            expiresAt = it.expiresAt,
        )
    }

    fun history(limit: Long = HISTORY_LIMIT): List<AskRunUi> =
        brainQueries.selectRecentAgentRuns(limit).executeAsList().map { r ->
            val plan = decodePlan(r.plan)
            AskRunUi(
                runId = r.id,
                at = r.at,
                outcome = r.outcome,
                model = r.model,
                latencyMs = r.latency_ms,
                steps = steps(decodeTrace(r.trace), plan),
                canUndo = canUndo(r.id),
                // The owner's own words (device-local, USER provenance only) and the display-only reply.
                question = database.selfUpdateQueries.selectAgentRequest(r.input_hash).executeAsOneOrNull()
                    ?.takeIf { it.caps == USER_CAPS }?.request,
                reply = plan?.reply?.takeIf { it.isNotBlank() }?.let(BrainGuardrails::redact),
            )
        }

    fun result(res: AgentRunResult, planJson: String?, question: String? = null): AskResultUi = AskResultUi(
        runId = res.runId.value,
        outcome = res.outcome,
        reply = res.reply,
        failure = res.failure,
        latencyMs = res.latencyMs,
        steps = steps(res.trace, planJson?.let(::decodePlan)),
        canUndo = canUndo(res.runId.value),
        // Slice 8d: deterministic READ results (display only).
        facts = res.toolResults.map { r ->
            com.vaultflow.shared.ui.AskFactUi(r.tool, r.summary, r.lines.map { com.vaultflow.shared.ui.AskFactLineUi(it.text, it.trusted) })
        },
        draftIds = res.draftIds,
        question = question,
    )

    fun planJsonOf(runId: String): String? = brainQueries.selectAgentRunById(runId).executeAsOneOrNull()?.plan

    fun canUndo(sagaId: String): Boolean = brainQueries.selectUndoableSagaEvents(sagaId).executeAsList().isNotEmpty()

    private fun steps(trace: List<StepTrace>, plan: Plan?): List<AskStepUi> {
        val shapes = plan?.steps?.associate { s -> s.id to argShape(s.args) }.orEmpty()
        return trace.map { t ->
            AskStepUi(
                stepId = t.stepId,
                tool = t.tool,
                outcome = AskMessages.outcomeLabel(t.decision),
                risk = t.risk,
                sources = t.caps,
                note = t.note,
                argShape = shapes[t.stepId].orEmpty(),
            )
        }
    }

    private fun decodeTrace(raw: String): List<StepTrace> =
        runCatching { EventCodec.json.decodeFromString(ListSerializer(StepTrace.serializer()), raw) }.getOrDefault(emptyList())

    private fun decodePlan(raw: String): Plan? =
        runCatching { EventCodec.json.decodeFromString(Plan.serializer(), raw) }.getOrNull()

    companion object {
        const val HISTORY_LIMIT = 20L
        private val USER_CAPS = EventCodec.encodeCaps(listOf(CapSource.USER))

        /** `title=text(12), item=ref(s1.id)` — shape only, never the value. */
        fun argShape(args: Map<String, String>): String = args.entries.joinToString(", ") { (k, v) ->
            if (v.startsWith("$")) "$k=ref(${v.substring(1).take(24)})" else "$k=text(${v.length})"
        }
    }
}
