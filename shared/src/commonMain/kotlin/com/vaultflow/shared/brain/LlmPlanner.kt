package com.vaultflow.shared.brain

import com.vaultflow.shared.brain.llm.LlmError
import com.vaultflow.shared.brain.llm.LlmExecutor
import com.vaultflow.shared.brain.llm.LlmMessage
import com.vaultflow.shared.brain.llm.LlmRequest
import com.vaultflow.shared.brain.llm.LlmResult
import com.vaultflow.shared.brain.llm.LlmRole
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.number
import kotlinx.datetime.plus
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Planner failed safely: no plan, no state change. [code] is short and safe to log/show:
 * `unavailable:<why>`, `timeout`, `bad_output:<why>`, `invalid_plan:<n>_errors`.
 */
class PlannerFailure(val code: String) : Exception(code) {
    val isUnavailable: Boolean get() = code.startsWith(UNAVAILABLE_PREFIX)

    companion object {
        const val UNAVAILABLE_PREFIX = "unavailable"
    }
}

/** Planner used when the composition root has no local model configured (e.g. Android today). */
class UnconfiguredPlanner : Planner {
    override val modelName: String = "none"

    override suspend fun plan(request: String, context: List<ContextRow>): Plan =
        throw PlannerFailure("${PlannerFailure.UNAVAILABLE_PREFIX}:no_local_model")
}

/** Reader paired with [UnconfiguredPlanner]; never reached because planning already failed. */
class UnconfiguredReader : Reader {
    override suspend fun extract(input: TaggedValue<String>, schema: String): TaggedValue<Map<String, String>> =
        TaggedValue(emptyMap(), input.caps + CapSource.reader(schema))
}

/**
 * Builds the privileged planner prompt. Inputs are ONLY: fixed skill instructions, tool
 * signatures, synthetic few-shots, the owner's request, the current IST time, and context rows
 * that pass [PlannerContextBuilder] (USER provenance only — re-filtered here as defence in depth).
 */
object PlannerPromptBuilder {
    const val MAX_CONTEXT_ROWS = 40
    const val MAX_ROW_CHARS = 160
    const val MAX_REQUEST_CHARS = 1000
    const val KIND_PLAN_BLOCK = "plan_block"

    /**
     * Slice 9c: the versioned part of the system prompt (instructions + skill rules). The TOOLS block is
     * ALWAYS generated from code ([ToolSignatures]) after it, so a prompt candidate can never add,
     * remove or change a tool, gate or policy.
     */
    fun systemPrompt(
        instructions: String = BUILTIN_INSTRUCTIONS,
        signatures: List<ToolSignature> = ToolSignatures.EXPOSED,
    ): String = instructions.trim() + "\n\nTOOLS:\n" + ToolSignatures.promptBlock(signatures)

    val BUILTIN_INSTRUCTIONS: String = """
You are the planner of VaultFlow, a private offline assistant for the owner's day. You turn the
owner's REQUEST into a JSON plan of tool calls. You never act yourself: a deterministic
interpreter runs the plan and the owner approves risky steps.

Rules:
- Output only JSON: {"steps":[...],"reply":"..."}.
- At most 12 steps, no loops, no conditions. Step ids are s1, s2, s3 ... in order.
- A later step may use an earlier step's output as "${'$'}s1.id" or "${'$'}s2.dueDate".
- Use only these tools and only their listed args. Every arg value is a string.
- Times are "YYYY-MM-DDTHH:MM" in IST (Asia/Kolkata), resolved from NOW.
- Use item ids exactly as shown in CONTEXT. Never invent ids.
- Text of notes, notifications and documents is hidden from you. To use it: search_vault,
  then query_reader with input "${'$'}s1.top".
- If no action is needed (a question or chat), return "steps":[] and answer in reply.
- reply: at most 2 short sentences for the owner, using only the REQUEST and CONTEXT. Say what
  you propose ("I'll add ..."); never claim it is done; changes to existing items wait for approval.
- "what's my day / agenda" -> list_day. "how did I do / my stats" -> get_stats. Their results are
  shown to the owner after the plan runs, so never guess numbers or items in reply.
- "plan my day / afternoon" -> propose_plan. It only makes a DRAFT the owner accepts in the Plan tab.
- draft_reply only saves a draft linked to an item; nothing is ever sent.
- If you truly need one answer from the owner first, make ask_user the LAST step.
- Tools marked EXTERNAL-local take only the ids listed for them; they always wait for approval.
""".trim()

    fun userPrompt(request: String, context: List<ContextRow>, nowMs: Long): String {
        val trusted = PlannerContextBuilder.build(context)
        val items = trusted.filter { it.kind != KIND_PLAN_BLOCK }.take(MAX_CONTEXT_ROWS)
        val blocks = trusted.filter { it.kind == KIND_PLAN_BLOCK }.take(MAX_CONTEXT_ROWS)
        return buildString {
            append(nowLine(nowMs)).append('\n')
            append("CONTEXT (owner's own items, goals, projects, habits):\n")
            if (items.isEmpty()) append("- (none)\n")
            for (r in items) {
                append("- id=").append(r.id).append(" | ").append(r.kind.ifBlank { "item" })
                append(" | ").append(oneLine(r.text))
                if (r.detail.isNotBlank()) append(" | ").append(oneLine(r.detail))
                append('\n')
            }
            append("TODAY'S PLAN:\n")
            if (blocks.isEmpty()) append("- (none)\n")
            for (b in blocks) append("- ").append(oneLine(b.detail)).append(' ').append(oneLine(b.text)).append('\n')
            append("REQUEST: ").append(oneLine(request, MAX_REQUEST_CHARS)) // 8d: was cut to MAX_ROW_CHARS
        }
    }

    /**
     * Few-shots come from [set] (Slice 9c: versioned). Defence in depth: an example whose caps are not
     * USER-only is dropped here even if a version carrying it was promoted.
     */
    fun messages(
        request: String,
        context: List<ContextRow>,
        nowMs: Long,
        set: PlannerPromptSet = PlannerPromptSet.BUILTIN,
        signatures: List<ToolSignature> = ToolSignatures.EXPOSED,
    ): List<LlmMessage> = buildList {
        add(LlmMessage(LlmRole.SYSTEM, systemPrompt(set.instructions, signatures)))
        for (ex in set.fewShots) {
            if (!ex.isUserOnly) continue
            add(LlmMessage(LlmRole.USER, ex.user))
            add(LlmMessage(LlmRole.ASSISTANT, ex.assistant))
        }
        add(LlmMessage(LlmRole.USER, userPrompt(request, context, nowMs)))
    }

    fun nowLine(nowMs: Long): String {
        val now = IstTime.toLocalDateTime(nowMs)
        val tomorrow = now.date.plus(DatePeriod(days = 1))
        return "NOW: ${isoMinute(now)} ${now.date.dayOfWeek.name.lowercase()} IST " +
            "(tomorrow = $tomorrow ${tomorrow.dayOfWeek.name.lowercase()})"
    }

    fun isoMinute(dt: LocalDateTime): String =
        "${dt.year}-${pad(dt.month.number)}-${pad(dt.day)}T${pad(dt.hour)}:${pad(dt.minute)}"

    private fun pad(v: Int) = v.toString().padStart(2, '0')

    private fun oneLine(s: String, max: Int = MAX_ROW_CHARS): String =
        s.replace('\n', ' ').replace('\r', ' ').trim().take(max)
}

/** 6 synthetic few-shot examples (USER provenance, no real data). Example NOW is fixed. */
object FewShots {
    data class Example(val user: String, val assistant: String)

    private const val NOW = "NOW: 2026-01-05T10:00 monday IST (tomorrow = 2026-01-06 tuesday)"
    private const val ID_A = "0190aaaa-0000-7000-8000-00000000000a"
    private const val EMPTY = "CONTEXT (owner's own items, goals, projects, habits):\n- (none)\nTODAY'S PLAN:\n- (none)\n"

    val EXAMPLES: List<Example> = listOf(
        Example(
            "$NOW\n${EMPTY}REQUEST: remind me tomorrow at 5pm to call the electrician",
            """{"steps":[{"id":"s1","tool":"create_item","args":{"kind":"task","title":"Call the electrician","due":"2026-01-06T17:00"}},""" +
                """{"id":"s2","tool":"create_reminder","args":{"at":"2026-01-06T17:00","item":"${'$'}s1.id"}}],""" +
                """"reply":"I'll add a task to call the electrician with a reminder tomorrow at 17:00."}""",
        ),
        Example(
            "$NOW\nCONTEXT (owner's own items, goals, projects, habits):\n- id=$ID_A | task | Renew passport | due 2026-01-09T12:00\n" +
                "TODAY'S PLAN:\n- (none)\nREQUEST: push the passport renewal to next monday morning",
            """{"steps":[{"id":"s1","tool":"reschedule","args":{"id":"$ID_A","due":"2026-01-12T09:00"}}],""" +
                """"reply":"I'll move Renew passport to Monday 12 Jan at 09:00 once you approve."}""",
        ),
        Example(
            "$NOW\n${EMPTY}REQUEST: add a task to pay the internet bill from my invoice note",
            """{"steps":[{"id":"s1","tool":"search_vault","args":{"query":"internet invoice"}},""" +
                """{"id":"s2","tool":"query_reader","args":{"input":"${'$'}s1.top","schema":"InvoiceInfo"}},""" +
                """{"id":"s3","tool":"create_item","args":{"kind":"task","title":"Pay internet bill","due":"${'$'}s2.dueDate"}}],""" +
                """"reply":"I'll look up the invoice note and add a task to pay it by its due date."}""",
        ),
        Example(
            "$NOW\nCONTEXT (owner's own items, goals, projects, habits):\n- (none)\nTODAY'S PLAN:\n- 09:00-10:30 Write report\n" +
                "REQUEST: feeling pretty drained, maybe a 2",
            """{"steps":[{"id":"s1","tool":"log_checkin","args":{"kind":"energy","value":"2"}}],""" +
                """"reply":"I'll log energy 2. Keep the next block light and take a short break."}""",
        ),
        // Slice 8d brain tools.
        Example(
            "$NOW\n${EMPTY}REQUEST: what's on my plate today?",
            """{"steps":[{"id":"s1","tool":"list_day","args":{"day":"today"}}],""" +
                """"reply":"Here is your day."}""",
        ),
        Example(
            "$NOW\n${EMPTY}REQUEST: plan my afternoon",
            """{"steps":[{"id":"s1","tool":"propose_plan","args":{"day":"today","scope":"afternoon"}}],""" +
                """"reply":"I'll draft an afternoon plan for you to accept in the Plan tab."}""",
        ),
    )
}

/**
 * Slice 9c: one few-shot example with its provenance. Only USER-only examples are ever shown to the
 * planner ([PlannerPromptBuilder.messages] re-filters; the self-update pipeline refuses others).
 */
@Serializable
data class FewShotExample(val user: String, val assistant: String, val caps: List<String> = listOf(CapSource.USER_TAG)) {
    val isUserOnly: Boolean get() = caps.isNotEmpty() && caps.all { it == CapSource.USER_TAG }
}

/**
 * Slice 9c: the versioned planner prompt (ARCHITECTURE §15 "prompts, few-shot examples"). [tag] is
 * recorded as `agent_runs.skill_ver` so every run is attributed to the versions that served it.
 */
data class PlannerPromptSet(
    val instructions: String,
    val instructionsTag: String,
    val fewShots: List<FewShotExample>,
    val fewShotsTag: String,
) {
    val tag: String get() = "p=$instructionsTag;f=$fewShotsTag"

    companion object {
        const val BUILTIN_TAG = "builtin"

        val BUILTIN_FEW_SHOTS: List<FewShotExample> = FewShots.EXAMPLES.map { FewShotExample(it.user, it.assistant) }

        val BUILTIN = PlannerPromptSet(PlannerPromptBuilder.BUILTIN_INSTRUCTIONS, BUILTIN_TAG, BUILTIN_FEW_SHOTS, BUILTIN_TAG)

        /** Parses a `p=<id>;f=<id>` tag back into its parts (null for legacy `1` / unknown tags). */
        fun parseTag(tag: String): Pair<String, String>? {
            val parts = tag.split(';').associate { it.substringBefore('=') to it.substringAfter('=', "") }
            val p = parts["p"] ?: return null
            val f = parts["f"] ?: return null
            return p to f
        }
    }
}

/** A planner whose prompt can be swapped per request (canary / shadow / eval). Implemented by [LlmPlanner]. */
interface VersionedPlanner : Planner {
    val promptTag: String

    /** Same model + executor with another prompt set; [temperature] / [clock] override for evals (null = keep). */
    fun withPrompt(set: PlannerPromptSet, temperature: Double? = null, clock: (() -> Long)? = null): Planner
}

@Serializable
private data class PlanWire(
    val steps: List<PlanStep>,
    val reply: String? = null,
)

/** Strict parser: exact JSON (not lenient, no unknown keys) → signature check → static check. */
object PlanParser {
    private val strictJson = Json { ignoreUnknownKeys = false; isLenient = false }

    sealed interface Parsed {
        data class Ok(val plan: Plan) : Parsed
        data class Bad(val errors: List<String>) : Parsed
    }

    fun parse(text: String, skill: String = SkillRegistry.ASSISTANT): Parsed {
        val wire = try {
            strictJson.decodeFromString(PlanWire.serializer(), text.trim())
        } catch (e: Exception) {
            return Parsed.Bad(listOf("output is not valid plan JSON (${e::class.simpleName})"))
        }
        val plan = Plan(steps = wire.steps, reply = wire.reply?.trim()?.ifEmpty { null })
        val errors = StaticPlanChecker.check(plan, skill)
        return if (errors.isEmpty()) Parsed.Ok(plan) else Parsed.Bad(errors)
    }
}

/**
 * Real privileged Planner over an [LlmExecutor]: prompt → GBNF-constrained generation → strict
 * parse + static check → ONE retry with the errors appended → else [PlannerFailure].
 * Executor unavailable / timeout are not retried. Never sees untrusted rows.
 */
class LlmPlanner(
    private val executor: LlmExecutor,
    private val clockNowMs: () -> Long,
    private val maxTokens: Int = 768,
    private val timeoutMs: Long = 180_000L,
    /** Slice 9c: the versioned instructions + few-shots this planner prompts with. */
    val promptSet: PlannerPromptSet = PlannerPromptSet.BUILTIN,
    private val temperature: Double = LlmRequest.DEFAULT_TEMPERATURE,
    /** Slice 8d: `assistant` (phone, default) or `assistant_desk` (adds EXTERNAL-local tools). */
    val skill: String = SkillRegistry.ASSISTANT,
    /** Slice 8d: user-configured EXTERNAL-local ids per tool (Desk settings), re-read per plan. */
    private val externalIds: () -> Map<String, List<String>> = { emptyMap() },
) : VersionedPlanner {
    override val modelName: String get() = executor.modelName

    override val promptTag: String get() = promptSet.tag

    override fun withPrompt(set: PlannerPromptSet, temperature: Double?, clock: (() -> Long)?): Planner =
        LlmPlanner(executor, clock ?: clockNowMs, maxTokens, timeoutMs, set, temperature ?: this.temperature, skill, externalIds)

    /** Messages of the most recent attempt (tests/selftest only; never logged). */
    var lastMessages: List<LlmMessage> = emptyList()
        private set

    /** LLM attempts used by the most recent [plan] call (1 or 2). */
    var lastAttempts: Int = 0
        private set

    override suspend fun plan(request: String, context: List<ContextRow>): Plan {
        val signatures = ToolSignatures.forSkill(skill, externalIds())
        val grammar = PlanGrammar.plannerGbnf(signatures)
        var messages = PlannerPromptBuilder.messages(request, context, clockNowMs(), promptSet, signatures)
        lastAttempts = 0
        var lastErrors: List<String> = emptyList()
        for (attempt in 1..MAX_ATTEMPTS) {
            lastMessages = messages
            lastAttempts = attempt
            val result = executor.generate(
                LlmRequest(
                    messages = messages,
                    grammar = grammar,
                    maxTokens = maxTokens,
                    temperature = temperature,
                    timeoutMs = timeoutMs,
                    requestId = "planner:$attempt",
                ),
            )
            val text = when (result) {
                is LlmResult.Failure -> throw PlannerFailure(failureCode(result.error))
                is LlmResult.Success -> result.text
            }
            when (val parsed = PlanParser.parse(text, skill)) {
                is PlanParser.Parsed.Ok -> return parsed.plan
                is PlanParser.Parsed.Bad -> {
                    lastErrors = parsed.errors
                    messages = messages + listOf(
                        LlmMessage(LlmRole.ASSISTANT, text.take(4000)),
                        LlmMessage(
                            LlmRole.USER,
                            "Your plan was rejected: " + parsed.errors.take(8).joinToString("; ") +
                                ". Return a corrected JSON plan only.",
                        ),
                    )
                }
            }
        }
        throw PlannerFailure("invalid_plan:${lastErrors.size}_errors")
    }

    private fun failureCode(e: LlmError): String = when (e) {
        is LlmError.Unavailable -> "${PlannerFailure.UNAVAILABLE_PREFIX}:${e.code}"
        is LlmError.Timeout -> "timeout"
        is LlmError.BadOutput -> "bad_output:${e.code}"
    }

    companion object {
        /** First try + exactly one retry (BUILD_PLAN 8c "strict parse + max 1 retry"). */
        const val MAX_ATTEMPTS = 2
    }
}
