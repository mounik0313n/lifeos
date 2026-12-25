package com.vaultflow.shared.brain

import com.vaultflow.shared.model.CapSource
import kotlinx.serialization.Serializable

enum class Effect {
    READ,
    CREATE,
    MUTATE,
    DELETE,
    EXTERNAL,
    EXTERNAL_LOCAL,
}

enum class ToolFlag {
    UNTRUSTED_DATA_OK,
}

data class ToolSpec(
    val name: String,
    val effect: Effect,
    val flags: Set<ToolFlag> = emptySet(),
    val targetArgKeys: Set<String> = emptySet(),
    val recipientArgKeys: Set<String> = emptySet(),
)

/**
 * Complete VaultFlow agent tool registry (ARCHITECTURE §5).
 * No other tools exist.
 */
object ToolRegistry {
    val TOOLS: Map<String, ToolSpec> = listOf(
        ToolSpec("search_vault", Effect.READ),
        ToolSpec("get_item", Effect.READ),
        ToolSpec("list_day", Effect.READ),
        ToolSpec("get_stats", Effect.READ),
        ToolSpec("query_reader", Effect.READ),
        ToolSpec("create_item", Effect.CREATE, flags = setOf(ToolFlag.UNTRUSTED_DATA_OK)),
        ToolSpec("log_checkin", Effect.CREATE),
        ToolSpec("create_reminder", Effect.CREATE),
        ToolSpec("propose_plan", Effect.CREATE),
        ToolSpec("draft_reply", Effect.CREATE, flags = setOf(ToolFlag.UNTRUSTED_DATA_OK)),
        ToolSpec("update_item", Effect.MUTATE, targetArgKeys = setOf("id", "item", "itemId", "target")),
        ToolSpec("reschedule", Effect.MUTATE, targetArgKeys = setOf("id", "item", "itemId", "target")),
        ToolSpec("archive_item", Effect.DELETE, targetArgKeys = setOf("id", "item", "itemId", "target")),
        // QA fix (brain-quality-fix.md): thin tools over EXISTING commands/events, same §5 gates.
        ToolSpec("create_habit", Effect.CREATE),                                          // GoalsCommand.CreateHabit
        ToolSpec("move_block", Effect.MUTATE, targetArgKeys = setOf("id", "block")),      // Command.UpdatePlanBlock
        ToolSpec("cancel_reminder", Effect.DELETE, targetArgKeys = setOf("item", "id")),  // Command.CancelReminder (tombstone)
        ToolSpec("open_workspace", Effect.EXTERNAL_LOCAL),
        ToolSpec("run_script", Effect.EXTERNAL_LOCAL),
        ToolSpec("ask_user", Effect.READ),
    ).associateBy { it.name }

    val ALLOWLISTED_SCRIPTS: Set<String> = setOf("open_repo", "run_tests", "format_project")
}

@Serializable
data class PlanStep(
    val id: String,
    val tool: String,
    val args: Map<String, String> = emptyMap(),
)

/**
 * Loop-free, branch-free Plan DSL (ARCHITECTURE §5).
 * [reply] is the owner-approved companion reply (2026-12-25): display-only, never parsed for
 * actions, never resolved (`$sN` stays literal), written only from USER-provenance context.
 */
@Serializable
data class Plan(
    val steps: List<PlanStep>,
    val reply: String? = null,
)

data class TaggedValue<T>(
    val value: T,
    val caps: Set<CapSource>,
) {
    fun hasUntrusted(): Boolean = caps.any { !it.isUser }
    fun isTrustedOnly(): Boolean = caps.isNotEmpty() && caps.all { it.isUser }
}

sealed interface PolicyDecision {
    data object Allow : PolicyDecision
    data class Ask(val reason: String) : PolicyDecision
    data class Deny(val reason: String) : PolicyDecision
}

object StaticPlanChecker {
    const val MAX_STEPS = 12
    const val MAX_REPLY_CHARS = 600
    private val FORBIDDEN_CONTROL_TOKENS = setOf("loop", "for", "while", "if", "else", "branch", "goto", "retry")

    /**
     * ARCHITECTURE §5 step 4: max steps, loop/branch-free, tools allowed for [skill], arg arity /
     * required args / enum + numeric types (against [ToolSignatures]), and references: only
     * `$s<N>` / `$s<N>.<field>` are references (other `$…` text is a literal), they must point
     * to an EARLIER step, and the field must be one that step actually outputs.
     */
    fun check(plan: Plan, skill: String = SkillRegistry.GENERAL): List<String> {
        val errors = mutableListOf<String>()
        if (plan.steps.size > MAX_STEPS) {
            errors.add("Plan exceeds max steps ($MAX_STEPS): ${plan.steps.size}")
        }
        val replyLen = plan.reply?.length ?: 0
        if (replyLen > MAX_REPLY_CHARS) {
            errors.add("reply exceeds $MAX_REPLY_CHARS chars: $replyLen")
        }
        val allowed = SkillRegistry.allowedTools(skill)
        if (allowed == null) errors.add("Unknown skill: $skill")
        val seen = mutableMapOf<String, PlanStep>()
        for (step in plan.steps) {
            if (step.id in seen) {
                errors.add("Duplicate step id (possible loop): ${step.id}")
            }
            if (step.tool.lowercase() in FORBIDDEN_CONTROL_TOKENS) {
                errors.add("Control-flow tool forbidden in loop/branch-free DSL: ${step.tool}")
            }
            if (step.tool !in ToolRegistry.TOOLS) {
                errors.add("Unknown tool: ${step.tool}")
            } else if (allowed != null && step.tool !in allowed) {
                errors.add("${step.id}: tool '${step.tool}' is not allowed for skill '$skill'")
            }
            ToolSignatures.BY_NAME[step.tool]?.let { errors.addAll(checkArgs(step, it)) }
            for ((k, v) in step.args) {
                val ref = PlanRefs.parse(v) ?: continue
                val target = seen[ref.stepId]
                if (ref.stepId == step.id || target == null) {
                    errors.add("Invalid/forward/self reference in ${step.id}.$k -> $v")
                    continue
                }
                val outputs = PlanRefs.outputsOf(target)
                val field = ref.field ?: PlanRefs.VALUE_FIELD
                val ok = if (field == PlanRefs.VALUE_FIELD) "id" in outputs else field in outputs
                if (!ok) errors.add("${step.id}.$k: step ${target.id} (${target.tool}) has no output '$field'")
            }
            if (step.id !in seen) seen[step.id] = step
        }
        // Slice 8d: ask_user ends the run, so it may only be the LAST step.
        val askIdx = plan.steps.indexOfFirst { it.tool == "ask_user" }
        if (askIdx >= 0 && askIdx != plan.steps.lastIndex) errors.add("ask_user must be the last step")
        return errors
    }

    private fun checkArgs(step: PlanStep, sig: ToolSignature): List<String> {
        val errors = mutableListOf<String>()
        val known = sig.args.associateBy { it.name }
        if (step.args.size > sig.args.size) errors.add("${step.id}: too many args for ${step.tool}")
        for (k in step.args.keys) {
            if (k !in known) errors.add("${step.id}: unknown arg '$k' for ${step.tool}")
        }
        for (a in sig.args) {
            val v = step.args[a.name]
            if (a.required && v.isNullOrBlank()) {
                errors.add("${step.id}: missing required arg '${a.name}' for ${step.tool}")
                continue
            }
            if (v == null) continue
            val isRef = PlanRefs.parse(v) != null
            if (a.enumValues != null && v !in a.enumValues) {
                errors.add("${step.id}: arg '${a.name}' must be one of ${a.enumValues.joinToString("|")}")
            }
            if (a.numeric && !isRef && v.isNotEmpty() && !v.all { it.isDigit() }) {
                errors.add("${step.id}: arg '${a.name}' must be a number")
            }
            if (a.dayValue && !isRef && v.isNotEmpty() && !ToolSignatures.isDayArg(v)) {
                errors.add("${step.id}: arg '${a.name}' must be today|tomorrow|YYYY-MM-DD")
            }
        }
        return errors
    }
}

/** Plan DSL references. ONLY `$s<N>` and `$s<N>.<field>` are references. */
object PlanRefs {
    private val REF = Regex("""^\$(s[0-9]{1,2})(?:\.([A-Za-z_][A-Za-z0-9_]*))?$""")
    const val VALUE_FIELD = "value"

    data class Ref(val stepId: String, val field: String?)

    fun parse(value: String): Ref? {
        val m = REF.matchEntire(value) ?: return null
        return Ref(m.groupValues[1], m.groupValues[2].ifEmpty { null })
    }

    /** Fields a step outputs (what `$sN.field` may name). */
    fun outputsOf(step: PlanStep): List<String> = when (step.tool) {
        "query_reader" -> ReaderSchemas.fieldsFor(step.args["schema"].orEmpty())
        else -> ToolSignatures.BY_NAME[step.tool]?.outputs.orEmpty()
    }
}

/**
 * Per-skill tool allowlists (ARCHITECTURE §5 step 4). `general` is the 8b default (full registry,
 * EXTERNAL-local still gated by policy); `assistant` is the LLM Ask console / hotkey bar skill and
 * allows only the tools shown to the LLM.
 */
object SkillRegistry {
    const val GENERAL = "general"
    const val ASSISTANT = "assistant"
    const val ASSISTANT_DESK = "assistant_desk"

    /** Owner decision 2026-12-26: the local MCP server (Desk, stdio). The registry tools minus query_reader / draft_reply / ask_user / EXTERNAL. */
    const val MCP = "mcp"
    val MCP_TOOLS: List<String> = listOf(
        "search_vault", "get_item", "list_day", "get_stats",
        "create_item", "create_reminder", "log_checkin", "create_habit", "propose_plan",
        "update_item", "reschedule", "move_block", "cancel_reminder", "archive_item",
    )

    private val SKILLS: Map<String, Set<String>> = mapOf(
        GENERAL to ToolRegistry.TOOLS.keys,
        ASSISTANT to ToolSignatures.EXPOSED.map { it.tool }.toSet(),
        // Slice 8d: Desk adds the EXTERNAL-local tools (still Ask-only, allowlisted ids only).
        ASSISTANT_DESK to (ToolSignatures.EXPOSED + ToolSignatures.DESK_EXTERNAL).map { it.tool }.toSet(),
        MCP to MCP_TOOLS.toSet(),
    )

    fun allowedTools(skill: String): Set<String>? = SKILLS[skill]
}

/**
 * Capability policy engine (ARCHITECTURE §5).
 * Enforces injection resistance and `EXTERNAL-local` script allowlisting.
 */
object CapabilityPolicy {
    fun evaluate(
        tool: ToolSpec,
        args: Map<String, TaggedValue<String>>,
        allowlistedScripts: Set<String> = ToolRegistry.ALLOWLISTED_SCRIPTS,
    ): PolicyDecision = when (tool.effect) {
        Effect.READ -> PolicyDecision.Allow
        Effect.CREATE -> {
            val allTrusted = args.values.all { it.isTrustedOnly() }
            if (allTrusted || ToolFlag.UNTRUSTED_DATA_OK in tool.flags) {
                PolicyDecision.Allow
            } else {
                PolicyDecision.Ask("CREATE arg carries untrusted provenance")
            }
        }
        Effect.MUTATE, Effect.DELETE -> {
            val untrustedTarget = args.any { (k, v) -> k in tool.targetArgKeys && v.hasUntrusted() }
            if (untrustedTarget) {
                PolicyDecision.Ask("target came from external/untrusted content")
            } else {
                PolicyDecision.Ask("mutate/delete always requires human approval")
            }
        }
        Effect.EXTERNAL -> {
            val untrustedRecipient = args.any { (k, v) -> k in tool.recipientArgKeys && v.hasUntrusted() }
            if (untrustedRecipient) {
                PolicyDecision.Deny("recipient derived from untrusted data")
            } else {
                PolicyDecision.Ask("external action requires human approval")
            }
        }
        Effect.EXTERNAL_LOCAL -> {
            val scriptId = args["id"]?.value ?: args["scriptId"]?.value ?: args["script"]?.value ?: args["workspace"]?.value
            val anyUntrusted = args.values.any { it.hasUntrusted() }
            when {
                anyUntrusted -> PolicyDecision.Deny("EXTERNAL-local args must not carry untrusted caps")
                // Slice 8d: BOTH EXTERNAL-local tools need an id from the user's allowlist (Desk settings).
                scriptId == null || scriptId !in allowlistedScripts ->
                    PolicyDecision.Deny("id '$scriptId' is not allowlisted")
                else -> PolicyDecision.Ask("EXTERNAL-local always requires human approval")
            }
        }
    }
}

data class ContextRow(
    val id: String,
    val text: String,
    val caps: Set<CapSource>,
    /** Row kind for the prompt, e.g. `task`, `note`, `plan_block`. */
    val kind: String = "",
    /** Short structured detail for the prompt (due time, plan slot). */
    val detail: String = "",
)

/**
 * Privileged Planner context builder (ARCHITECTURE §5).
 * Accepts ONLY rows whose `caps` provenance is strictly `USER`.
 * Untrusted text (mail, notifications, OCR, notes, Reader output) is NEVER included.
 */
object PlannerContextBuilder {
    fun build(rows: List<ContextRow>): List<ContextRow> =
        rows.filter { CapSource.isTrustedOnly(it.caps) }
}
