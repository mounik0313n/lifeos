package com.vaultflow.shared.brain

/** One documented argument of an LLM-exposed tool. All Plan DSL arg values are strings. */
data class ToolArg(
    val name: String,
    val required: Boolean,
    val doc: String,
    /** If set, the value must be one of these literals (no `$sN` references). */
    val enumValues: List<String>? = null,
    /** Literal values must be digits (references are allowed). */
    val numeric: Boolean = false,
    /** Slice 8d: literal values must be `today` | `tomorrow` | `YYYY-MM-DD`. */
    val dayValue: Boolean = false,
)

data class ToolSignature(
    val tool: String,
    val doc: String,
    val args: List<ToolArg>,
    /** Output fields a later step may reference as `$sN.field`. */
    val outputs: List<String> = emptyList(),
)

/**
 * The subset of [ToolRegistry] the LLM planner is shown and allowed to emit (prompt + GBNF).
 * Only tools the Interpreter / [ToolCommandBuilder] actually execute are exposed. Slice 8d added
 * executors for every registry tool; the Desk EXTERNAL-local tools (`open_workspace`, `run_script`)
 * are shown only to the Desk skill ([SkillRegistry.ASSISTANT_DESK]) and only with configured ids.
 *
 * Arg order is fixed (the grammar emits args in this order) and every tool's first arg is required.
 */
object ToolSignatures {
    /** QA fix: time args may be the owner's own words; code resolves them with DateParser (IST). */
    const val WHEN_DOC = "YYYY-MM-DDTHH:MM, or the owner's own words for when (e.g. in 30 minutes, kal 5 baje, next monday 10am)"

    /** Time-valued args per tool, normalized in code ([PlanTimeNormalizer]). */
    val TIME_ARGS: Map<String, String> = mapOf(
        "create_item" to "due",
        "create_reminder" to "at",
        "reschedule" to "due",
        "move_block" to "at",
    )

    val ITEM_KINDS = listOf("task", "note", "idea")
    val ITEM_STATUSES = listOf("open", "done")
    val ENERGY_VALUES = listOf("1", "2", "3", "4", "5")
    val STAT_RANGES = listOf("day", "week", "month")
    val STAT_METRICS = listOf("all", "tasks", "adherence", "habits", "work")
    val PLAN_SCOPES = listOf("day", "morning", "afternoon", "evening")
    val LIST_DAY_OUTPUTS = listOf("day", "blocks", "tasks", "reminders", "habits", "summary")
    val GET_STATS_OUTPUTS = listOf(
        "range", "tasks_done", "blocks_done", "blocks_skipped", "blocks_overrun", "adherence_pct", "best_streak",
        "work_minutes", "summary",
    )

    val EXPOSED: List<ToolSignature> = listOf(
        ToolSignature(
            "search_vault",
            "READ. Finds the best-matching item in the vault (including notes whose text is hidden from you).",
            listOf(
                ToolArg("query", true, "keywords"),
                ToolArg("days", false, "look back N days", numeric = true),
            ),
            outputs = listOf("id", "title", "top"),
        ),
        ToolSignature(
            "get_item",
            "READ. Loads one item by id.",
            listOf(ToolArg("id", true, "item id or \$sN.id")),
            outputs = listOf("id", "title", "body"),
        ),
        ToolSignature(
            "query_reader",
            "READ. A quarantined reader extracts typed fields from hidden text (e.g. \$s1.top).",
            listOf(
                ToolArg("input", true, "a reference like \$s1.top"),
                ToolArg("schema", true, "what to extract", enumValues = ReaderSchemas.NAMES),
            ),
            outputs = ReaderSchemas.ALL_FIELDS,
        ),
        ToolSignature(
            "create_item",
            "CREATE. Adds a task, note or idea (undoable).",
            listOf(
                ToolArg("kind", true, "item kind", enumValues = ITEM_KINDS),
                ToolArg("title", true, "short title"),
                ToolArg("body", false, "details"),
                ToolArg("due", false, WHEN_DOC),
                ToolArg("minutes", false, "estimated minutes", numeric = true),
            ),
            outputs = listOf("id"),
        ),
        ToolSignature(
            "create_reminder",
            "CREATE. Schedules a reminder (undoable).",
            listOf(
                ToolArg("at", true, WHEN_DOC),
                ToolArg("item", false, "item id or \$sN.id"),
            ),
            outputs = listOf("id"),
        ),
        ToolSignature(
            "log_checkin",
            "CREATE. Records an energy check-in 1-5.",
            listOf(
                ToolArg("kind", true, "check-in kind", enumValues = listOf("energy")),
                ToolArg("value", true, "1 (exhausted) to 5 (great)", enumValues = ENERGY_VALUES),
            ),
        ),
        ToolSignature(
            "update_item",
            "MUTATE (needs approval). Changes wording, status (done/open) or priority. Never for times.",
            listOf(
                ToolArg("id", true, "item id from CONTEXT or \$sN.id"),
                ToolArg("title", false, "new title"),
                ToolArg("body", false, "new details"),
                ToolArg("status", false, "new status", enumValues = ITEM_STATUSES),
                ToolArg("priority", false, "0 (none) to 3 (high)", enumValues = listOf("0", "1", "2", "3")),
            ),
        ),
        ToolSignature(
            "reschedule",
            "MUTATE (needs approval). Moves an item's due date/time. The only tool for postpone/move/shift.",
            listOf(
                ToolArg("id", true, "item id from CONTEXT or \$sN.id"),
                ToolArg("due", true, WHEN_DOC),
            ),
        ),
        ToolSignature(
            "archive_item",
            "DELETE, soft (needs approval). Archives an item; undoable.",
            listOf(ToolArg("id", true, "item id from CONTEXT or \$sN.id")),
        ),
        ToolSignature(
            "cancel_reminder",
            "DELETE, soft (needs approval). Cancels the active reminders of an item; undoable.",
            listOf(ToolArg("item", true, "item id from CONTEXT or \$sN.id")),
        ),
        ToolSignature(
            "create_habit",
            "CREATE. Adds a recurring habit (undoable). Use for 'every day/night', 'habit', 'daily'.",
            listOf(
                ToolArg("title", true, "short habit title"),
                ToolArg("schedule", false, "daily|weekdays|mon,wed,fri"),
                ToolArg("target", false, "e.g. 20 pages"),
                ToolArg("minutes", false, "minutes per day", numeric = true),
            ),
            outputs = listOf("id"),
        ),
        ToolSignature(
            "move_block",
            "MUTATE (needs approval). Moves a block of TODAY'S PLAN to a new start time.",
            listOf(
                ToolArg("id", true, "block id from TODAY'S PLAN"),
                ToolArg("at", true, WHEN_DOC),
            ),
        ),
        // ---- Slice 8d brain tools ----
        ToolSignature(
            "list_day",
            "READ. Shows the user a day: plan blocks, tasks due, reminders, habits. Use for 'what's my day'.",
            listOf(ToolArg("day", false, "today|tomorrow|YYYY-MM-DD", dayValue = true)),
            outputs = LIST_DAY_OUTPUTS,
        ),
        ToolSignature(
            "get_stats",
            "READ. Shows the user numbers: tasks done, plan adherence, habit streak, work minutes.",
            listOf(
                ToolArg("range", true, "period", enumValues = STAT_RANGES),
                ToolArg("metric", false, "focus", enumValues = STAT_METRICS),
            ),
            outputs = GET_STATS_OUTPUTS,
        ),
        ToolSignature(
            "propose_plan",
            "CREATE. Drafts a day plan with the real planner; the user accepts it in the Plan tab.",
            listOf(
                ToolArg("day", false, "today|tomorrow|YYYY-MM-DD", dayValue = true),
                ToolArg("scope", false, "part of the day", enumValues = PLAN_SCOPES),
            ),
            outputs = listOf("id", "blocks"),
        ),
        ToolSignature(
            "draft_reply",
            "CREATE. Saves a reply DRAFT for an item (never sends anything).",
            listOf(
                ToolArg("to_item", true, "item id from CONTEXT or \$sN.id"),
                ToolArg("text", true, "draft text"),
            ),
            outputs = listOf("id"),
        ),
        ToolSignature(
            "ask_user",
            "Ends the run with ONE question to the user. Must be the last step.",
            listOf(
                ToolArg("question", true, "short question"),
                ToolArg("options", false, "up to 4 answers separated by |"),
            ),
        ),
    )

    /** Desk-only EXTERNAL-local tools (skill `assistant_desk`). The id enum comes from the user's Desk settings. */
    val DESK_EXTERNAL: List<ToolSignature> = listOf(
        ToolSignature(
            "open_workspace",
            "EXTERNAL-local (needs approval). Opens one of the user's configured workspaces.",
            listOf(ToolArg("id", true, "configured workspace id")),
        ),
        ToolSignature(
            "run_script",
            "EXTERNAL-local (needs approval). Runs one of the user's configured scripts.",
            listOf(ToolArg("id", true, "configured script id")),
        ),
    )

    val ALL: List<ToolSignature> = EXPOSED + DESK_EXTERNAL

    val BY_NAME: Map<String, ToolSignature> = ALL.associateBy { it.tool }

    private val ISO_DAY = Regex("""^\d{4}-\d{2}-\d{2}$""")

    fun isDayArg(v: String): Boolean = v == "today" || v == "tomorrow" || ISO_DAY.matches(v)

    /**
     * Signatures shown to the LLM for [skill]. Desk EXTERNAL-local tools appear only for `assistant_desk` and only
     * when the user configured at least one id (their `id` arg becomes an enum of exactly those ids).
     */
    fun forSkill(skill: String, externalIds: Map<String, List<String>> = emptyMap()): List<ToolSignature> {
        if (skill != SkillRegistry.ASSISTANT_DESK) return EXPOSED
        val ext = DESK_EXTERNAL.mapNotNull { sig ->
            val ids = externalIds[sig.tool].orEmpty().filter { it.isNotBlank() }.distinct().sorted()
            if (ids.isEmpty()) null else sig.copy(args = sig.args.map { it.copy(enumValues = ids) })
        }
        return EXPOSED + ext
    }

    /** Prompt block listing tools, args and outputs. */
    fun promptBlock(signatures: List<ToolSignature> = EXPOSED): String = buildString {
        for (sig in signatures) {
            append("- ").append(sig.tool).append('(')
            append(
                sig.args.joinToString(", ") { a ->
                    val e = a.enumValues?.let { v -> "=" + v.joinToString("|") } ?: ""
                    if (a.required) "${a.name}$e" else "${a.name}?$e"
                },
            )
            append(") ").append(sig.doc)
            if (sig.outputs.isNotEmpty()) append(" Outputs: ").append(sig.outputs.joinToString(", "))
            append('\n')
        }
    }
}

/**
 * GBNF grammar generator for llama.cpp (`/completion` `grammar` field). The planner grammar
 * forces `{"steps":[...],"reply":"..."}` with ≤ 12 steps, each step one of the exposed tools with
 * its args in fixed order.
 */
object PlanGrammar {
    private const val COMMON = """
ws ::= | " "
str ::= "\"" chr* "\""
chr ::= [^"\\\x7F\x00-\x1F] | "\\" (["\\/bfnrt] | "u" [0-9a-fA-F] [0-9a-fA-F] [0-9a-fA-F] [0-9a-fA-F])
stepid ::= "\"s" [1-9] [0-9]? "\""
"""

    /**
     * Wave 2: positional steps. Step k has id "sk" and its string args may reference only `$s1`..`$s(k-1)`:
     * a `$s` that is not followed by an earlier step number cannot be generated, so forward and self references
     * are impossible at generation time. [StaticPlanChecker] still re-checks every plan.
     */
    fun plannerGbnf(signatures: List<ToolSignature> = ToolSignatures.EXPOSED): String = buildString {
        val max = StaticPlanChecker.MAX_STEPS
        append("root ::= \"{\" ws \"\\\"steps\\\":\" ws steps \",\" ws \"\\\"reply\\\":\" ws str ws \"}\"\n")
        append("steps ::= \"[\" ws ")
        for (k in 1..max) append(if (k == 1) "( p1 " else "( \",\" ws p$k ")
        repeat(max) { append(")? ") }
        append("ws \"]\"\n")
        for (k in 1..max) {
            append("p$k ::= ").append(signatures.joinToString(" | ") { ruleName(it.tool) + "-$k" }).append('\n')
            for (sig in signatures) {
                append(ruleName(sig.tool)).append("-$k ::= \"{\" ws \"\\\"id\\\":\" ws \"\\\"s$k\\\"\" \",\" ws ")
                append("\"\\\"tool\\\":\" ws \"\\\"").append(sig.tool).append("\\\"\" \",\" ws ")
                append("\"\\\"args\\\":\" ws \"{\" ws ")
                sig.args.forEachIndexed { idx, a ->
                    val kv = "\"\\\"${a.name}\\\":\" ws ${valueRule(sig, a, k)}"
                    val piece = if (idx == 0) kv else "\",\" ws $kv"
                    if (a.required || idx == 0) append(piece).append(' ') else append("( ").append(piece).append(" )? ")
                }
                append("ws \"}\" ws \"}\"\n")
            }
            append(refStringRules(k))
        }
        for (sig in signatures) {
            for (a in sig.args) {
                val values = a.enumValues ?: continue
                append(enumRuleName(sig, a)).append(" ::= ")
                append(values.joinToString(" | ") { "\"\\\"$it\\\"\"" })
                append('\n')
            }
        }
        append(COMMON.trimStart())
        append(REF_COMMON.trimStart())
    }

    /** `strK`: a JSON string whose `$s<n>` references name only steps 1..k-1. */
    internal fun refStringRules(k: Int): String = buildString {
        val refs = refNumbers(k - 1)
        append("str$k ::= \"\\\"\" chr$k* tail$k? \"\\\"\"\n")
        append("chr$k ::= plainchr | \"\$\" nons")
        if (refs != null) append(" | \"\$s\" ").append(refs).append(" nondigit")
        append('\n')
        append("tail$k ::= \"\$\"")
        if (refs != null) append(" | \"\$s\" ").append(refs)
        append('\n')
    }

    /** Grammar for the step numbers 1..n (null when n == 0). */
    internal fun refNumbers(n: Int): String? = when {
        n <= 0 -> null
        n <= 9 -> "[1-$n]"
        else -> "( [1-9] | \"1\" [0-${n - 10}] )"
    }

    private const val REF_COMMON = """
esc ::= "\\" (["\\/bfnrt] | "u" [0-9a-fA-F] [0-9a-fA-F] [0-9a-fA-F] [0-9a-fA-F])
plainchr ::= [^"\\$\x7F\x00-\x1F] | esc
nons ::= [^s"\\$\x7F\x00-\x1F] | esc
nondigit ::= [^0-9"\\$\x7F\x00-\x1F] | esc
"""

    /** Flat JSON object with exactly [fields] (string values, `""` when unknown). */
    fun objectGbnf(fields: List<String>): String = buildString {
        append("root ::= \"{\" ws ")
        fields.forEachIndexed { idx, f ->
            if (idx > 0) append("\",\" ws ")
            append("\"\\\"").append(f).append("\\\":\" ws str ")
        }
        append("ws \"}\"\n")
        append(COMMON.trimStart())
    }

    private fun ruleName(tool: String): String = "step-" + tool.replace('_', '-')

    private fun enumRuleName(sig: ToolSignature, a: ToolArg): String =
        "enum-" + sig.tool.replace('_', '-') + "-" + a.name.replace('_', '-')

    private fun valueRule(sig: ToolSignature, a: ToolArg, k: Int): String =
        if (a.enumValues != null) enumRuleName(sig, a) else "str$k"
}
