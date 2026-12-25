package com.vaultflow.shared.ui

import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.daysUntil
import kotlinx.datetime.number

/**
 * Human-readable times for the UI (IST). Date-only dues are stored as 23:59 IST (see [DateInput]); they are shown
 * as "today" / "tomorrow" / "Fri 27 Dec", never as "23:59".
 */
object HumanFormat {
    private val DAYS = listOf("Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun")
    private val MONTHS = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

    /** True when [epochMs] is 23:59 IST, the stored form of a date-only due. */
    fun isDateOnly(epochMs: Long): Boolean {
        val dt = IstTime.toLocalDateTime(epochMs)
        return dt.hour == 23 && dt.minute == 59
    }

    /** "Fri 27 Dec" in IST. */
    fun dayLabel(epochMs: Long): String {
        val d = IstTime.toLocalDateTime(epochMs).date
        return "${DAYS[d.dayOfWeek.ordinal]} ${d.day} ${MONTHS[d.month.number - 1]}"
    }

    /** "today" / "tomorrow" / "yesterday" / "Fri 27 Dec" relative to [nowMs]. */
    fun relativeDay(epochMs: Long, nowMs: Long): String {
        val days = IstTime.toLocalDateTime(nowMs).date.daysUntil(IstTime.toLocalDateTime(epochMs).date)
        return when (days) {
            0 -> "today"
            1 -> "tomorrow"
            -1 -> "yesterday"
            else -> dayLabel(epochMs)
        }
    }

    /** Due label: "16:00" (today), "tomorrow 10:00", "Sat 26 Dec 10:00"; date-only → "today" / "tomorrow" / "Fri 27 Dec". */
    fun due(epochMs: Long, nowMs: Long?): String {
        if (nowMs == null) return if (isDateOnly(epochMs)) dayLabel(epochMs) else "${dayLabel(epochMs)} ${IstFormatter.formatTime(epochMs)}"
        val day = relativeDay(epochMs, nowMs)
        if (isDateOnly(epochMs)) return day
        return if (day == "today") IstFormatter.formatTime(epochMs) else "$day ${IstFormatter.formatTime(epochMs)}"
    }

    /**
     * First-week jargon fix: the ONE friendly date formatter for the core screens (Now, Inbox, task editor, plan
     * drafts): "Today 5:30 PM", "Tomorrow 9:00 AM", "Yesterday 6:00 PM", "Fri 27 Dec 10:00 AM"; date-only dues →
     * "Today" / "Tomorrow" / "Fri 27 Dec". Without a clock: "Fri 27 Dec 10:00 AM".
     */
    fun friendly(epochMs: Long, nowMs: Long?): String {
        val day = if (nowMs == null) dayLabel(epochMs) else relativeDay(epochMs, nowMs).replaceFirstChar { it.uppercase() }
        if (isDateOnly(epochMs)) return day
        val t = IstTime.toLocalDateTime(epochMs)
        return "$day ${clock12(t.hour, t.minute)}"
    }

    /** A `YYYY-MM-DD` plan day → "Today" / "Tomorrow" / "Fri 27 Dec" (the raw text when it does not parse). */
    fun friendlyDay(isoDay: String, nowMs: Long?): String {
        val d = runCatching { kotlinx.datetime.LocalDate.parse(isoDay) }.getOrNull() ?: return isoDay
        val label = "${DAYS[d.dayOfWeek.ordinal]} ${d.day} ${MONTHS[d.month.number - 1]}"
        if (nowMs == null) return label
        return when (IstTime.toLocalDateTime(nowMs).date.daysUntil(d)) {
            0 -> "Today"
            1 -> "Tomorrow"
            -1 -> "Yesterday"
            else -> label
        }
    }

    /** "5:30 PM" (12-hour, the friendly form; the timeline keeps 24-hour). */
    fun clock12(hour: Int, minute: Int): String {
        val h12 = if (hour % 12 == 0) 12 else hour % 12
        return "$h12:${minute.toString().padStart(2, '0')} ${if (hour < 12) "AM" else "PM"}"
    }

    /** Task priority 1..3 in words (never "P2"); 0 / unknown → null (no chip). */
    fun priority(p: Int): String? = when (p) {
        1 -> "Low priority"
        2 -> "Medium priority"
        3 -> "High priority"
        else -> null
    }

    /** Short priority words for a 3-way picker. */
    fun priorityShort(p: Int): String = when (p) {
        1 -> "Low"
        2 -> "Medium"
        3 -> "High"
        else -> p.toString()
    }

    /** Energy 1..5 in words (Very low … High). */
    fun energy(e: Int): String = when (e) {
        1 -> "Very low"
        2 -> "Low"
        3 -> "OK"
        4 -> "Good"
        5 -> "High"
        else -> e.toString()
    }

    /** Approval risk code (LOW / MEDIUM / HIGH, or an effect) as a plain phrase, never "Risk medium". */
    fun risk(code: String): String = when (code.uppercase()) {
        "LOW", "READ", "CREATE" -> "Adds something new"
        "MEDIUM", "MUTATE" -> "Changes your data"
        else -> "Check this carefully"
    }

    /** The sentence under an approval: what happens if you say yes. */
    fun riskDetail(code: String): String = when (code.uppercase()) {
        "LOW", "READ", "CREATE" -> "You can undo it."
        "MEDIUM", "MUTATE" -> "Changes something you have. You can undo it."
        else -> "Part of this came from outside content (a note or notification). You can undo it."
    }

    /** A date-only due is overdue only once its day has passed. */
    fun isOverdue(epochMs: Long, nowMs: Long?): Boolean =
        nowMs != null && epochMs < nowMs && !(isDateOnly(epochMs) && IstFormatter.isSameLocalDay(epochMs, nowMs))

    /** Plain words for an agent step outcome code. */
    fun outcome(code: String): String = when (code.lowercase()) {
        "committed", "auto-committed", "allow", "done" -> "done"
        "read" -> "looked up"
        "queued", "queued for approval", "ask", "needs_approval" -> "waiting for your OK"
        "gate_reject", "deny", "rejected" -> "blocked"
        "planner_failed", "planner_unavailable", "failed" -> "couldn't finish"
        else -> code.replace('_', ' ').replace(Regex("\\s*\\[[A-Z_]+]"), "")
    }

    /** Plain words for a tool name ("create_reminder" → "Set a reminder"). */
    fun tool(name: String): String = when (name) {
        "search_vault" -> "Searched your vault"
        "get_item" -> "Opened an item"
        "list_day" -> "Checked your day"
        "get_stats" -> "Looked at your stats"
        "query_reader" -> "Read a note safely"
        "create_item" -> "Add a task"
        "log_checkin" -> "Log a check-in"
        "create_reminder" -> "Set a reminder"
        "propose_plan" -> "Draft a plan"
        "update_item" -> "Edit a task"
        "reschedule" -> "Move to a new time"
        "archive_item" -> "Archive an item"
        "draft_reply" -> "Draft a reply"
        "open_workspace" -> "Open a workspace"
        "run_script" -> "Run a script"
        "ask_user" -> "Ask you a question"
        else -> name.replace('_', ' ').replaceFirstChar { it.uppercase() }
    }

    /** "from a notification" style provenance for untrusted sources; null when everything came from the owner. */
    fun source(sources: List<String>): String? {
        val other = sources.filter { it != "USER" }.map { it.substringBefore(':').lowercase() }.distinct()
        if (other.isEmpty()) return null
        return "from " + other.joinToString(" + ") {
            when (it) {
                "notif" -> "a notification"
                "ocr" -> "a scan"
                "note" -> "a note"
                "reader" -> "the reader"
                else -> it
            }
        }
    }

    private val ISO_MINUTE = Regex("""(\d{4}-\d{2}-\d{2})[T ](\d{2}:\d{2})(\s*IST)?""")
    private val EPOCH_MS = Regex("""^\d{12,14}$""")

    private fun fieldLabel(key: String): String? = when (key.trim().lowercase().replace("_", "")) {
        "due", "dueat" -> "Due"
        "scheduled", "scheduledat" -> "Scheduled"
        "title" -> "Title"
        "priority" -> "Priority"
        "status" -> "Status"
        "energy" -> "Energy"
        "estimatemin", "estimate" -> "Estimate (min)"
        "body" -> "Notes"
        "area" -> "Area"
        "projectid", "project" -> "Project"
        "kind" -> "Type"
        else -> null
    }

    /** Times inside a line ("2026-12-29T11:30 IST") → "Mon 29 Dec 11:30" / "tomorrow 11:30". */
    fun times(text: String, nowMs: Long?): String = ISO_MINUTE.replace(text) { m ->
        DateInput.parseDateTime("${m.groupValues[1]} ${m.groupValues[2]}")?.let { due(it, nowMs) } ?: m.value
    }

    /** Approval diff line: `scheduled_at: 1767000000000` → `Scheduled: Mon 29 Dec 11:30`. */
    fun diffLine(line: String, nowMs: Long?): String {
        val colon = line.indexOf(':')
        if (colon <= 0) return times(line, nowMs)
        val key = line.substring(0, colon)
        val label = fieldLabel(key) ?: return times(line, nowMs)
        var value = line.substring(colon + 1).trim()
        if (EPOCH_MS.matches(value)) value.toLongOrNull()?.let { value = due(it, nowMs) }
        return "$label: ${times(value, nowMs)}"
    }
}