package com.vaultflow.shared.brain

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Action_queue
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.BrainToolCommand
import com.vaultflow.shared.store.PlanDraftService
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/** A queued action as shown on an approval card (computed live from the read model). */
data class PendingApproval(
    val actionId: String,
    val runId: String,
    val planStep: String,
    val tool: String,
    val risk: String,
    val sources: List<String>,
    /** Policy reason recorded in the run trace for this step. */
    val why: String,
    val args: Map<String, String>,
    val before: List<String>,
    val after: List<String>,
    /** Non-null when the action can no longer be applied as-is (e.g. target deleted). */
    val previewError: String?,
    val createdAt: Long,
    val expiresAt: Long,
)

sealed interface ApprovalOutcome {
    data class Committed(
        val sagaId: String,
        val eventIds: List<String>,
        val reminders: List<Pair<String, Long>>,
        /** Slice 8d: EXTERNAL-local actions that ran (allowlisted id → exit code only). Not undoable. */
        val externalRuns: List<Pair<String, ExternalRunResult>> = emptyList(),
    ) : ApprovalOutcome
    data class Refused(val code: String) : ApprovalOutcome
    data class Failed(val sagaId: String, val code: String, val compensated: Int) : ApprovalOutcome
}

data class UndoSagaResult(val undone: Int, val conflicts: Int, val refused: Int)

/**
 * ARCHITECTURE §6 approval flow over the existing 8b `action_queue`:
 * - Approve → [SagaExecutor] (events share `saga_id`, compensation on failure) → `ActionDecided(approved)`.
 * - Edit → modified args (edited values are USER provenance) → re-run gates → commit → `ActionDecided(edited)`.
 * - Reject → `ActionRejected` + `ActionDecided(rejected)`.
 * - Expired (> 48 h) → `ActionDecided(expired)`; never auto-committed, approve is refused.
 * Every committed event is Undoable and can be undone as a saga via [undoSaga].
 *
 * Audit 2026-12-26 #6 (single decision): approve / approve-run / edit / reject run under one [decisionLock] and read
 * the action's status INSIDE it, so the `needs_approval → decided` transition is a compare-and-set: a double click,
 * or Approve racing "Approve all in run", commits once and the loser is refused (`already_<status>`). The final
 * `ActionDecided` is written only for rows still `needs_approval`, so a saga result never overwrites another
 * decision (e.g. one synced from the other device meanwhile). A persisted "approving" state was not used: a crash
 * mid-saga would strand the card forever; the lock gives the same guarantee within the one process that decides.
 */
class ApprovalService(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
    deviceAffinity: String = "phone",
    /** Slice 8d: `propose_plan` previews / approvals. */
    planDrafts: PlanDraftService? = null,
    /** Slice 8d: EXTERNAL-local allowlist + process runner (Desk); [NoExternalActions] elsewhere. */
    private val external: ExternalActions = NoExternalActions,
) {
    private val queries = database.vaultFlowQueries
    private val brainQueries = database.brainQueries
    private val builder = ToolCommandBuilder(queries, deviceAffinity, planDrafts = planDrafts, external = external)
    private val saga = SagaExecutor(eventStore)
    private val argsSerializer = MapSerializer(String.serializer(), String.serializer())
    private val decisionLock = Mutex()

    fun pending(nowMs: Long = clockNowMs()): List<PendingApproval> {
        val traces = mutableMapOf<String, List<StepTrace>>()
        return queries.selectPendingActions().executeAsList().filter { it.expires_at > nowMs }.map { row ->
            val args = decodeArgs(row.args)
            val caps = EventCodec.decodeCaps(row.caps)
            val preview = builder.build(row.tool, args, caps, nowMs, if (caps.any { !it.isUser }) args.keys else emptySet())
            val trace = traces.getOrPut(row.run_id) { decodeTrace(row.run_id) }
            PendingApproval(
                actionId = row.id,
                runId = row.run_id,
                planStep = row.plan_step,
                tool = row.tool,
                risk = row.risk,
                sources = caps.map { it.tag },
                why = trace.firstOrNull { it.stepId == row.plan_step }?.note.orEmpty(),
                args = args,
                before = (preview as? EffectBuild.Ready)?.before.orEmpty(),
                after = (preview as? EffectBuild.Ready)?.after.orEmpty(),
                previewError = (preview as? EffectBuild.Invalid)?.code,
                createdAt = row.created_at,
                expiresAt = row.expires_at,
            )
        }
    }

    suspend fun approve(actionId: String): ApprovalOutcome = decisionLock.withLock {
        val row = queries.selectActionQueueById(actionId).executeAsOneOrNull() ?: return@withLock ApprovalOutcome.Refused("not_found")
        commit(listOf(row), sagaId = Id(row.id), edits = emptyMap())
    }

    /** Approves every pending action of one run as ONE saga (all or nothing). */
    suspend fun approveRun(runId: String): ApprovalOutcome = decisionLock.withLock {
        val rows = brainQueries.selectPendingActionsForRun(runId).executeAsList()
        if (rows.isEmpty()) return@withLock ApprovalOutcome.Refused("nothing_pending")
        commit(rows, sagaId = Id("approve:$runId"), edits = emptyMap())
    }

    suspend fun editAndApprove(actionId: String, edits: Map<String, String>): ApprovalOutcome = decisionLock.withLock {
        val row = queries.selectActionQueueById(actionId).executeAsOneOrNull() ?: return@withLock ApprovalOutcome.Refused("not_found")
        commit(listOf(row), sagaId = Id(row.id), edits = mapOf(row.id to edits))
    }

    suspend fun reject(actionId: String): ApprovalOutcome = decisionLock.withLock { rejectLocked(actionId) }

    private suspend fun rejectLocked(actionId: String): ApprovalOutcome {
        val row = queries.selectActionQueueById(actionId).executeAsOneOrNull() ?: return ApprovalOutcome.Refused("not_found")
        if (row.status != STATUS_PENDING) return ApprovalOutcome.Refused("already_${row.status}")
        val caps = EventCodec.decodeCaps(row.caps)
        eventStore.append(
            listOf(
                Command.RecordActionRejected(Id(row.id), "${row.tool}: user_rejected", caps),
                Command.DecideAction(Id(row.id), "rejected"),
            ),
            Actor.USER,
        )
        return ApprovalOutcome.Committed(sagaId = row.id, eventIds = emptyList(), reminders = emptyList())
    }

    /** Undoes every not-yet-undone original event of [sagaId], newest first. */
    suspend fun undoSaga(sagaId: String): UndoSagaResult {
        val ids = brainQueries.selectUndoableSagaEvents(sagaId).executeAsList()
        var undone = 0
        var conflicts = 0
        var refused = 0
        for (id in ids) {
            when (eventStore.append(listOf(Command.Undo(Id(id))), Actor.USER).single()) {
                is AppendOutcome.Applied -> undone++
                is AppendOutcome.Conflict -> conflicts++
                is AppendOutcome.Refused -> refused++
            }
        }
        return UndoSagaResult(undone, conflicts, refused)
    }

    private suspend fun commit(rows: List<Action_queue>, sagaId: Id, edits: Map<String, Map<String, String>>): ApprovalOutcome {
        val nowMs = clockNowMs()
        for (row in rows) {
            if (row.status != STATUS_PENDING) return ApprovalOutcome.Refused("already_${row.status}")
            if (row.expires_at <= nowMs) {
                eventStore.append(listOf(Command.DecideAction(Id(row.id), "expired")), Actor.SYSTEM)
                return ApprovalOutcome.Refused("expired")
            }
        }
        // Re-run the capability policy with (possibly edited) args. Ask is satisfied by this human
        // decision; Deny can never be overridden.
        val prepared = rows.map { row ->
            val rowCaps = EventCodec.decodeCaps(row.caps).toSet()
            val rowEdits = edits[row.id].orEmpty()
            val tagged = (decodeArgs(row.args) + rowEdits).mapValues { (k, v) ->
                TaggedValue(v, if (k in rowEdits) setOf(CapSource.USER) else rowCaps)
            }
            val spec = ToolRegistry.TOOLS[row.tool] ?: return ApprovalOutcome.Refused("unknown_tool")
            // Slice 8d: EXTERNAL-local is re-checked against the CURRENT user allowlist (an id removed from the
            // Desk settings after queueing can no longer run).
            val allowlist = if (spec.effect == Effect.EXTERNAL_LOCAL) external.allowlist(spec.name) else ToolRegistry.ALLOWLISTED_SCRIPTS
            val decision = CapabilityPolicy.evaluate(spec, tagged, allowlist)
            if (decision is PolicyDecision.Deny) return ApprovalOutcome.Refused("denied:${decision.reason}")
            Triple(row, tagged, rowEdits.isNotEmpty())
        }
        val (externalRows, eventRows) = prepared.partition { ToolRegistry.TOOLS[it.first.tool]?.effect == Effect.EXTERNAL_LOCAL }
        val externalEntries = externalRows.map { (row, tagged, edited) ->
            val id = tagged["id"]?.value ?: tagged["scriptId"]?.value ?: tagged["script"]?.value ?: tagged["workspace"]?.value
            val entry = id?.let { external.entry(row.tool, it) } ?: return ApprovalOutcome.Refused("denied:not_allowlisted")
            Triple(row, entry, edited)
        }
        val committed = if (eventRows.isEmpty()) {
            ApprovalOutcome.Committed(sagaId.value, emptyList(), emptyList())
        } else {
            commitEvents(eventRows, sagaId)
        }
        if (committed !is ApprovalOutcome.Committed || externalEntries.isEmpty()) return committed
        // At-most-once: the decision is recorded BEFORE the process starts, so a second approve is refused.
        val runs = mutableListOf<Pair<String, ExternalRunResult>>()
        for ((row, entry, edited) in externalEntries) {
            if (!stillPending(row.id)) continue // decided elsewhere meanwhile: never run twice
            eventStore.append(listOf(Command.DecideAction(Id(row.id), if (edited) "edited" else "approved")), Actor.USER)
            val r = external.run(entry)
            eventStore.append(
                listOf(BrainToolCommand.RecordExternalRun(Id(row.id), row.tool, entry.id, r.exitCode, r.timedOut, r.durationMs)),
                Actor.USER,
            )
            runs += entry.id to r
        }
        return committed.copy(externalRuns = runs)
    }

    private suspend fun commitEvents(
        prepared: List<Triple<Action_queue, Map<String, TaggedValue<String>>, Boolean>>,
        sagaId: Id,
    ): ApprovalOutcome {
        val steps = prepared.map { (row, tagged, _) ->
            SagaStep(row.plan_step) {
                val caps = tagged.values.flatMap { it.caps }.distinct().sorted().ifEmpty { listOf(CapSource.USER) }
                builder.build(row.tool, tagged.mapValues { it.value.value }, caps, clockNowMs(), tagged.filterValues { it.hasUntrusted() }.keys)
            }
        }
        return when (val result = saga.run(sagaId, Actor.USER, steps)) {
            is SagaResult.Completed -> {
                val decisions = prepared.filter { (row, _, _) -> stillPending(row.id) }
                    .map { (row, _, edited) -> Command.DecideAction(Id(row.id), if (edited) "edited" else "approved") }
                if (decisions.isNotEmpty()) eventStore.append(decisions, Actor.USER)
                ApprovalOutcome.Committed(sagaId.value, result.eventIds, result.reminders)
            }
            is SagaResult.Failed -> {
                val decisions = prepared.filter { (row, _, _) -> stillPending(row.id) }.map { (row, _, _) -> Command.DecideAction(Id(row.id), "failed") }
                if (decisions.isNotEmpty()) eventStore.append(decisions, Actor.USER)
                ApprovalOutcome.Failed(sagaId.value, "${result.failedStep}:${result.code}", result.compensatedEventIds.size)
            }
        }
    }

    private fun stillPending(actionId: String): Boolean =
        queries.selectActionQueueById(actionId).executeAsOneOrNull()?.status == STATUS_PENDING

    private fun decodeArgs(json: String): Map<String, String> =
        runCatching { EventCodec.json.decodeFromString(argsSerializer, json) }.getOrDefault(emptyMap())

    private fun decodeTrace(runId: String): List<StepTrace> {
        val raw = brainQueries.selectAgentRunById(runId).executeAsOneOrNull()?.trace ?: return emptyList()
        return runCatching { EventCodec.json.decodeFromString(ListSerializer(StepTrace.serializer()), raw) }.getOrDefault(emptyList())
    }

    companion object {
        const val STATUS_PENDING = "needs_approval"
    }
}
