package com.vaultflow.shared.connectors.takeout

import com.vaultflow.shared.events.EventCodec
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** One text file of a Takeout export: '/'-separated path inside the export + UTF-8 text. */
data class TakeoutFile(val path: String, val text: String)

enum class TakeoutKind { TASKS, CALENDAR, KEEP, FIT_SUMMARY, FIT_DAY, CONTACTS }

/**
 * Which Takeout files we read. Only these are ever loaded; everything else in the export (Photos, Drive, Mail,
 * thousands of metadata JSONs) is skipped without reading its bytes.
 */
object TakeoutPaths {
    private val dayCsv = Regex("""^\d{4}-\d{2}-\d{2}\.csv$""")

    fun normalize(path: String): String = path.replace('\\', '/').trim('/')

    /** Cheap name-only pre-filter (before any bytes are read). */
    fun isCandidate(path: String): Boolean = kindOf(path) != null

    fun kindOf(path: String): TakeoutKind? {
        val p = normalize(path).lowercase()
        val segs = p.split('/')
        val name = segs.last()
        val dirs = segs.dropLast(1)
        return when {
            name.endsWith(".ics") -> TakeoutKind.CALENDAR
            name.endsWith(".vcf") -> TakeoutKind.CONTACTS
            name.endsWith(".json") && dirs.any { it == "tasks" } -> TakeoutKind.TASKS
            name.endsWith(".json") && dirs.any { it == "keep" } -> TakeoutKind.KEEP
            name.endsWith(".csv") && dirs.any { it == "fit" || it == "google fit" } ->
                when {
                    dayCsv.matches(name) -> TakeoutKind.FIT_DAY
                    name.startsWith("daily") -> TakeoutKind.FIT_SUMMARY
                    else -> null
                }
            else -> null
        }
    }
}

private fun JsonObject.str(k: String): String? = (this[k] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
private fun JsonObject.bool(k: String): Boolean = (this[k] as? JsonPrimitive)?.booleanOrNull ?: false
private fun JsonObject.long(k: String): Long? = (this[k] as? JsonPrimitive)?.let { it.longOrNull ?: it.contentOrNull?.toLongOrNull() }
private fun parseJson(text: String): JsonElement? = runCatching { EventCodec.json.parseToJsonElement(text.removePrefix("\uFEFF")) }.getOrNull()

// ---------------------------------------------------------------- Google Tasks

data class TakeoutTask(
    val listId: String,
    val taskId: String,
    val title: String,
    val notes: String,
    /** IST calendar day (`YYYY-MM-DD`); Google Tasks due dates carry no time. */
    val dueDay: String?,
    val completed: Boolean,
)

/** `Tasks/Tasks.json`: `{"items":[{taskList, "items":[task…]}…]}`; deleted tasks skipped, completed kept as done. */
object GoogleTasksParser {
    const val MAX_TITLE = 200
    const val MAX_NOTES = 4_000

    fun parse(text: String): List<TakeoutTask>? {
        val root = parseJson(text) as? JsonObject ?: return null
        val lists = root["items"] as? JsonArray ?: return null
        val out = ArrayList<TakeoutTask>()
        for (l in lists) {
            val list = l as? JsonObject ?: continue
            val listId = list.str("id") ?: list.str("title") ?: "list"
            for (t in (list["items"] as? JsonArray).orEmpty()) {
                val task = t as? JsonObject ?: continue
                if (task.bool("deleted")) continue
                val title = ContentLines.clean(task.str("title").orEmpty(), MAX_TITLE)
                if (title.isEmpty()) continue
                val due = task.str("due")?.take(10)?.takeIf { runCatching { LocalDate.parse(it) }.isSuccess }
                out += TakeoutTask(
                    listId = listId,
                    taskId = task.str("id") ?: (title + "|" + due.orEmpty()),
                    title = title,
                    notes = ContentLines.clean(task.str("notes").orEmpty(), MAX_NOTES),
                    dueDay = due,
                    completed = task.str("status") == "completed" || task.str("completed") != null,
                )
            }
        }
        return out
    }
}

// ---------------------------------------------------------------- Google Keep

data class TakeoutNote(val key: String, val title: String, val body: String)

/** One `Keep/<note>.json`. Trashed notes skipped; checklists become `[x] item` lines. */
object GoogleKeepParser {
    const val MAX_TITLE = 120
    const val MAX_BODY = 8_000

    fun parse(path: String, text: String): TakeoutNote? {
        val o = parseJson(text) as? JsonObject ?: return null
        if (o.bool("isTrashed")) return null
        if (!o.containsKey("textContent") && !o.containsKey("listContent") && !o.containsKey("title")) return null
        val lines = buildList {
            o.str("textContent")?.let { add(it) }
            for (li in (o["listContent"] as? JsonArray).orEmpty()) {
                val item = li as? JsonObject ?: continue
                val t = item.str("text").orEmpty()
                if (t.isNotBlank()) add((if (item.bool("isChecked")) "[x] " else "[ ] ") + t)
            }
        }
        val body = ContentLines.clean(lines.joinToString("\n"), MAX_BODY)
        val title = ContentLines.clean(o.str("title").orEmpty(), MAX_TITLE).ifEmpty { body.lineSequence().firstOrNull().orEmpty().take(80) }
        if (title.isEmpty() && body.isEmpty()) return null
        val created = o.long("createdTimestampUsec")
        val key = if (created != null && created > 0) "c:$created" else "p:" + TakeoutPaths.normalize(path).substringAfterLast('/')
        return TakeoutNote(key, title.ifEmpty { "Keep note" }, body)
    }
}

// ---------------------------------------------------------------- Google Fit

/** One IST day of Fit aggregates, same fields as the Health Connect `health.daily` signal. */
data class FitDay(val day: String, val steps: Long?, val activeMin: Long?, val sleepMin: Long?, val restingHr: Long?)

/**
 * Fit `Daily activity metrics` CSVs. The summary file has one row per day (`Date` column); per-day files
 * (`YYYY-MM-DD.csv`, 15-minute rows) are summed. Columns are matched by header name; unknown columns ignored.
 */
object GoogleFitCsvParser {
    fun parseSummary(text: String): List<FitDay> {
        val rows = csv(text)
        val header = rows.firstOrNull()?.map { it.trim().lowercase() } ?: return emptyList()
        val iDate = header.indexOf("date").takeIf { it >= 0 } ?: return emptyList()
        val cols = Columns(header)
        return rows.drop(1).mapNotNull { r ->
            val day = r.getOrNull(iDate)?.trim()?.takeIf { runCatching { LocalDate.parse(it) }.isSuccess } ?: return@mapNotNull null
            FitDay(day, cols.num(r, cols.steps), cols.num(r, cols.move), cols.num(r, cols.sleep)?.let(cols::sleepToMin), null)
                .takeIf { it.steps != null || it.activeMin != null || it.sleepMin != null }
        }
    }

    fun parseDay(path: String, text: String): FitDay? {
        val day = TakeoutPaths.normalize(path).substringAfterLast('/').removeSuffix(".csv")
        if (runCatching { LocalDate.parse(day) }.isFailure) return null
        val rows = csv(text)
        val header = rows.firstOrNull()?.map { it.trim().lowercase() } ?: return null
        val cols = Columns(header)
        var steps: Long? = null
        var move: Long? = null
        for (r in rows.drop(1)) {
            cols.num(r, cols.steps)?.let { steps = (steps ?: 0L) + it }
            cols.num(r, cols.move)?.let { move = (move ?: 0L) + it }
        }
        return FitDay(day, steps, move, null, null).takeIf { it.steps != null || it.activeMin != null }
    }

    private class Columns(header: List<String>) {
        val steps = header.indexOfFirst { it == "step count" || it == "steps" }
        val move = header.indexOfFirst { it.startsWith("move minutes") }
        val sleep = header.indexOfFirst { it.startsWith("sleep") }
        private val sleepInMs = sleep >= 0 && header[sleep].contains("(ms)")

        fun num(r: List<String>, i: Int): Long? =
            if (i < 0) null else r.getOrNull(i)?.trim()?.takeIf { it.isNotEmpty() }?.toDoubleOrNull()?.takeIf { it >= 0 }?.toLong()

        fun sleepToMin(v: Long): Long = if (sleepInMs) v / 60_000L else v
    }

    /** RFC 4180-ish: quoted fields, doubled quotes, CRLF. */
    internal fun csv(text: String): List<List<String>> {
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val cur = StringBuilder()
        var inQ = false
        var i = 0
        val s = text.removePrefix("\uFEFF")
        while (i < s.length) {
            val c = s[i]
            when {
                inQ && c == '"' && i + 1 < s.length && s[i + 1] == '"' -> { cur.append('"'); i++ }
                c == '"' -> inQ = !inQ
                !inQ && c == ',' -> { row += cur.toString(); cur.clear() }
                !inQ && (c == '\n' || c == '\r') -> {
                    if (c == '\r' && i + 1 < s.length && s[i + 1] == '\n') i++
                    row += cur.toString(); cur.clear()
                    if (row.any { it.isNotEmpty() }) rows += row
                    row = ArrayList()
                }
                else -> cur.append(c)
            }
            i++
        }
        row += cur.toString()
        if (row.any { it.isNotEmpty() }) rows += row
        return rows
    }
}

// ---------------------------------------------------------------- Contacts (vCard)

data class TakeoutContact(val name: String, val relation: String?, val phone: String?, val email: String?)

/**
 * Google Contacts `.vcf` (vCard 3.0, also 2.1 quoted-printable). Name from FN (else N); relation only from a
 * Google contact label that is a relation word (Family / Friends / Coworkers); first TEL / EMAIL parsed but the
 * importer keeps them only when the owner opted in.
 */
object VcfParser {
    const val MAX_NAME = 80
    private val RELATIONS = mapOf(
        "family" to "family", "friends" to "friend", "friend" to "friend",
        "coworkers" to "coworker", "co-workers" to "coworker", "colleagues" to "coworker", "work" to "coworker",
    )

    fun parse(text: String): List<TakeoutContact> {
        val out = ArrayList<TakeoutContact>()
        var cur: MutableList<ContentLine>? = null
        for (line in ContentLines.unfold(text)) {
            val p = ContentLines.parse(line) ?: continue
            when {
                p.name == "BEGIN" && p.value.trim().equals("VCARD", ignoreCase = true) -> cur = ArrayList()
                p.name == "END" && p.value.trim().equals("VCARD", ignoreCase = true) -> { cur?.let { card(it)?.let(out::add) }; cur = null }
                cur != null -> cur += p
            }
        }
        return out
    }

    private fun card(props: List<ContentLine>): TakeoutContact? {
        val fn = props.firstOrNull { it.name == "FN" }?.value?.let(ContentLines::unescapeText)
        val n = props.firstOrNull { it.name == "N" }?.value?.let { v ->
            val parts = ContentLines.splitUnescaped(v, ';').map { ContentLines.unescapeText(it).trim() }
            listOf(parts.getOrNull(3), parts.getOrNull(1), parts.getOrNull(2), parts.getOrNull(0), parts.getOrNull(4))
                .filterNot { it.isNullOrBlank() }.joinToString(" ")
        }
        val name = ContentLines.clean(fn?.takeIf { it.isNotBlank() } ?: n.orEmpty(), MAX_NAME).replace('\n', ' ')
        if (name.isEmpty()) return null
        val relation = props.filter { it.name == "CATEGORIES" }
            .flatMap { ContentLines.splitUnescaped(it.value, ',') }
            .firstNotNullOfOrNull { RELATIONS[ContentLines.unescapeText(it).trim().lowercase()] }
        val phone = props.firstOrNull { it.name == "TEL" }?.value?.trim()?.filter { it.isDigit() || it == '+' }?.take(20)?.takeIf { it.length >= 3 }
        val email = props.firstOrNull { it.name == "EMAIL" }?.value?.trim()?.take(120)?.takeIf { it.contains('@') && !it.contains(' ') }
        return TakeoutContact(name, relation, phone, email)
    }
}
