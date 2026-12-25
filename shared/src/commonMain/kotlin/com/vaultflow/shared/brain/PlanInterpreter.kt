package com.vaultflow.shared.brain

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.events.ReminderSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.kotlincrypto.hash.sha2.SHA256

interface Planner {
    val modelName: String
    suspend fun plan(request: String, context: List<ContextRow>): Plan
}

interface Reader {
    suspend fun extract(input: TaggedValue<String>, schema: String): TaggedValue<Map<String, String>>
}

class FakePlanner(
    private val planFactory: (request: String, context: List<ContextRow>) -> Plan,
    override val modelName: String = "fake-planner",
) : Planner {
    var lastSeenContext: List<ContextRow> = emptyList()
        private set

    override suspend fun plan(request: String, context: List<ContextRow>): Plan {
        lastSeenContext = context
        return planFactory(request, context)
    }
}

class FakeReader(
    private val extractFn: (input: TaggedValue<String>, schema: String) -> Map<String, String>,
) : Reader {
    override suspend fun extract(input: TaggedValue<String>, schema: String): TaggedValue<Map<String, String>> {
        val outputCaps = input.caps + CapSource.reader(schema)
        return TaggedValue(extractFn(input, schema), outputCaps)
    }
}

@Serializable
data class StepTrace(
    val stepId: String,
    val tool: String,
    val decision: String, // "allow" | "ask" | "deny" | "gate_reject" | "read"
    val risk: String,
    val caps: List<String>,
    val note: String = "",
)

data class AgentRunResult(
    val runId: Id,
    val outcome: String, // "completed" | "queued" | "denied" | "static_check_failed"
    val trace: List<StepTrace>,
    val committedItemIds: List<String>,
    val queuedActionIds: List<String>,
    val deniedCount: Int,
)

/**
 * Deterministic CaMeL Plan Interpreter (ARCHITECTURE §5, §6).
 * - Feeds ONLY `USER`-provenance rows to the privileged `Planner`.
 * - Runs `StaticPlanChecker` before executing any step.
 * - Resolves `$sN` / `$sN.field` references while conservatively propagating `CapSource` sets.
 * - Sends every effect step through: schema check → semantic validator → `CapabilityPolicy` → risk.
 * - Commits only `Allow` + `risk <= CREATE`; queues `Ask` in `action_queue` (48 h expiry, never
 *   auto-commit); records `Deny` as `ActionRejected` (zero state change).
 * - Records every execution in `agent_runs` via `EventStore.append()`.
 */
class PlanInterpreter(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
    private val deviceAffinity: String = "phone",
) {
    private val queries = database.vaultFlowQueries

    suspend fun run(
        request: String,
        planner: Planner,
        reader: Reader,
        skill: String = "general",
        skillVer: String = "1",
    ): AgentRunResult {
        val startMs = clockNowMs()
        val runId = Id.uuidv7(startMs)
        val inputHash = sha256Hex(request)

        // 1. Build USER-only planner context from real read model rows.
        val allRows = queries.selectActiveItems().executeAsList().map { row ->
            val text = if (row.body.isNotBlank()) "${row.title} ${row.body}" else row.title
            ContextRow(
                id = row.id,
                text = text,
                caps = EventCodec.decodeCaps(row.caps).toSet(),
            )
        }
        val trustedContext = PlannerContextBuilder.build(allRows)

        // 2. Call privileged planner (never sees untrusted rows).
        val plan = planner.plan(request, trustedContext)
        val planJson = EventCodec.json.encodeToString(plan)

        // 3. Static check (loop-free, branch-free, max 12 steps, valid refs).
        val staticErrors = StaticPlanChecker.check(plan)
        if (staticErrors.isNotEmpty()) {
            val trace = listOf(
                StepTrace("static", "StaticPlanChecker", "gate_reject", "HIGH", emptyList(), staticErrors.joinToString("; ")),
            )
            recordRun(runId, skill, skillVer, planner.modelName, inputHash, planJson, trace, "static_check_failed", startMs)
            return AgentRunResult(runId, "static_check_failed", trace, emptyList(), emptyList(), 0)
        }

        val stepOutputs = mutableMapOf<String, TaggedValue<Map<String, String>>>()
        val trace = mutableListOf<StepTrace>()
        val committedItems = mutableListOf<String>()
        val queuedActions = mutableListOf<String>()
        var deniedCount = 0

        for (step in plan.steps) {
            val tool = ToolRegistry.TOOLS.getValue(step.tool)
            val resolvedArgs = resolveArgs(step.args, stepOutputs)
            val mergedCaps = resolvedArgs.values.flatMap { it.caps }.toSet().ifEmpty { setOf(CapSource.USER) }

            when (tool.effect) {
                Effect.READ -> {
                    val output = executeRead(step, resolvedArgs, reader)
                    stepOutputs[step.id] = output
                    trace.add(
                        StepTrace(
                            step.id,
                            step.tool,
                            "read",
                            "NONE",
                            output.caps.map { it.tag }.sorted(),
                        ),
                    )
                }
                else -> {
                    // 4-stage gate pipeline: schema → semantic → CapabilityPolicy → risk
                    val gateError = validateSchemaAndSemantics(tool, resolvedArgs)
                    if (gateError != null) {
                        trace.add(StepTrace(step.id, step.tool, "gate_reject", "HIGH", mergedCaps.map { it.tag }.sorted(), gateError))
                        continue
                    }
                    val policyDecision = CapabilityPolicy.evaluate(tool, resolvedArgs)
                    val risk = classifyRisk(tool, resolvedArgs)

                    when (policyDecision) {
                        is PolicyDecision.Allow -> {
                            val createdId = commitEffect(tool, resolvedArgs, mergedCaps.toList())
                            if (createdId != null) {
                                committedItems.add(createdId)
                                stepOutputs[step.id] = TaggedValue(mapOf("id" to createdId), mergedCaps)
                            }
                            trace.add(StepTrace(step.id, step.tool, "allow", risk, mergedCaps.map { it.tag }.sorted()))
                        }
                        is PolicyDecision.Ask -> {
                            val actionId = Id.uuidv7(clockNowMs())
                            val argsJson = EventCodec.json.encodeToString(resolvedArgs.mapValues { it.value.value })
                            val diff = "${tool.name}(${resolvedArgs.entries.joinToString(",") { "${it.key}=${it.value.value}" }})"
                            eventStore.append(
                                commands = listOf(
                                    Command.QueueAction(
                                        actionId = actionId,
                                        runId = runId.value,
                                        planStep = step.id,
                                        tool = tool.name,
                                        argsJson = argsJson,
                                        diff = diff,
                                        risk = risk,
                                        expiresAt = clockNowMs() + APPROVAL_EXPIRY_MS,
                                        caps = mergedCaps.toList(),
                                    ),
                                ),
                                actor = Actor("skill:$skill@$skillVer"),
                            )
                            queuedActions.add(actionId.value)
                            trace.add(StepTrace(step.id, step.tool, "ask", risk, mergedCaps.map { it.tag }.sorted(), policyDecision.reason))
                        }
                        is PolicyDecision.Deny -> {
                            deniedCount++
                            eventStore.append(
                                commands = listOf(
                                    Command.RecordActionRejected(
                                        actionId = Id.uuidv7(clockNowMs()),
                                        reason = "${tool.name}: ${policyDecision.reason}",
                                        caps = mergedCaps.toList(),
                                    ),
                                ),
                                actor = Actor("skill:$skill@$skillVer"),
                            )
                            trace.add(StepTrace(step.id, step.tool, "deny", "CRITICAL", mergedCaps.map { it.tag }.sorted(), policyDecision.reason))
                        }
                    }
                }
            }
        }

        val outcome = when {
            deniedCount > 0 && committedItems.isEmpty() && queuedActions.isEmpty() -> "denied"
            queuedActions.isNotEmpty() -> "queued"
            else -> "completed"
        }
        recordRun(runId, skill, skillVer, planner.modelName, inputHash, planJson, trace, outcome, startMs)
        return AgentRunResult(runId, outcome, trace, committedItems, queuedActions, deniedCount)
    }

    suspend fun expireStaleActions(nowMs: Long = clockNowMs()): Int {
        val pending = queries.selectPendingActions().executeAsList()
        var expired = 0
        for (a in pending) {
            if (a.expires_at <= nowMs) {
                eventStore.append(
                    commands = listOf(Command.DecideAction(Id(a.id), "expired")),
                    actor = Actor.SYSTEM,
                )
                expired++
            }
        }
        return expired
    }

    private fun resolveArgs(
        rawArgs: Map<String, String>,
        stepOutputs: Map<String, TaggedValue<Map<String, String>>>,
    ): Map<String, TaggedValue<String>> = rawArgs.mapValues { (_, v) ->
        if (v.startsWith("$")) {
            val path = v.substring(1)
            val stepId = path.substringBefore(".")
            val field = if (path.contains(".")) path.substringAfter(".") else "value"
            val src = stepOutputs[stepId]
            if (src != null) {
                TaggedValue(src.value[field] ?: src.value["value"].orEmpty(), src.caps)
            } else {
                TaggedValue("", emptySet())
            }
        } else {
            TaggedValue(v, setOf(CapSource.USER))
        }
    }

    private suspend fun executeRead(
        step: PlanStep,
        args: Map<String, TaggedValue<String>>,
        reader: Reader,
    ): TaggedValue<Map<String, String>> = when (step.tool) {
        "search_vault" -> {
            val q = args["query"]?.value.orEmpty().lowercase()
            val matches = queries.selectActiveItems().executeAsList()
                .filter { q.isBlank() || it.title.lowercase().contains(q) || it.body.lowercase().contains(q) }
            val top = matches.firstOrNull()
            if (top != null) {
                val rowCaps = EventCodec.decodeCaps(top.caps).toSet()
                val text = if (top.body.isNotBlank()) "${top.title}\n${top.body}" else top.title
                TaggedValue(mapOf("top" to text, "id" to top.id, "title" to top.title), rowCaps)
            } else {
                TaggedValue(mapOf("top" to "", "id" to ""), setOf(CapSource.USER))
            }
        }
        "get_item" -> {
            val id = args["id"]?.value.orEmpty()
            val row = queries.selectItemById(id).executeAsOneOrNull()
            if (row != null) {
                val rowCaps = EventCodec.decodeCaps(row.caps).toSet()
                TaggedValue(mapOf("id" to row.id, "title" to row.title, "body" to row.body, "value" to row.id), rowCaps)
            } else {
                TaggedValue(emptyMap(), setOf(CapSource.USER))
            }
        }
        "query_reader" -> {
            val input = args["input"] ?: TaggedValue("", setOf(CapSource.USER))
            val schema = args["schema"]?.value ?: "Generic"
            reader.extract(input, schema)
        }
        else -> TaggedValue(emptyMap(), setOf(CapSource.USER))
    }

    private fun validateSchemaAndSemantics(
        tool: ToolSpec,
        args: Map<String, TaggedValue<String>>,
    ): String? = when (tool.name) {
        "create_item" -> if (args["title"]?.value.isNullOrBlank()) "missing title" else null
        "create_reminder" -> {
            val at = args["at"]?.value?.toLongOrNull()
            if (at == null || at <= 0L) "invalid reminder timestamp" else null
        }
        "archive_item", "update_item", "reschedule" -> {
            val target = args["id"]?.value ?: args["item"]?.value ?: args["itemId"]?.value
            if (target.isNullOrBlank()) "missing target id" else null
        }
        else -> null
    }

    private fun classifyRisk(tool: ToolSpec, args: Map<String, TaggedValue<String>>): String = when (tool.effect) {
        Effect.READ -> "NONE"
        Effect.CREATE -> if (args.values.any { it.hasUntrusted() }) "MEDIUM" else "LOW"
        Effect.MUTATE, Effect.DELETE -> if (args.values.any { it.hasUntrusted() }) "HIGH" else "MEDIUM"
        Effect.EXTERNAL, Effect.EXTERNAL_LOCAL -> "CRITICAL"
    }

    private suspend fun commitEffect(
        tool: ToolSpec,
        args: Map<String, TaggedValue<String>>,
        caps: List<CapSource>,
    ): String? {
        val nowMs = clockNowMs()
        return when (tool.name) {
            "create_item" -> {
                val itemId = Id.uuidv7(nowMs)
                eventStore.append(
                    commands = listOf(
                        Command.CreateItem(
                            itemId = itemId,
                            snapshot = ItemSnapshot(
                                kind = args["kind"]?.value ?: "task",
                                title = args["title"]?.value.orEmpty(),
                                body = args["body"]?.value.orEmpty(),
                            ),
                            caps = caps,
                        ),
                    ),
                    actor = Actor("brain:interpreter"),
                )
                itemId.value
            }
            "create_reminder" -> {
                val remId = Id.uuidv7(nowMs)
                val at = args["at"]?.value?.toLongOrNull() ?: return null
                eventStore.append(
                    commands = listOf(
                        Command.ScheduleReminder(
                            reminderId = remId,
                            snapshot = ReminderSnapshot(
                                itemId = args["item"]?.value,
                                fireAt = at,
                                deviceAffinity = deviceAffinity,
                            ),
                            caps = caps,
                        ),
                    ),
                    actor = Actor("brain:interpreter"),
                )
                remId.value
            }
            else -> null
        }
    }

    private suspend fun recordRun(
        runId: Id,
        skill: String,
        skillVer: String,
        model: String,
        inputHash: String,
        planJson: String,
        trace: List<StepTrace>,
        outcome: String,
        startMs: Long,
    ) {
        val latency = (clockNowMs() - startMs).coerceAtLeast(0L)
        eventStore.append(
            commands = listOf(
                Command.RecordAgentRun(
                    runId = runId,
                    skill = skill,
                    skillVer = skillVer,
                    model = model,
                    inputHash = inputHash,
                    planJson = planJson,
                    traceJson = EventCodec.json.encodeToString(trace),
                    outcome = outcome,
                    latencyMs = latency,
                ),
            ),
            actor = Actor("brain:interpreter"),
        )
    }

    private fun sha256Hex(text: String): String {
        val digest = SHA256().digest(text.encodeToByteArray())
        val hex = "0123456789abcdef"
        return buildString(digest.size * 2) {
            for (b in digest) {
                val v = b.toInt() and 0xFF
                append(hex[v ushr 4])
                append(hex[v and 0x0F])
            }
        }
    }

    companion object {
        const val APPROVAL_EXPIRY_MS: Long = 48L * 60L * 60L * 1000L
    }
}
