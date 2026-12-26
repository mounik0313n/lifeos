package com.vaultflow.shared.export

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlCursor
import app.cash.sqldelight.db.SqlDriver
import com.vaultflow.shared.model.IstTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Sensitive data classes (§12). Each one is exported only when the owner ticks its box (all OFF by default). */
enum class SensitiveClass { MONEY, HEALTH, INTIMATE }

data class ExportOptions(val include: Set<SensitiveClass> = emptySet())

/** Where export files go. [write] receives the full text of one file; the sink encodes it as UTF-8. */
fun interface ExportSink {
    fun write(fileName: String, text: String)
}

data class ExportReport(
    /** File name → data rows written (README not counted). */
    val files: Map<String, Int>,
    /** Table → why it was not exported. */
    val skipped: Map<String, String>,
    /** Rows dropped from exported tables because their `sensitivity` was not included. */
    val excludedRows: Int,
    /** Events dropped from `events.jsonl` (sensitive type, payload or entity). */
    val excludedEvents: Int,
)

/**
 * Readable export (product review pick #5): every synced read model as one CSV (RFC 4180, UTF-8 with BOM so
 * Excel shows Telugu / Hindi, CRLF), the event log as `events.jsonl` (header fields + decoded payload + the
 * exact payload text so each hash can be re-checked), and a README.
 *
 * Tables are DISCOVERED from `sqlite_master`, so read models added later (life / health) are exported too.
 * Never exported: `local_*` (device-local ops tables: sync secrets, keys, models, backups, jobs), search /
 * vector indexes, anything whose name looks like a secret. Sensitive tables (money / health / intimate by
 * name) and rows whose `sensitivity` column says so are left out unless [ExportOptions.include] has them.
 * Read-only: runs SELECT / PRAGMA table_info only.
 */
class ReadableExportBuilder(private val driver: SqlDriver) {

    fun export(options: ExportOptions, sink: ExportSink, nowMs: Long): ExportReport {
        val files = linkedMapOf<String, Int>()
        val skipped = linkedMapOf<String, String>()
        val excludedEntityIds = mutableSetOf<String>()
        var excludedRows = 0
        val excludedSensitivities = SensitiveClass.entries.filter { it !in options.include }.flatMap { sensitivityValues(it) }

        for (table in tableNames()) {
            val never = neverExportReason(table)
            if (never != null) {
                if (!table.startsWith("sqlite_")) skipped[table] = never
                continue
            }
            if (table == EVENTS) continue
            val cls = classifyTable(table)
            if (cls != null && cls !in options.include) {
                skipped[table] = "sensitive (${cls.name.lowercase()}): tick \"Include ${cls.name.lowercase()}\" to export it"
                continue
            }
            val cols = columns(table)
            if (cols.isEmpty()) continue
            val hasSensitivity = "sensitivity" in cols
            val where = if (hasSensitivity && excludedSensitivities.isNotEmpty()) {
                " WHERE sensitivity IS NULL OR sensitivity NOT IN (" + excludedSensitivities.joinToString(",") { sqlString(it) } + ")"
            } else ""
            if (where.isNotEmpty()) {
                val notWhere = " WHERE sensitivity IN (" + excludedSensitivities.joinToString(",") { sqlString(it) } + ")"
                excludedRows += queryLong("SELECT COUNT(*) FROM " + ident(table) + notWhere).toInt()
                if ("id" in cols) excludedEntityIds += queryStrings("SELECT CAST(id AS TEXT) FROM " + ident(table) + notWhere)
            }
            val timeCols = cols.filter(::isTimeColumn).toSet()
            val sb = StringBuilder(BOM)
            appendCsvRow(sb, cols.flatMap { c -> if (c in timeCols) listOf(c, c + "_ist") else listOf(c) })
            val select = "SELECT " + cols.joinToString(", ") { c ->
                "CASE typeof(${ident(c)}) WHEN 'blob' THEN (CASE WHEN length(${ident(c)}) <= $MAX_BLOB THEN 'hex:' || hex(${ident(c)}) " +
                    "ELSE '<' || length(${ident(c)}) || ' bytes omitted>' END) ELSE CAST(${ident(c)} AS TEXT) END"
            } + " FROM " + ident(table) + where + orderBy(cols)
            var n = 0
            driver.executeQuery(null, select, { cur ->
                while (cur.next().value) {
                    val values = mutableListOf<String>()
                    cols.forEachIndexed { i, c ->
                        val v = cur.getString(i) ?: ""
                        values += v
                        if (c in timeCols) values += istOrEmpty(v)
                    }
                    appendCsvRow(sb, values)
                    n++
                }
                QueryResult.Unit
            }, 0)
            val name = safeFileName(table) + ".csv"
            sink.write(name, sb.toString())
            files[name] = n
        }

        val (eventsText, eventCount, excludedEvents) = eventsJsonl(options, excludedEntityIds)
        sink.write(EVENTS_FILE, eventsText)
        files[EVENTS_FILE] = eventCount
        sink.write(README_FILE, readme(files, skipped, options, excludedRows, excludedEvents, nowMs))
        return ExportReport(files, skipped, excludedRows, excludedEvents)
    }

    private fun eventsJsonl(options: ExportOptions, excludedEntityIds: Set<String>): Triple<String, Int, Int> {
        val sb = StringBuilder()
        var n = 0
        var excluded = 0
        val excludedValues = SensitiveClass.entries.filter { it !in options.include }.flatMap { sensitivityValues(it) }.toSet()
        driver.executeQuery(
            null,
            "SELECT id, hlc, node, seq, v, type, entity, entity_id, actor, caps, undo_of, saga_id, hash, prev_hash, payload FROM events ORDER BY hlc ASC, id ASC",
            { cur ->
                while (cur.next().value) {
                    val type = cur.getString(5) ?: ""
                    val entityId = cur.getString(7) ?: ""
                    val bytes = cur.getBytes(14) ?: ByteArray(0)
                    val text = bytes.decodeToString()
                    val payload: JsonElement = runCatching { JSON.parseToJsonElement(text) }.getOrElse { JsonPrimitive(text) }
                    val cls = classifyEventType(type)
                    if ((cls != null && cls !in options.include) || entityId in excludedEntityIds || hasSensitivity(payload, excludedValues)) {
                        excluded++
                        continue
                    }
                    val hlc = cur.getString(1) ?: ""
                    val wall = hlc.substringBefore('-').toLongOrNull()
                    val obj = buildJsonObject {
                        put("id", cur.getString(0))
                        put("hlc", hlc)
                        put("wall_ms", wall)
                        put("wall_ist", wall?.let(::istText))
                        put("node", cur.getString(2))
                        put("seq", cur.getLong(3))
                        put("v", cur.getLong(4))
                        put("type", type)
                        put("entity", cur.getString(6))
                        put("entity_id", entityId)
                        put("actor", cur.getString(8))
                        put("caps", cur.getString(9))
                        put("undo_of", cur.getString(10))
                        put("saga_id", cur.getString(11))
                        put("hash", cur.getString(12))
                        put("prev_hash", cur.getString(13))
                        put("payload", payload)
                        put("payload_utf8", text)
                    }
                    sb.append(JSON.encodeToString(JsonObject.serializer(), obj)).append('\n')
                    n++
                }
                QueryResult.Unit
            },
            0,
        )
        return Triple(sb.toString(), n, excluded)
    }

    private fun readme(files: Map<String, Int>, skipped: Map<String, String>, options: ExportOptions, excludedRows: Int, excludedEvents: Int, nowMs: Long): String = buildString {
        val nl = "\r\n"
        append("${com.vaultflow.shared.AppBrand.NAME} export (readable)").append(nl)
        append("Created: ").append(istText(nowMs)).append(" IST (").append(nowMs).append(" UTC ms)").append(nl).append(nl)
        append("WARNING: these files are NOT encrypted. Anyone who can open this folder can read them.").append(nl)
        append("Keep them somewhere private, and delete them when you no longer need them.").append(nl).append(nl)
        append("FILES").append(nl)
        for ((name, rows) in files) {
            append("- ").append(name).append(" (").append(rows).append(if (name == EVENTS_FILE) " events" else " rows").append("): ")
            append(describe(name.removeSuffix(".csv"))).append(nl)
        }
        append("- ").append(README_FILE).append(": this file.").append(nl).append(nl)
        append("FORMAT").append(nl)
        append("- CSV: comma-separated, RFC 4180 quoting, UTF-8 with BOM (opens in Excel with Telugu / Hindi intact), CRLF line ends.").append(nl)
        append("- Times are stored as UTC epoch milliseconds; every time column also has a <name>_ist column (Asia/Kolkata, yyyy-MM-dd HH:mm:ss).").append(nl)
        append("- Money amounts are in paise (100 paise = 1 rupee).").append(nl)
        append("- Binary values are written as hex:<bytes>; values over ").append(MAX_BLOB).append(" bytes are omitted.").append(nl)
        append("- events.jsonl: one JSON object per line, oldest first. payload = the decoded event payload; payload_utf8 = the exact stored payload text,").append(nl)
        append("  so hash = SHA-256(header fields || payload bytes) can be re-checked. The event log is the source of truth; the CSVs are views of it.").append(nl).append(nl)
        append("SENSITIVE DATA").append(nl)
        for (c in SensitiveClass.entries) {
            append("- ").append(c.name.lowercase()).append(": ").append(if (c in options.include) "INCLUDED (you ticked it)" else "left out (not ticked)").append(nl)
        }
        if (excludedRows > 0) append("- ").append(excludedRows).append(" sensitive rows were left out of the CSVs.").append(nl)
        if (excludedEvents > 0) append("- ").append(excludedEvents).append(" sensitive events were left out of events.jsonl.").append(nl)
        append(nl).append("NOT EXPORTED").append(nl)
        append("- Encryption keys, sync pairing secrets, backups and model files are never exported.").append(nl)
        for ((t, why) in skipped) append("- ").append(t).append(": ").append(why).append(nl)
    }

    private fun describe(table: String): String = DESCRIPTIONS[table] ?: "read model \"$table\" (one row per record)."

    // ---------------------------------------------------------------- schema + SQL helpers

    private fun tableNames(): List<String> =
        queryStrings("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name")

    private fun columns(table: String): List<String> {
        val out = mutableListOf<String>()
        driver.executeQuery(null, "PRAGMA table_info(" + ident(table) + ")", { cur: SqlCursor ->
            while (cur.next().value) cur.getString(1)?.let { out += it }
            QueryResult.Unit
        }, 0)
        return out
    }

    private fun orderBy(cols: List<String>): String = when {
        "id" in cols -> " ORDER BY " + ident("id")
        cols.isNotEmpty() -> " ORDER BY " + ident(cols.first())
        else -> ""
    }

    private fun queryLong(sql: String): Long =
        driver.executeQuery(null, sql, { c -> QueryResult.Value(if (c.next().value) c.getLong(0) ?: 0L else 0L) }, 0).value

    private fun queryStrings(sql: String): List<String> =
        driver.executeQuery(null, sql, { c ->
            val out = mutableListOf<String>()
            while (c.next().value) c.getString(0)?.let { out += it }
            QueryResult.Value(out)
        }, 0).value

    companion object {
        const val EVENTS = "events"
        const val EVENTS_FILE = "events.jsonl"
        const val README_FILE = "README.txt"
        private const val BOM = "\uFEFF"
        private const val MAX_BLOB = 4096
        private val JSON = Json { encodeDefaults = true }

        private val DESCRIPTIONS = mapOf(
            "items" to "everything you captured: tasks, notes, events (kind, title, body, status, due_at, ...).",
            "goals" to "your goals.",
            "projects" to "your projects (optionally linked to a goal).",
            "habits" to "your habits and their schedule.",
            "habit_checkins" to "one row per habit per day you marked it done.",
            "checkins" to "energy / mood check-ins you logged.",
            "plan_blocks" to "day-plan blocks (start_at / end_at, what was planned, locked or not).",
            "plan_days" to "one row per planned day.",
            "plan_block_progress" to "started / done / skipped state of plan blocks.",
            "plan_drafts" to "plan drafts the assistant proposed.",
            "fixed_events" to "fixed calendar events the planner must work around.",
            "reminders" to "reminders (fire_at, repeat rule, cancelled or not).",
            "ledger" to "money movements seen in UPI notifications (amount_paise, debit/credit, payee, category).",
            "ledger_category_override" to "categories you corrected on single payments.",
            "money_settings" to "money settings: payee rules, monthly budgets (paise), assistant consent.",
            "people" to "people and how often you want to be in touch.",
            "signals" to "device signals (work activity, connectors), already minimised.",
            "episodes" to "memory episodes (daily summaries).",
            "facts" to "memory facts (subject, predicate, object, confidence).",
            "cards" to "cards shown to you (warnings, conflicts).",
            "clarify_cards" to "clarifying questions the app asked you.",
            "action_queue" to "assistant actions that waited for your approval (and your decision).",
            "agent_runs" to "assistant runs: the plan it made and the outcome.",
            "ask_requests" to "questions you asked on the phone that the laptop answered (text, status, reply).",
            "brain_versions" to "self-update candidates (prompts / thresholds) and their stage.",
            "brain_stage_history" to "stage changes of self-update candidates.",
        )

        /** Device-local / secret / index tables: never exported, whatever the options. */
        fun neverExportReason(table: String): String? {
            val t = table.lowercase()
            return when {
                t.startsWith("sqlite_") -> "SQLite internal"
                t.startsWith("local_") -> "device-local (not part of your synced data; may hold keys, secrets or caches)"
                t.contains("_fts") || t.endsWith("fts") -> "search index (rebuilt from items)"
                t.contains("vec") -> "vector index (rebuilt from items)"
                SECRET_WORDS.any { t.contains(it) } -> "may hold secrets"
                else -> null
            }
        }

        private val SECRET_WORDS = listOf("secret", "key", "identity", "passphrase", "token", "credential", "pairing")

        private val MONEY_WORDS = listOf("ledger", "money", "budget", "upi", "payment", "bank")
        private val HEALTH_WORDS = listOf(
            "health", "medical", "medic", "bmi", "vital", "body", "symptom", "medication", "condition", "sleep",
            "weight", "fitness", "workout", "nutrition", "meal", "food", "diet", "cycle",
        )
        private val INTIMATE_WORDS = listOf("intimate", "journal", "diary", "mood")

        fun classifyTable(table: String): SensitiveClass? = classifyName(table.lowercase())

        fun classifyEventType(type: String): SensitiveClass? = classifyName(type.lowercase().substringBefore('.'))

        /**
         * Final audit 2026-12-26: whole-word health names the substring list missed, so medication names and doses
         * (`med.*`, `dose.*`, `med_doses`), coach cards (missed-dose text) and workout logs (`life_logs`, `life.log.*`)
         * were exported with Health UNticked.
         */
        private val HEALTH_TOKENS = setOf("med", "meds", "dose", "doses", "coach", "life")

        private fun classifyName(n: String): SensitiveClass? = when {
            MONEY_WORDS.any { n.contains(it) } -> SensitiveClass.MONEY
            HEALTH_WORDS.any { n.contains(it) } || n.split('_', '.', '-').any { it in HEALTH_TOKENS } -> SensitiveClass.HEALTH
            INTIMATE_WORDS.any { n.contains(it) } -> SensitiveClass.INTIMATE
            else -> null
        }

        /** `sensitivity` column / payload values for one class. */
        fun sensitivityValues(c: SensitiveClass): List<String> = when (c) {
            SensitiveClass.MONEY -> listOf("money")
            SensitiveClass.HEALTH -> listOf("health")
            SensitiveClass.INTIMATE -> listOf("intimate")
        }

        private fun hasSensitivity(e: JsonElement, values: Set<String>): Boolean = when (e) {
            is JsonObject -> e.entries.any { (k, v) ->
                (k == "sensitivity" && v is JsonPrimitive && v.isString && v.content in values) || hasSensitivity(v, values)
            }
            is JsonArray -> e.any { hasSensitivity(it, values) }
            else -> false
        }

        /** Only `[a-z0-9_]`, never empty, never a path: a table name cannot escape the export folder. */
        fun safeFileName(name: String): String {
            val s = name.lowercase().map { if (it in 'a'..'z' || it in '0'..'9' || it == '_') it else '_' }.joinToString("").trim('_')
            return s.ifEmpty { "table" }.take(64)
        }

        fun ident(name: String): String = "\"" + name.replace("\"", "\"\"") + "\""

        private fun sqlString(v: String): String = "'" + v.replace("'", "''") + "'"

        fun isTimeColumn(c: String): Boolean {
            val n = c.lowercase()
            return n == "at" || n.endsWith("_at") || n.endsWith("_until") || n == "deadline" || n == "first_seen" ||
                n == "last_seen" || n == "last_fired" || n == "last_contact" || n == "fire_at"
        }

        private fun istOrEmpty(v: String): String {
            val ms = v.toLongOrNull() ?: return ""
            return if (ms in 100_000_000_000L..9_999_999_999_999L) istText(ms) else ""
        }

        fun istText(ms: Long): String {
            val d = IstTime.toLocalDateTime(ms)
            fun p(x: Int) = x.toString().padStart(2, '0')
            return "${d.year}-${p(d.month.ordinal + 1)}-${p(d.day)} ${p(d.hour)}:${p(d.minute)}:${p(d.second)}"
        }

        /** RFC 4180: quote when the value has a comma, quote, CR or LF (or edge spaces); double inner quotes. */
        fun csvField(v: String): String {
            val needs = v.any { it == ',' || it == '"' || it == '\n' || it == '\r' } || v.startsWith(' ') || v.endsWith(' ')
            return if (needs) "\"" + v.replace("\"", "\"\"") + "\"" else v
        }

        private fun appendCsvRow(sb: StringBuilder, values: List<String>) {
            values.forEachIndexed { i, v ->
                if (i > 0) sb.append(',')
                sb.append(csvField(v))
            }
            sb.append("\r\n")
        }
    }
}
