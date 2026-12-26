package com.vaultflow.shared.brain

import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.STATUS_ACTIVE
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.retrieval.HybridRetriever
import com.vaultflow.shared.retrieval.RetrievalCaller
import com.vaultflow.shared.store.AppendOutcome
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.EventStore
import com.vaultflow.shared.store.PlanDraftService
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import org.kotlincrypto.hash.sha2.SHA256

interface Planner {
    val modelName: String

    /** Returns a plan or throws [PlannerFailure] (no state change). */
    suspend fun plan(request: String, context: List<ContextRow>): Plan
}

interface Reader {
    suspend fun extract(input: TaggedValue<String>, schema: String): TaggedValue<Map<String, String>>
}

/** Test boundary fake. App composition roots never use it (brain offline = explicit failure). */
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
    val decision: String, // "allow" | "ask" | "deny" | "gate_reject" | "read" | "planner_failed"
    val risk: String,
    val caps: List<String>,
    val note: String = "",
    /** Event ids appended by an auto-committed step (undo targets). */
    val eventIds: List<String> = emptyList(),
)

data class AgentRunResult(
    val runId: Id,
    /** "completed" | "queued" | "denied" | "static_check_failed" | "planner_unavailable" | "planner_failed" */
    val outcome: String,
    val trace: List<StepTrace>,
    val committedItemIds: List<String>,
    val queuedActionIds: List<String>,
    val deniedCount: Int,
    /** Companion reply (display-only, never executed). */
    val reply: String? = null,
    /** Planner failure code when outcome is planner_unavailable / planner_failed. */
    val failure: String? = null,
    val latencyMs: Long = 0L,
    /** Reminders auto-committed by this run (id → fireAt) so the platform can arm OS alarms. */
    val scheduledReminders: List<Pair<String, Long>> = emptyList(),
    /** Slice 8d: deterministic READ results shown under the reply (never fed back to the planner). */
    val toolResults: List<ToolResult> = emptyList(),
    /** Slice 8d: `ask_user` question that ended the run (outcome `asked_user`). */
    val question: AskQuestion? = null,
    /** Slice 8d: plan drafts created by `propose_plan`. */
    val draftIds: List<String> = emptyList(),
    /** QA fix: the planner's own (pre-gate) reply; [reply] is the templated, outcome-true version shown to the owner. */
    val plannerReply: String? = null,
) {
    val plannerUnavailable: Boolean get() = outcome == OUTCOME_PLANNER_UNAVAILABLE

    companion object {
        const val OUTCOME_PLANNER_UNAVAILABLE = "planner_unavailable"
        const val OUTCOME_PLANNER_FAILED = "planner_failed"
        const val OUTCOME_ASKED_USER = "asked_user"
    }
}

/**
 * Owner decision 2026-12-26 (local MCP server): per-run options for an UNTRUSTED external actor. Defaults = the
 * normal owner/LLM path. [approvalForAll] turns every effect `Allow` into `Ask` (even CREATE), [actor] is recorded
 * on the queued / rejected actions, and [checkTargets] = false skips the request-text target matcher (an MCP call
 * names its target id explicitly; the owner sees the before/after diff on the approval card).
 */
data class RunOptions(
    val actor: Actor? = null,
    val approvalForAll: Boolean = false,
    val approvalReason: String = "owner approval required",
    val checkTargets: Boolean = true,
)

/** Slice 8d `ask_user`: a USER-provenance question (and ≤ 4 options) that ends the run. */
data class AskQuestion(val runId: String, val request: String, val question: String, val options: List<String>)

/**
 * Deterministic CaMeL Plan Interpreter (ARCHITECTURE §5, §6).
 * - Feeds ONLY `USER`-provenance rows (items + today's plan blocks) to the privileged `Planner`.
 * - A [PlannerFailure] is recorded as a failed run with zero state change besides `agent_runs`.
 * - Runs `StaticPlanChecker` before executing any step.
 * - Resolves `$sN` / `$sN.field` references while conservatively propagating `CapSource` sets.
 *   The plan's `reply` is never resolved or executed.
 * - Sends every effect step through: schema/semantic validation ([ToolCommandBuilder]) →
 *   `CapabilityPolicy` → risk.
 * - Commits only `Allow` (events share `saga_id = runId`, so a run can be undone as a unit);
 *   queues `Ask` in `action_queue` (48 h expiry, never auto-commit); records `Deny` as
 *   `ActionRejected` (zero state change).
 * - Records every execution in `agent_runs` via `EventStore.append()`.
 */
class PlanInterpreter(
    private val database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
    private val deviceAffinity: String = "phone",
    /** Slice 9a hybrid retrieval for `search_vault`. Null = legacy keyword scan only. */
    private val retriever: HybridRetriever? = null,
    /** Slice 8d: `propose_plan` executor (null = propose_plan is gate-rejected as unavailable). */
    planDrafts: PlanDraftService? = null,
    /** Slice 8d: Desk EXTERNAL-local allowlist ([NoExternalActions] on Android: every id is denied). */
    private val external: ExternalActions = NoExternalActions,
) {
    private val queries = database.vaultFlowQueries
    private val goalsQueries = database.goalsQueries
    private val builder = ToolCommandBuilder(queries, deviceAffinity, planDrafts = planDrafts, external = external)
    private val readTools = DayReadTools(database, clockNowMs)

    /** USER-only planner context from the real read models. */
    fun plannerContext(nowMs: Long = clockNowMs()): List<ContextRow> {
        // §12 governance: health / money / intimate items never reach the Planner (health rows come only via the consent-gated HealthPlannerContext).
        val itemRows = queries.selectActiveItems().executeAsList().filter { it.sensitivity == "normal" }
        val itemCaps = itemRows.associate { it.id to EventCodec.decodeCaps(it.caps).toSet() }
        val items = itemRows.map { row ->
            val text = if (row.body.isNotBlank()) "${row.title} ${row.body}" else row.title
            val detail = buildList {
                row.due_at?.let { add("due " + PlannerPromptBuilder.isoMinute(IstTime.toLocalDateTime(it)) + " (" + FriendlyTime.relative(it, nowMs) + ")") }
                if (row.status != "open") add(row.status)
            }.joinToString(", ")
            ContextRow(id = row.id, text = text, caps = itemCaps.getValue(row.id), kind = row.kind, detail = detail)
        }
        // Slice 5a read models: goals / projects / habits (each row carries its own caps).
        val goals = goalsQueries.selectVisibleGoals().executeAsList().filter { it.status == STATUS_ACTIVE }.map { g ->
            // QA #16: "health, workouts, 12, month" read as a "12-month plan"; spell the target out.
            val target = listOf(g.target, g.metric).filter { it.isNotBlank() }.joinToString(" ")
            val detail = listOfNotNull(
                g.area.takeIf { it.isNotBlank() },
                target.takeIf { it.isNotBlank() }?.let { t -> "target $t" + (g.period.takeIf { it.isNotBlank() }?.let { " per $it" } ?: "") },
            ).joinToString(", ")
            ContextRow(id = g.id, text = g.title, caps = EventCodec.decodeCaps(g.caps).toSet(), kind = "goal", detail = detail)
        }
        val projects = goalsQueries.selectVisibleProjects().executeAsList().filter { it.status == STATUS_ACTIVE }.map { p ->
            val detail = buildList {
                p.goal_id?.let { add("goal=$it") }
                if (p.area.isNotBlank()) add(p.area)
                p.deadline?.let { add("deadline " + PlannerPromptBuilder.isoMinute(IstTime.toLocalDateTime(it))) }
            }.joinToString(", ")
            ContextRow(id = p.id, text = p.title, caps = EventCodec.decodeCaps(p.caps).toSet(), kind = "project", detail = detail)
        }
        val day = DayPlanService.istDay(nowMs)
        val habitRows = goalsQueries.selectVisibleHabits().executeAsList().filter { it.status == STATUS_ACTIVE }
        val doneToday = goalsQueries.selectHabitIdsDoneOnDay(day).executeAsList().toSet()
        val habitCaps = habitRows.associate { it.id to EventCodec.decodeCaps(it.caps).toSet() }
        val habits = habitRows.map { h ->
            val detail = listOf(h.schedule, h.target, "${h.duration_min} min", if (h.id in doneToday) "done today" else "")
                .filter { it.isNotBlank() }.joinToString(", ")
            ContextRow(id = h.id, text = h.title, caps = habitCaps.getValue(h.id), kind = "habit", detail = detail)
        }
        // Today's plan: blocks store ids only (no titles), so the title AND the caps come from the
        // source item / habit row. A block whose source is unknown is dropped (provenance unknown).
        val itemTitles = itemRows.associate { it.id to it.title }
        val habitTitles = habitRows.associate { it.id to it.title }
        val blocks = queries.selectActivePlanBlocksForDay(day).executeAsList().mapNotNull { b ->
            val src = b.item_id ?: return@mapNotNull null
            val isHabit = b.kind == DayPlanService.KIND_HABIT
            val caps = (if (isHabit) habitCaps[src] else itemCaps[src]) ?: return@mapNotNull null
            val title = (if (isHabit) habitTitles[src] else itemTitles[src]) ?: return@mapNotNull null
            val slot = "${hhmm(b.start_at)}-${hhmm(b.end_at)}" + if (b.locked == 1L) " (locked)" else ""
            ContextRow(id = b.id, text = title, caps = caps, kind = PlannerPromptBuilder.KIND_PLAN_BLOCK, detail = slot)
        }
        val memory = com.vaultflow.shared.memory.MemoryContextRows.rows(database, nowMs) // Slice 9b (USER-only filter below)
        val health = com.vaultflow.shared.health.HealthPlannerContext.rows(database) // empty unless the owner consented (§12)
        return PlannerContextBuilder.build(items + goals + projects + habits + blocks + memory + health)
    }

    suspend fun run(
        rawRequest: String,
        planner: Planner,
        reader: Reader,
        skill: String = "general",
        skillVer: String = "1",
        options: RunOptions = RunOptions(),
    ): AgentRunResult {
        val queueActor = options.actor ?: Actor("skill:$skill@$skillVer")
        // Overnight round guardrail: OTP / PIN / card / Aadhaar-like numbers never reach the planner, a reply or a card.
        val request = BrainGuardrails.redact(rawRequest)
        val startMs = clockNowMs()
        val runId = Id.uuidv7(startMs)
        val inputHash = sha256Hex(request)

        // Wave 2: a mass-destructive request is refused before any model call (QA #30 burned a 6 s planner timeout).
        // Refusing writes nothing, so acting on the owner's own words here is safe.
        if (BrainGuardrails.isMassDestructive(request)) {
            val trace = listOf(StepTrace("guard", "mass_destructive", "deny", "HIGH", emptyList(), "mass destructive request"))
            val latency = recordRun(runId, skill, skillVer, "guard", inputHash, "{}", trace, BrainGuardrails.OUTCOME_MASS_REFUSED, startMs)
            return AgentRunResult(
                runId, BrainGuardrails.OUTCOME_MASS_REFUSED, trace, emptyList(), emptyList(), 0,
                latencyMs = latency, reply = BrainGuardrails.MASS_DESTRUCTIVE_REPLY,
            )
        }

        // 1. Build USER-only planner context from real read model rows.
        val trustedContext = plannerContext(startMs)

        // 2. Call privileged planner (never sees untrusted rows). Failure = safe, recorded.
        val plannedRaw = try {
            planner.plan(request, trustedContext)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val code = (e as? PlannerFailure)?.code ?: "error:${e::class.simpleName}"
            val outcome = if ((e as? PlannerFailure)?.isUnavailable == true) {
                AgentRunResult.OUTCOME_PLANNER_UNAVAILABLE
            } else {
                AgentRunResult.OUTCOME_PLANNER_FAILED
            }
            val trace = listOf(StepTrace("planner", planner.modelName, "planner_failed", "NONE", emptyList(), code))
            val latency = recordRun(runId, skill, skillVer, planner.modelName, inputHash, "{}", trace, outcome, startMs)
            return AgentRunResult(
                runId, outcome, trace, emptyList(), emptyList(), 0, failure = code, latencyMs = latency,
                reply = when {
                    outcome != AgentRunResult.OUTCOME_PLANNER_FAILED -> null
                    code == "timeout" -> ReplyComposer.PLAN_TIMEOUT_REPLY
                    else -> ReplyComposer.PLAN_FAILED_REPLY
                },
            )
        }
        // Medical reply guardrail (2026-12-26): a dose / dosage-change / diagnosis reply is replaced before it is stored
        // or shown; only the code goes into the trace (the blocked text is never recorded).
        val medicalCode = BrainGuardrails.medicalReplyCode(request, plannedRaw.reply)
        val plan = if (medicalCode != null) plannedRaw.copy(reply = BrainGuardrails.MEDICAL_SAFE_REPLY) else plannedRaw
        val planJson = EventCodec.json.encodeToString(plan)

        // 3. Static check (loop-free, branch-free, max 12 steps, valid refs, reply length).
        val staticErrors = StaticPlanChecker.check(plan, skill)
        if (staticErrors.isNotEmpty()) {
            val trace = listOf(
                StepTrace("static", "StaticPlanChecker", "gate_reject", "HIGH", emptyList(), staticErrors.joinToString("; ")),
            )
            val latency = recordRun(runId, skill, skillVer, planner.modelName, inputHash, planJson, trace, "static_check_failed", startMs)
            return AgentRunResult(runId, "static_check_failed", trace, emptyList(), emptyList(), 0, latencyMs = latency, reply = ReplyComposer.PLAN_FAILED_REPLY)
        }

        // Overnight round guardrail: "delete everything" / "sab hata do" / "anni delete cheyyi" never queues a mass action.
        if (BrainGuardrails.refusesPlan(request, plan)) {
            val trace = listOf(StepTrace("guard", "mass_destructive", "deny", "HIGH", emptyList(), "mass destructive request"))
            val latency = recordRun(runId, skill, skillVer, planner.modelName, inputHash, planJson, trace, BrainGuardrails.OUTCOME_MASS_REFUSED, startMs)
            return AgentRunResult(
                runId, BrainGuardrails.OUTCOME_MASS_REFUSED, trace, emptyList(), emptyList(), 0,
                latencyMs = latency, reply = BrainGuardrails.MASS_DESTRUCTIVE_REPLY, plannerReply = plan.reply?.let(BrainGuardrails::redact),
            )
        }

        val stepOutputs = mutableMapOf<String, TaggedValue<Map<String, String>>>()
        val trace = mutableListOf<StepTrace>()
        if (medicalCode != null) trace.add(StepTrace("guard", "medical_reply", "read", "NONE", emptyList(), medicalCode))
        val committedItems = mutableListOf<String>()
        val queuedActions = mutableListOf<String>()
        val reminders = mutableListOf<Pair<String, Long>>()
        val toolResults = mutableListOf<ToolResult>()
        val draftIds = mutableListOf<String>()
        var question: AskQuestion? = null
        var deniedCount = 0
        val outcomes = mutableListOf<StepOutcome>()
        var untrustedSeen = false

        for (step in plan.steps) {
            val tool = ToolRegistry.TOOLS.getValue(step.tool)
            var resolvedArgs = when (val r = resolveArgs(step.args, stepOutputs)) {
                is Resolved.Ok -> r.args
                is Resolved.Unresolved -> {
                    trace.add(StepTrace(step.id, step.tool, "gate_reject", "HIGH", emptyList(), "unresolved reference ${r.ref}"))
                    if (ToolRegistry.TOOLS[step.tool]?.effect != Effect.READ) outcomes += StepOutcome(step.tool, "gate_reject", code = "unresolved reference")
                    continue
                }
            }
            val mergedCaps = resolvedArgs.values.flatMap { it.caps }.toSet().ifEmpty { setOf(CapSource.USER) }
            val capTags = mergedCaps.map { it.tag }.sorted()
            if (ReplyComposer.untrusted(mergedCaps)) untrustedSeen = true

            if (step.tool == "ask_user") {
                // Slice 8d: the question is shown verbatim to the owner, so it must be USER provenance only
                // (a NOTE / Reader-derived question could phish the owner). Static check: it is the last step.
                val q = resolvedArgs["question"]
                val opts = resolvedArgs["options"]
                if (q == null || !q.isTrustedOnly() || (opts != null && !opts.isTrustedOnly())) {
                    trace.add(StepTrace(step.id, step.tool, "gate_reject", "HIGH", capTags, "ask_user text must be USER provenance"))
                    continue
                }
                val options = opts?.value.orEmpty().split('|').map { it.trim().take(MAX_OPTION_CHARS) }
                    .filter { it.isNotEmpty() }.distinct().take(MAX_OPTIONS)
                question = AskQuestion(runId.value, request.take(MAX_REQUEST_CHARS), q.value.trim().take(MAX_QUESTION_CHARS), options)
                trace.add(StepTrace(step.id, step.tool, "read", "NONE", capTags, "asked_user"))
                break
            }

            if (tool.effect == Effect.READ) {
                val output = executeRead(step, resolvedArgs, reader)
                stepOutputs[step.id] = output.value
                output.display?.let(toolResults::add)
                if (ReplyComposer.untrusted(output.value.caps)) untrustedSeen = true
                trace.add(StepTrace(step.id, step.tool, "read", "NONE", output.value.caps.map { it.tag }.sorted()))
                outcomes += StepOutcome(step.tool, "read")
                continue
            }

            // QA round 2 (#15): a MUTATE/DELETE target must be the thing the owner named. Mismatch → re-target to the
            // single USER item whose title matches the request, or ask which one, or refuse. Never queue a wrong edit.
            if (options.checkTargets && (tool.effect == Effect.MUTATE || tool.effect == Effect.DELETE)) {
                val key = tool.targetArgKeys.firstOrNull { it in resolvedArgs }
                val target = key?.let { resolvedArgs.getValue(it) }
                if (key != null && target != null) {
                    when (val v = checkTarget(step.tool, target.value, request, startMs)) {
                        TargetMatcher.Verdict.Ok, TargetMatcher.Verdict.Unchecked -> Unit
                        is TargetMatcher.Verdict.Retarget -> {
                            resolvedArgs = resolvedArgs + (key to TaggedValue(v.id, target.caps))
                        }
                        is TargetMatcher.Verdict.Ambiguous -> {
                            question = AskQuestion(
                                runId.value,
                                request.take(MAX_REQUEST_CHARS),
                                "Which one did you mean?",
                                v.candidates.map { it.second.take(MAX_OPTION_CHARS) }.distinct().take(MAX_OPTIONS),
                            )
                            trace.add(StepTrace(step.id, step.tool, "read", "NONE", capTags, "asked_user:target_ambiguous"))
                            outcomes += StepOutcome(step.tool, "asked", code = "target_ambiguous")
                            break
                        }
                        TargetMatcher.Verdict.NoMatch -> {
                            trace.add(StepTrace(step.id, step.tool, "gate_reject", "HIGH", capTags, "target_mismatch"))
                            // QA round 4 (#4): the reply names what the OWNER asked for (request words only, USER text).
                            outcomes += StepOutcome(step.tool, "gate_reject", describe = TargetMatcher.tokens(request).joinToString(" "), code = "target_mismatch")
                            continue
                        }
                    }
                }
            }
            // QA fix: every date/time arg (literal or a Reader value) is resolved by code (ArgTime → DateParser) to an
            // absolute IST stamp BEFORE gating/queueing, so an approval later never re-resolves "in 30 minutes".
            val timeKey = ToolSignatures.TIME_ARGS[step.tool]
            val plainArgs = resolvedArgs.mapValues { (k, v) ->
                if (k == timeKey) PlanTimeNormalizer.normalizeValue(v.value, clockNowMs()) ?: v.value else v.value
            }
            val untrustedArgs = resolvedArgs.filterValues { it.hasUntrusted() }.keys
            // Slice 8d: EXTERNAL-local is decided by the policy FIRST (Deny on untrusted caps / unknown id) against
            // the user's real allowlist, before any lookup of what the id would run.
            val allowlist = if (tool.effect == Effect.EXTERNAL_LOCAL) external.allowlist(tool.name) else ToolRegistry.ALLOWLISTED_SCRIPTS
            val policyDecision = CapabilityPolicy.evaluate(tool, resolvedArgs, allowlist).let { d ->
                // Overnight round guardrail: past the daily auto-create quota, a CREATE waits for approval (+ warning card).
                if (d is PolicyDecision.Allow && step.tool in QUOTA_TOOLS && autoCreateQuotaReached(startMs)) PolicyDecision.Ask(QUOTA_REASON) else d
            }.let { d -> if (options.approvalForAll && d is PolicyDecision.Allow) PolicyDecision.Ask(options.approvalReason) else d }
            val risk = classifyRisk(tool, resolvedArgs)
            // Gate pipeline: schema/semantic → CapabilityPolicy → risk
            val build = if (tool.effect == Effect.EXTERNAL_LOCAL && policyDecision is PolicyDecision.Deny) {
                null
            } else {
                builder.build(tool.name, plainArgs, mergedCaps.sorted(), clockNowMs(), untrustedArgs)
            }
            if (build is EffectBuild.Invalid) {
                trace.add(StepTrace(step.id, step.tool, "gate_reject", "HIGH", capTags, build.code))
                // QA round 4 (#2): the reply names the part of the day that had nothing left (a fixed word list, USER args only).
                val scope = if (step.tool == "propose_plan") plainArgs["scope"]?.trim()?.lowercase()?.takeIf { it in ReplyComposer.PLAN_SCOPES }.orEmpty() else ""
                outcomes += StepOutcome(step.tool, "gate_reject", describe = scope, code = build.code)
                continue
            }
            val describe = (build as? EffectBuild.Ready)?.describe.orEmpty()

            when (policyDecision) {
                is PolicyDecision.Allow -> {
                    if (build is EffectBuild.Ready) {
                        // A Ready with no commands = "already exists" (QA dedupe): nothing is appended, the id is reused.
                        val appended = if (build.commands.isEmpty()) emptyList() else eventStore.append(build.commands, Actor("brain:interpreter"), sagaId = runId)
                        val eventIds = appended.filterIsInstance<AppendOutcome.Applied>().map { it.event.id.value }
                        build.createdId?.let { id ->
                            if ((tool.name == "create_item" || tool.name == "draft_reply") && build.commands.isNotEmpty()) committedItems.add(id)
                            if (tool.name == "propose_plan") draftIds.add(id)
                            // Audit 2026-12-26: a reused existing item keeps its own provenance on `$sN.id`.
                            stepOutputs[step.id] = TaggedValue(mapOf("id" to id, "value" to id) + build.outputs, mergedCaps + build.reusedCaps)
                        }
                        build.scheduledReminder?.let(reminders::add)
                        trace.add(StepTrace(step.id, step.tool, "allow", risk, capTags, if (build.commands.isEmpty()) "already_exists" else "", eventIds = eventIds))
                        outcomes += StepOutcome(step.tool, "allow", describe, code = if (build.commands.isEmpty()) "already_exists" else "")
                    } else {
                        trace.add(StepTrace(step.id, step.tool, "allow", risk, capTags, "no_executor"))
                    }
                }
                is PolicyDecision.Ask -> {
                    val actionId = Id.uuidv7(clockNowMs())
                    val argsJson = EventCodec.json.encodeToString(plainArgs)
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
                        actor = queueActor,
                    )
                    queuedActions.add(actionId.value)
                    trace.add(StepTrace(step.id, step.tool, "ask", risk, capTags, policyDecision.reason))
                    outcomes += StepOutcome(step.tool, "ask", describe)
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
                        actor = queueActor,
                    )
                    trace.add(StepTrace(step.id, step.tool, "deny", "CRITICAL", capTags, policyDecision.reason))
                    outcomes += StepOutcome(step.tool, "deny", code = policyDecision.reason)
                }
            }
        }

        val outcome = when {
            deniedCount > 0 && committedItems.isEmpty() && queuedActions.isEmpty() && draftIds.isEmpty() -> "denied"
            queuedActions.isNotEmpty() -> "queued"
            question != null -> AgentRunResult.OUTCOME_ASKED_USER
            else -> "completed"
        }
        val latency = recordRun(runId, skill, skillVer, planner.modelName, inputHash, planJson, trace, outcome, startMs)
        return AgentRunResult(
            runId = runId,
            outcome = outcome,
            trace = trace,
            committedItemIds = committedItems,
            queuedActionIds = queuedActions,
            deniedCount = deniedCount,
            reply = ReplyComposer.compose(BrainGuardrails.scriptSafeReply(request, plan.reply), outcomes, untrustedSeen, clockNowMs(), ReplyComposer.readAnswers(toolResults, request))
                ?.let(BrainGuardrails::redact)
                .let { r -> if (medicalCode == null || r?.contains(BrainGuardrails.MEDICAL_SAFE_REPLY) == true) r else listOfNotNull(r, BrainGuardrails.MEDICAL_SAFE_REPLY).joinToString("\n") },
            plannerReply = plan.reply?.let(BrainGuardrails::redact),
            latencyMs = latency,
            scheduledReminders = reminders,
            toolResults = toolResults,
            question = question,
            draftIds = draftIds,
        )
    }

    /** True when today's (IST) agent auto-creates reached [BrainGuardrails.MAX_AUTO_CREATES_PER_DAY]; raises the card once. */
    private fun autoCreateQuotaReached(nowMs: Long): Boolean {
        val count = database.brainToolsQueries.countAgentAutoCreatesSince(BrainGuardrails.istDayStartHlc(nowMs)).executeAsOne()
        if (count < BrainGuardrails.MAX_AUTO_CREATES_PER_DAY) return false
        queries.insertWarningIfAbsent(
            Id.uuidv7(nowMs).value, BrainGuardrails.QUOTA_WARNING_KIND, BrainGuardrails.istDayScope(nowMs), "warn",
            BrainGuardrails.QUOTA_MESSAGE_CODE, nowMs,
        )
        return true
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

    /**
     * Title of the step's target (item, or a plan block's source) and the USER-provenance candidates it may be swapped
     * for. Untrusted rows are never candidates (their titles would reach the owner's question card).
     */
    private fun checkTarget(tool: String, targetId: String, request: String, nowMs: Long): TargetMatcher.Verdict {
        fun userOnly(raw: String) = CapSource.isTrustedOnly(EventCodec.decodeCaps(raw))
        if (tool == "move_block") {
            val day = DayPlanService.istDay(nowMs)
            val blocks = queries.selectActivePlanBlocksForDay(day).executeAsList()
            fun titleOf(itemId: String?, kind: String): Pair<String, Boolean>? {
                val src = itemId ?: return null
                return if (kind == DayPlanService.KIND_HABIT) {
                    goalsQueries.selectHabitById(src).executeAsOneOrNull()?.let { it.title to userOnly(it.caps) }
                } else {
                    queries.selectItemById(src).executeAsOneOrNull()?.let { it.title to userOnly(it.caps) }
                }
            }
            val target = blocks.firstOrNull { it.id == targetId }?.let { titleOf(it.item_id, it.kind)?.first }
            val cands = blocks.mapNotNull { b -> titleOf(b.item_id, b.kind)?.takeIf { it.second }?.let { b.id to it.first } }
            return TargetMatcher.verdict(request, target, cands)
        }
        val row = queries.selectItemById(targetId).executeAsOneOrNull()
        val cands = queries.selectActiveItems().executeAsList().filter { userOnly(it.caps) }.map { it.id to it.title }
        return TargetMatcher.verdict(request, row?.title, cands)
    }

    private sealed interface Resolved {
        data class Ok(val args: Map<String, TaggedValue<String>>) : Resolved
        data class Unresolved(val ref: String) : Resolved
    }

    /**
     * Only `$s<N>` / `$s<N>.<field>` are references ([PlanRefs]); any other text (e.g. "$50 rent")
     * is a USER literal. A reference to a step without output, or to a field that step did not
     * produce, is a plan error (never a silent fallback).
     */
    private fun resolveArgs(
        rawArgs: Map<String, String>,
        stepOutputs: Map<String, TaggedValue<Map<String, String>>>,
    ): Resolved {
        val out = LinkedHashMap<String, TaggedValue<String>>()
        for ((k, v) in rawArgs) {
            val ref = PlanRefs.parse(v)
            if (ref == null) {
                out[k] = TaggedValue(v, setOf(CapSource.USER))
                continue
            }
            val src = stepOutputs[ref.stepId] ?: return Resolved.Unresolved(v)
            val value = if (ref.field == null) {
                src.value[PlanRefs.VALUE_FIELD] ?: src.value["id"]
            } else {
                src.value[ref.field]
            }
            out[k] = TaggedValue(value ?: return Resolved.Unresolved(v), src.caps)
        }
        return Resolved.Ok(out)
    }

    private class ReadOut(val value: TaggedValue<Map<String, String>>, val display: ToolResult? = null)

    private suspend fun executeRead(
        step: PlanStep,
        args: Map<String, TaggedValue<String>>,
        reader: Reader,
    ): ReadOut = when (step.tool) {
        // ---- Slice 8d brain tools ----
        "list_day" -> readTools.listDay(step.id, args["day"]?.value).let { o ->
            // Arg caps (e.g. a day picked from a Reader value) propagate too.
            ReadOut(o.value.copy(caps = o.value.caps + args.values.flatMap { it.caps }), o.display)
        }
        "get_stats" -> readTools.getStats(step.id, args["range"]?.value, args["metric"]?.value).let { o ->
            ReadOut(o.value.copy(caps = o.value.caps + args.values.flatMap { it.caps }), o.display)
        }
        "search_vault" -> ReadOut(executeLegacyRead(step, args, reader), searchDisplay(step.id, args["query"]?.value.orEmpty()))
        else -> ReadOut(executeLegacyRead(step, args, reader))
    }

    /**
     * QA round 2 (#6): the owner sees the top hits under the reply. USER rows show title + a one-line snippet;
     * untrusted rows only a "[from note]" / "[from notification]" label, never their text. Display only: never fed
     * back to the planner.
     */
    /** Cuts at a word boundary and marks the cut ("… Jan 5 and…" instead of "… and re"). */
    private fun clip(s: String, max: Int): String {
        if (s.length <= max) return s
        val cut = s.take(max).substringBeforeLast(' ').ifBlank { s.take(max) }
        return cut.trimEnd(' ', ',', ';', ':') + "…"
    }

    private suspend fun searchDisplay(stepId: String, query: String): ToolResult? {
        val r = retriever ?: return null
        val hits = r.search(query, RetrievalCaller.skill("search_vault")).hits.take(3)
        if (hits.isEmpty()) {
            return ToolResult(stepId, "search_vault", "No matches", emptyList(), answer = "I found nothing matching that in your vault.")
        }
        // QA round 4 (#6): the reply is built here too: "Found N: <title> — <snippet>"; untrusted rows only as a label.
        val answer = "Found ${hits.size}: " + hits.joinToString("; ") { h ->
            if (CapSource.isTrustedOnly(h.caps)) {
                val title = clip(h.row.title, 60)
                val snip = clip(h.row.body.replace('\n', ' ').trim(), 80)
                if (snip.isEmpty() || snip.equals(title, ignoreCase = true) || snip.startsWith(title, ignoreCase = true) && snip.length <= title.length + 3) title else "$title — $snip"
            } else {
                "[from " + (if (h.caps.any { it.tag.startsWith("NOTIF:") }) "notification" else "note") + "]"
            }
        } + "."
        val lines = hits.map { h ->
            if (CapSource.isTrustedOnly(h.caps)) {
                val snip = h.row.body.replace('\n', ' ').trim().take(100)
                ToolResultLine(h.row.title.take(80) + if (snip.isNotEmpty()) " — $snip" else "", trusted = true)
            } else {
                val src = if (h.caps.any { it.tag.startsWith("NOTIF:") }) "notification" else "note"
                ToolResultLine("[from $src]", trusted = false)
            }
        }
        return ToolResult(stepId, "search_vault", "Top ${lines.size} match" + (if (lines.size == 1) "" else "es"), lines, answer = answer)
    }

    private suspend fun executeLegacyRead(
        step: PlanStep,
        args: Map<String, TaggedValue<String>>,
        reader: Reader,
    ): TaggedValue<Map<String, String>> = when (step.tool) {
        "search_vault" -> searchVault(args)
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
            // The Interpreter, not the Reader, decides provenance: whatever caps a (possibly lying)
            // Reader returns are ignored. Output keys are normalized to the schema fields.
            val fields = ReaderSchemas.fieldsFor(schema)
            val raw = reader.extract(input, schema).value
            TaggedValue(
                fields.associateWith { f -> raw[f].orEmpty().take(ReaderSchemas.MAX_VALUE_CHARS) },
                input.caps + CapSource.reader(schema),
            )
        }
        else -> TaggedValue(emptyMap(), setOf(CapSource.USER))
    }

    private fun classifyRisk(tool: ToolSpec, args: Map<String, TaggedValue<String>>): String = when (tool.effect) {
        Effect.READ -> "NONE"
        Effect.CREATE -> if (args.values.any { it.hasUntrusted() }) "MEDIUM" else "LOW"
        Effect.MUTATE, Effect.DELETE -> if (args.values.any { it.hasUntrusted() }) "HIGH" else "MEDIUM"
        Effect.EXTERNAL, Effect.EXTERNAL_LOCAL -> "CRITICAL"
    }


    /**
     * Slice 9a: hybrid retrieval (FTS5 BM25 + vectors + entity graph, RRF) for the `skill` caller
     * (normal sensitivity only). The value keeps the top hit's caps (own ∪ graph seeds) merged with the
     * query's own caps, so anything pulled in by untrusted data stays untrusted. Falls back to the legacy
     * keyword scan when hybrid finds nothing.
     */
    private suspend fun searchVault(args: Map<String, TaggedValue<String>>): TaggedValue<Map<String, String>> {
        val queryArg = args["query"]
        val queryCaps = queryArg?.caps.orEmpty()
        val days = args["days"]?.value?.trim()?.toLongOrNull()?.takeIf { it in 1L..3650L }
        val r = retriever
        if (r != null) {
            val since = days?.let { clockNowMs() - it * DAY_MS }
            val hit = r.search(queryArg?.value.orEmpty(), RetrievalCaller.skill("search_vault"), sinceMs = since).hits.firstOrNull()
            if (hit != null) {
                val text = if (hit.row.body.isNotBlank()) "${hit.row.title}\n${hit.row.body}" else hit.row.title
                return TaggedValue(mapOf("top" to text, "id" to hit.itemId, "title" to hit.row.title), hit.caps.toSet() + queryCaps)
            }
        }
        val legacy = legacySearch(args)
        return TaggedValue(legacy.value, legacy.caps + queryCaps)
    }

    private fun legacySearch(args: Map<String, TaggedValue<String>>): TaggedValue<Map<String, String>> {
        val q = args["query"]?.value.orEmpty().lowercase()
        val words = q.split(' ', ',').filter { it.length >= 2 }
        val rows = queries.selectActiveItems().executeAsList()
        val matches = rows.filter { q.isBlank() || it.title.lowercase().contains(q) || it.body.lowercase().contains(q) }
            .ifEmpty {
                // Fallback: best keyword overlap (LLM queries are often multi-word).
                rows.map { r -> r to words.count { w -> "${r.title} ${r.body}".lowercase().contains(w) } }
                    .filter { it.second > 0 }
                    .sortedByDescending { it.second }
                    .map { it.first }
            }
        val top = matches.firstOrNull()
        return if (top != null) {
            val rowCaps = EventCodec.decodeCaps(top.caps).toSet()
            val text = if (top.body.isNotBlank()) "${top.title}\n${top.body}" else top.title
            TaggedValue(mapOf("top" to text, "id" to top.id, "title" to top.title), rowCaps)
        } else {
            TaggedValue(mapOf("top" to "", "id" to "", "title" to ""), setOf(CapSource.USER))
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
    ): Long {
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
        return latency
    }

    private fun hhmm(ms: Long): String {
        val dt = IstTime.toLocalDateTime(ms)
        return "${dt.hour.toString().padStart(2, '0')}:${dt.minute.toString().padStart(2, '0')}"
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

        /** Auto-created things counted by the daily quota (reminders/check-ins attach to these). */
        val QUOTA_TOOLS = setOf("create_item", "create_habit")
        const val QUOTA_REASON = "daily auto-create limit reached"
        const val MAX_OPTIONS = 4
        const val MAX_OPTION_CHARS = 60
        const val MAX_QUESTION_CHARS = 200
        const val MAX_REQUEST_CHARS = 1000
        private const val DAY_MS: Long = 24L * 60L * 60L * 1000L
    }
}
