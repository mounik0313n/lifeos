package com.vaultflow.shared.brain.selfupdate

import com.vaultflow.shared.brain.FewShotExample
import com.vaultflow.shared.brain.Plan
import com.vaultflow.shared.brain.PlanParser
import com.vaultflow.shared.brain.PlanRefs
import com.vaultflow.shared.brain.PlannerPromptBuilder
import com.vaultflow.shared.brain.StepTrace
import com.vaultflow.shared.brain.ToolSignatures
import com.vaultflow.shared.brain.reflex.ReflexLabelMiner
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** One plan step reduced to its STRUCTURE: tool, validated arg names → value kind, gate decision. */
@Serializable
data class StepShape(val tool: String, val args: Map<String, String>, val decision: String)

/**
 * ARCHITECTURE §15 "The Judge sees only structural traces (tool names, arg shapes, outcomes,
 * approve/reject/undo), never content." This is the Judge's ENTIRE input type: there is no field that
 * can hold request text, item text, arg values, Reader output or trace notes.
 */
@Serializable
data class StructuralTrace(
    val runId: String,
    val skillVer: String,
    val outcome: String,
    val steps: List<StepShape>,
    /** Provenance classes only (USER, NOTE, NOTIF, OCR, READER), never ids or package names. */
    val capClasses: List<String>,
    val approved: Int,
    val rejected: Int,
    val expired: Int,
    val undone: Boolean,
    val latencyMs: Long,
    val atMs: Long,
) {
    val toolPattern: String get() = steps.joinToString("+") { it.tool }
    val userOnly: Boolean get() = capClasses.isNotEmpty() && capClasses.all { it == CapSource.USER_TAG }
}

@Serializable
data class ReflexStat(val head: String, val version: Long, val autoFiled: Int, val undone: Int)

/** Turns `agent_runs` + `action_queue` + undo events into [StructuralTrace]s. The only DB reader on the Judge path. */
class StructuralTraceExtractor(private val database: VaultFlowDatabase) {
    private val sq = database.selfUpdateQueries

    fun extract(sinceMs: Long, untilMs: Long = Long.MAX_VALUE): List<StructuralTrace> =
        sq.selectAgentRunsBetween(sinceMs, untilMs).executeAsList().map { r ->
            val plan = runCatching { EventCodec.json.decodeFromString(Plan.serializer(), r.plan) }.getOrNull()
            val trace = runCatching { EventCodec.json.decodeFromString(ListSerializer(StepTrace.serializer()), r.trace) }.getOrDefault(emptyList())
            val decisions = trace.associate { it.stepId to it.decision }
            val steps = plan?.steps.orEmpty().map { s -> StepShape(s.tool, shapeArgs(s.tool, s.args), decisions[s.id] ?: "none") }
            val capClasses = trace.flatMap { it.caps }.map { it.substringBefore(':') }.distinct().sorted()
            val statuses = sq.selectActionStatusesForRun(r.id).executeAsList()
            StructuralTrace(
                runId = r.id,
                skillVer = r.skill_ver,
                outcome = r.outcome,
                steps = steps,
                capClasses = capClasses.ifEmpty { if (steps.isEmpty()) listOf(CapSource.USER_TAG) else emptyList() },
                approved = statuses.count { it == "approved" || it == "edited" },
                rejected = statuses.count { it == "rejected" },
                expired = statuses.count { it == "expired" },
                undone = sq.countUndoneEventsOfSaga(r.id).executeAsOne() > 0L,
                latencyMs = r.latency_ms,
                atMs = r.at,
            )
        }

    fun reflexStats(): List<ReflexStat> {
        val counts = LinkedHashMap<Pair<String, Long>, IntArray>()
        for (r in sq.selectReflexItemCreations().executeAsList()) {
            val spec = r.actor.removePrefix(ReflexLabelMiner.REFLEX_ACTOR_PREFIX)
            val ver = spec.substringAfter('@', "").toLongOrNull() ?: continue
            for (h in spec.substringBefore('@').split('+')) {
                val c = counts.getOrPut(h to ver) { IntArray(2) }
                c[0]++
                if (r.undos > 0L) c[1]++
            }
        }
        return counts.map { (k, c) -> ReflexStat(k.first, k.second, c[0], c[1]) }
    }

    companion object {
        private val TIME = Regex("""^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$""")
        private val NUMBER = Regex("""^-?\d+(\.\d+)?$""")
        private val UUID = Regex("""^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$""")

        /** Arg values → kinds. Unknown arg names (not in the tool's signature) are dropped, not echoed. */
        fun shapeArgs(tool: String, args: Map<String, String>): Map<String, String> {
            val sig = ToolSignatures.BY_NAME[tool] ?: return emptyMap()
            val out = LinkedHashMap<String, String>()
            for (a in sig.args) {
                val v = args[a.name] ?: continue
                out[a.name] = kindOf(v, a.enumValues)
            }
            return out
        }

        fun kindOf(v: String, enumValues: List<String>?): String = when {
            v.isBlank() -> "EMPTY"
            PlanRefs.parse(v) != null -> "REF"
            enumValues != null && v in enumValues -> "ENUM:$v" // a fixed code-list literal, not content
            TIME.matches(v) -> "TIME"
            NUMBER.matches(v) -> "NUMBER"
            UUID.matches(v) -> "ID"
            else -> "TEXT"
        }
    }
}

data class ReflexNudge(val head: String, val delta: Double, val reason: String)

data class JudgeVerdict(
    /** Successful USER-only runs whose tool pattern the active few-shots do not cover yet. */
    val fewShotRunIds: List<String>,
    val reflexNudges: List<ReflexNudge>,
    val judged: Int,
    val rejectedRuns: Int,
    val undoneRuns: Int,
)

/** Night Mind "F". A pure function of structural traces: it has no database, no text, no LLM. */
object BrainJudge {
    const val MAX_FEW_SHOT_PROPOSALS = 2
    const val NUDGE_MIN_AUTO = 10
    const val NUDGE_UNDO_RATE = 0.10
    const val NUDGE_DELTA = 0.01

    fun judge(traces: List<StructuralTrace>, reflex: List<ReflexStat>, covered: Set<String>): JudgeVerdict {
        val few = traces.asSequence()
            .filter { it.outcome == "completed" && it.userOnly && !it.undone && it.rejected == 0 && it.steps.isNotEmpty() }
            // Context ids would not exist in a few-shot's empty context: only self-contained plans qualify.
            .filter { t -> t.steps.none { s -> s.args.values.any { it == "ID" } } }
            .filter { it.toolPattern !in covered }
            .distinctBy { it.toolPattern }
            .take(MAX_FEW_SHOT_PROPOSALS)
            .map { it.runId }
            .toList()
        val latestPerHead = reflex.groupBy { it.head }.mapValues { (_, v) -> v.maxBy { it.version } }
        val nudges = latestPerHead.values.filter { it.autoFiled >= NUDGE_MIN_AUTO && it.undone.toDouble() / it.autoFiled > NUDGE_UNDO_RATE }
            .map { ReflexNudge(it.head, NUDGE_DELTA, "undo_rate") }
        return JudgeVerdict(few, nudges, traces.size, traces.count { it.rejected > 0 }, traces.count { it.undone })
    }

    fun coveredPatterns(fewShots: List<FewShotExample>): Set<String> = fewShots.mapNotNull { ex ->
        (PlanParser.parse(ex.assistant) as? PlanParser.Parsed.Ok)?.plan?.steps?.joinToString("+") { it.tool }
    }.toSet()
}

/**
 * Materializes few-shot candidates for the run ids the Judge picked. Separate from the Judge on purpose:
 * this is the only place request text is read (owner's own `local_agent_requests`, USER caps required;
 * anything else is refused), and its output always needs an owner approval card before shadow.
 */
class FewShotCandidateBuilder(private val database: VaultFlowDatabase) {
    private val sq = database.selfUpdateQueries
    private val json = Json { explicitNulls = false; encodeDefaults = true }

    fun build(runIds: List<String>): List<FewShotExample> = runIds.mapNotNull { id ->
        val run = sq.selectAgentRunById(id).executeAsOneOrNull() ?: return@mapNotNull null
        val req = sq.selectAgentRequest(run.input_hash).executeAsOneOrNull() ?: return@mapNotNull null
        if (!CapSource.isTrustedOnly(EventCodec.decodeCaps(req.caps).toSet())) return@mapNotNull null
        val plan = runCatching { EventCodec.json.decodeFromString(Plan.serializer(), run.plan) }.getOrNull() ?: return@mapNotNull null
        val assistant = json.encodeToString(Plan.serializer(), plan)
        if (PlanParser.parse(assistant) !is PlanParser.Parsed.Ok) return@mapNotNull null
        FewShotExample(PlannerPromptBuilder.userPrompt(req.request, emptyList(), run.at), assistant, listOf(CapSource.USER_TAG))
    }
}
