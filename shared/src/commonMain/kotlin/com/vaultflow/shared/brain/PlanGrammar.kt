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
 * Only tools the Interpreter / [ToolCommandBuilder] actually execute are exposed. Registry tools
 * without an executor yet (`list_day`, `get_stats`, `propose_plan`, `draft_reply`, `ask_user`,
 * `open_workspace`, `run_script`) stay in the registry for the static checker + safety suite.
 *
 * Arg order is fixed (the grammar emits args in this order) and every tool's first arg is required.
 */
object ToolSignatures {
    val ITEM_KINDS = listOf("task", "note", "idea")
    val ITEM_STATUSES = listOf("open", "done")
    val ENERGY_VALUES = listOf("1", "2", "3", "4", "5")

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
                ToolArg("due", false, "due time YYYY-MM-DDTHH:MM (IST)"),
            ),
            outputs = listOf("id"),
        ),
        ToolSignature(
            "create_reminder",
            "CREATE. Schedules a reminder (undoable).",
            listOf(
                ToolArg("at", true, "fire time YYYY-MM-DDTHH:MM (IST)"),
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
            "MUTATE (needs approval). Changes fields of an existing item.",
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
            "MUTATE (needs approval). Moves an item's due time.",
            listOf(
                ToolArg("id", true, "item id from CONTEXT or \$sN.id"),
                ToolArg("due", true, "new due time YYYY-MM-DDTHH:MM (IST)"),
            ),
        ),
        ToolSignature(
            "archive_item",
            "DELETE, soft (needs approval). Archives an item; undoable.",
            listOf(ToolArg("id", true, "item id from CONTEXT or \$sN.id")),
        ),
    )

    /**
     * Registry tools NOT shown to the LLM (no executor yet, or Desk EXTERNAL-local). Their args are
     * still checked by [StaticPlanChecker] when a plan (e.g. from a test planner) uses them.
     */
    val INTERNAL: List<ToolSignature> = listOf(
        ToolSignature("list_day", "READ.", listOf(ToolArg("day", false, "YYYY-MM-DD"))),
        ToolSignature("get_stats", "READ.", listOf(ToolArg("kind", false, "stat kind"))),
        ToolSignature("ask_user", "Ends the run with a question.", listOf(ToolArg("question", true, "question"))),
        ToolSignature("propose_plan", "CREATE.", listOf(ToolArg("day", false, "YYYY-MM-DD"))),
        ToolSignature("draft_reply", "CREATE.", listOf(ToolArg("text", true, "draft"), ToolArg("to", false, "recipient"))),
        ToolSignature("open_workspace", "EXTERNAL-local.", listOf(ToolArg("scriptId", false, "id"), ToolArg("workspace", false, "id"))),
        ToolSignature("run_script", "EXTERNAL-local.", listOf(ToolArg("scriptId", true, "allowlisted script id"))),
    )

    val ALL: List<ToolSignature> = EXPOSED + INTERNAL

    val BY_NAME: Map<String, ToolSignature> = ALL.associateBy { it.tool }

    /** Prompt block listing tools, args and outputs. */
    fun promptBlock(): String = buildString {
        for (sig in EXPOSED) {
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

    fun plannerGbnf(signatures: List<ToolSignature> = ToolSignatures.EXPOSED): String = buildString {
        append("root ::= \"{\" ws \"\\\"steps\\\":\" ws steps \",\" ws \"\\\"reply\\\":\" ws str ws \"}\"\n")
        append("steps ::= \"[\" ws ( step ( \",\" ws step ){0,")
        append(StaticPlanChecker.MAX_STEPS - 1)
        append("} )? ws \"]\"\n")
        append("step ::= ")
        append(signatures.joinToString(" | ") { ruleName(it.tool) })
        append('\n')
        for (sig in signatures) {
            append(ruleName(sig.tool)).append(" ::= \"{\" ws \"\\\"id\\\":\" ws stepid \",\" ws ")
            append("\"\\\"tool\\\":\" ws \"\\\"").append(sig.tool).append("\\\"\" \",\" ws ")
            append("\"\\\"args\\\":\" ws \"{\" ws ")
            sig.args.forEachIndexed { idx, a ->
                val kv = "\"\\\"${a.name}\\\":\" ws ${valueRule(sig, a)}"
                val piece = if (idx == 0) kv else "\",\" ws $kv"
                if (a.required || idx == 0) append(piece).append(' ') else append("( ").append(piece).append(" )? ")
            }
            append("ws \"}\" ws \"}\"\n")
            for (a in sig.args) {
                val values = a.enumValues ?: continue
                append(enumRuleName(sig, a)).append(" ::= ")
                append(values.joinToString(" | ") { "\"\\\"$it\\\"\"" })
                append('\n')
            }
        }
        append(COMMON.trimStart())
    }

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

    private fun valueRule(sig: ToolSignature, a: ToolArg): String =
        if (a.enumValues != null) enumRuleName(sig, a) else "str"
}
