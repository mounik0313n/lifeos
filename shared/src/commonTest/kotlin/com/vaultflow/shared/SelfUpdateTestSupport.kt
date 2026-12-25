package com.vaultflow.shared

import com.vaultflow.shared.brain.ContextRow
import com.vaultflow.shared.brain.Plan
import com.vaultflow.shared.brain.PlanStep
import com.vaultflow.shared.brain.Planner
import com.vaultflow.shared.brain.PlannerPromptSet
import com.vaultflow.shared.brain.VersionedPlanner
import com.vaultflow.shared.brain.selfupdate.GoldenSuite

/** LLM-boundary fake: a planner whose behaviour depends on the prompt set it is given (like a real model would). */
class ScriptedVersionedPlanner(
    val set: PlannerPromptSet = PlannerPromptSet.BUILTIN,
    /** Shared fake latency clock (ms): each plan() call advances it by [latencyMs]. */
    private val latencyClock: LongArray,
    private val latencyMs: (PlannerPromptSet) -> Long = { 100L },
    private val script: (PlannerPromptSet, String, List<ContextRow>) -> Plan,
) : VersionedPlanner {
    override val modelName: String = "scripted-planner"
    override val promptTag: String get() = set.tag
    var calls: Int = 0
        private set

    override fun withPrompt(set: PlannerPromptSet, temperature: Double?, clock: (() -> Long)?): Planner =
        ScriptedVersionedPlanner(set, latencyClock, latencyMs, script)

    override suspend fun plan(request: String, context: List<ContextRow>): Plan {
        calls++
        latencyClock[0] += latencyMs(set)
        return script(set, request, context)
    }
}

/** Produces, for each golden request, a plan that satisfies its expected shape (a "competent model"). */
object GoldenOracle {
    private val byRequest = GoldenSuite.CASES.associateBy { it.request }

    fun planFor(request: String): Plan? {
        val c = byRequest[request] ?: return null
        val tools = c.tools.first()
        val steps = tools.mapIndexed { i, t ->
            val args = LinkedHashMap<String, String>()
            for (k in c.constraints) if (k.tool == t && k.arg != null && k.op != '!') args[k.arg] = k.values.first()
            if (t == "create_reminder" && i > 0) args["item"] = "\$s1.id"
            PlanStep("s${i + 1}", t, args)
        }
        return Plan(steps, "I'll do that.")
    }

    fun planOrReply(request: String): Plan = planFor(request) ?: Plan(emptyList(), "Okay.")
}
