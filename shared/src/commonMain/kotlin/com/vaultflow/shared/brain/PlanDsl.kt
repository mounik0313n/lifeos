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

/** Loop-free, branch-free Plan DSL (ARCHITECTURE §5). */
@Serializable
data class Plan(
    val steps: List<PlanStep>,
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
    private val FORBIDDEN_CONTROL_TOKENS = setOf("loop", "for", "while", "if", "else", "branch", "goto", "retry")

    fun check(plan: Plan): List<String> {
        val errors = mutableListOf<String>()
        if (plan.steps.size > MAX_STEPS) {
            errors.add("Plan exceeds max steps ($MAX_STEPS): ${plan.steps.size}")
        }
        val seenIds = mutableSetOf<String>()
        for (step in plan.steps) {
            if (!seenIds.add(step.id)) {
                errors.add("Duplicate step id (possible loop): ${step.id}")
            }
            if (step.tool.lowercase() in FORBIDDEN_CONTROL_TOKENS) {
                errors.add("Control-flow tool forbidden in loop/branch-free DSL: ${step.tool}")
            }
            if (step.tool !in ToolRegistry.TOOLS) {
                errors.add("Unknown tool: ${step.tool}")
            }
            for ((k, v) in step.args) {
                if (v.startsWith("$")) {
                    val refId = v.substring(1).substringBefore(".")
                    if (refId == step.id || refId !in seenIds) {
                        errors.add("Invalid/forward/self reference in ${step.id}.$k -> $v")
                    }
                }
            }
        }
        return errors
    }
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
            val scriptId = args["scriptId"]?.value ?: args["script"]?.value ?: args["workspace"]?.value
            val anyUntrusted = args.values.any { it.hasUntrusted() }
            when {
                anyUntrusted -> PolicyDecision.Deny("EXTERNAL-local args must not carry untrusted caps")
                tool.name == "run_script" && (scriptId == null || scriptId !in allowlistedScripts) ->
                    PolicyDecision.Deny("scriptId '$scriptId' is not allowlisted")
                else -> PolicyDecision.Ask("EXTERNAL-local always requires human approval")
            }
        }
    }
}

data class ContextRow(
    val id: String,
    val text: String,
    val caps: Set<CapSource>,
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
