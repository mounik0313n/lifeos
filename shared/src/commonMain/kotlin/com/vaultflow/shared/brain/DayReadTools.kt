package com.vaultflow.shared.brain

import com.vaultflow.shared.engines.HabitSchedule
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.STATUS_ACTIVE
import com.vaultflow.shared.events.SignalRecordedPayload
import com.vaultflow.shared.events.WorkActivityData
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.GoalsProjector
import com.vaultflow.shared.store.PlanDraftService
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime
import kotlinx.datetime.minus
import kotlinx.datetime.plus

/** One display line of a READ tool result. [trusted] = the source row is entirely USER provenance. */
data class ToolResultLine(val text: String, val trusted: Boolean)

/**
 * Deterministic result of a READ tool, shown to the owner under the reply (Ask tab). It is NEVER sent back to
 * the Planner (plan-then-execute, no agent loop) and never stored in `agent_runs`.
 */
data class ToolResult(
    val stepId: String,
    val tool: String,
    val summary: String,
    val lines: List<ToolResultLine>,
    /**
     * Real-model QA: the owner-facing answer built in code from the same rows (USER titles only; an untrusted
     * title is shown as "[from note]"). [ReplyComposer] uses it instead of the model's generic one-liner.
     */
    val answer: String? = null,
    /** Same, for "what's most urgent" requests: the single most urgent item first. */
    val urgentAnswer: String? = null,
)

/** A READ tool's output: Plan DSL fields (Cap-tagged as a whole) + the display result. */
data class ReadToolOutput(val value: TaggedValue<Map<String, String>>, val display: ToolResult)

/**
 * Slice 8d `list_day` / `get_stats` executors (ARCHITECTURE §5 READ tools). Pure reads over the read models.
 * - `list_day`: blocks / due tasks / reminders / habits of one IST day. Titles are joined from the SOURCE rows
 *   and the output caps are the union of those rows' caps, so a NOTE- or NOTIF-derived title stays untrusted
 *   (and an effect step fed from it is gated accordingly).
 * - `get_stats`: numbers only (counts, percentages, minutes), so its caps are `USER`.
 */
class DayReadTools(
    database: VaultFlowDatabase,
    private val clockNowMs: () -> Long,
) {
    private val profileReader = com.vaultflow.shared.onboarding.UserProfileReader(database) // Onboarding: wake-sleep window
    private val queries = database.vaultFlowQueries
    private val goalsQueries = database.goalsQueries
    private val toolQueries = database.brainToolsQueries
    private val workQueries = database.workQueries
    private val healthReader = com.vaultflow.shared.connectors.HealthDailyReader(database)
    private val usageReader = com.vaultflow.shared.connectors.UsageDailyReader(database)

    fun listDay(stepId: String, dayArg: String?, nowMs: Long = clockNowMs()): ReadToolOutput {
        val today = IstTime.toLocalDateTime(nowMs).date
        val day = PlanDraftService.resolveDay(dayArg, today) ?: today
        val dayStr = day.toString()
        val fromMs = atMinute(day, 0)
        val toMs = atMinute(day.plus(DatePeriod(days = 1)), 0)
        val caps = mutableSetOf<CapSource>()
        val lines = mutableListOf<ToolResultLine>()
        fun capsOf(raw: String): List<CapSource> = EventCodec.decodeCaps(raw)
        fun line(text: String, rowCaps: List<CapSource>) {
            caps += rowCaps
            lines += ToolResultLine(text, rowCaps.isNotEmpty() && rowCaps.all { it.isUser })
        }

        val habitRows = goalsQueries.selectVisibleHabits().executeAsList().filter { it.status == STATUS_ACTIVE }
        val habitById = habitRows.associateBy { it.id }
        val blocks = queries.selectActivePlanBlocksForDay(dayStr).executeAsList()
        var blockCount = 0
        for (b in blocks) {
            val src = b.item_id ?: continue
            val (title, rowCaps) = if (b.kind == DayPlanService.KIND_HABIT) {
                val h = habitById[src] ?: continue
                h.title to capsOf(h.caps)
            } else {
                val it = queries.selectItemById(src).executeAsOneOrNull()?.takeIf { r -> r.deleted == 0L } ?: continue
                it.title to capsOf(it.caps)
            }
            blockCount++
            line("${hhmm(b.start_at)}-${hhmm(b.end_at)} $title" + if (b.locked == 1L) " (locked)" else "", rowCaps)
        }
        val overdueRows = if (day == today) {
            toolQueries.selectOverdueOpenTasks(fromMs).executeAsList().map { DueRow(it.id, it.title, it.due_at, it.caps) }
        } else {
            emptyList()
        }
        val due = (overdueRows + toolQueries.selectOpenTasksDueBetween(fromMs, toMs).executeAsList().map { DueRow(it.id, it.title, it.due_at, it.caps) })
            .distinctBy { it.id }
        for (t in due) {
            val overdue = (t.due_at ?: 0L) < fromMs
            line("task: ${t.title} (" + (if (overdue) "overdue" else "due ${hhmm(t.due_at ?: 0L)}") + ")", capsOf(t.caps))
        }
        val reminders = toolQueries.selectActiveRemindersBetween(fromMs, toMs).executeAsList()
        for (r in reminders) {
            val item = r.item_id?.let { queries.selectItemById(it).executeAsOneOrNull() }
            line("reminder ${hhmm(r.fire_at)}" + (item?.let { ": ${it.title}" } ?: ""), item?.let { capsOf(it.caps) } ?: listOf(CapSource.USER))
        }
        val doneOnDay = goalsQueries.selectHabitIdsDoneOnDay(dayStr).executeAsList().toSet()
        val dueHabits = habitRows.filter { HabitSchedule.matches(it.schedule, day) }
        for (h in dueHabits) line("habit: ${h.title}" + if (h.id in doneOnDay) " (done)" else "", capsOf(h.caps))

        // QA #19 ("how much free time do I have today?"): deterministic free minutes in the planning day
        // (the owner's onboarding wake-sleep window, default 06:30-22:30) minus plan blocks and fixed events, from now on when the day is today.
        val profile = profileReader.dayProfile()
        val winStart = maxOf(atMinute(day, profile.dayStartMin), if (day == today) nowMs else Long.MIN_VALUE)
        val winEnd = atMinute(day, profile.dayEndMin)
        val busy = (blocks.map { it.start_at to it.end_at } +
            queries.selectActiveFixedEventsBetween(fromMs, toMs).executeAsList().map { it.start_at to it.end_at })
            .map { (a, b) -> maxOf(a, winStart) to minOf(b, winEnd) }.filter { it.first < it.second }.sortedBy { it.first }
        var busyMs = 0L
        var cursor = winStart
        for ((a, b) in busy) {
            val s0 = maxOf(a, cursor)
            if (b > s0) { busyMs += b - s0; cursor = b }
        }
        val freeMin = ((winEnd - winStart - busyMs).coerceAtLeast(0L) / 60_000L)
        val summary = "$dayStr: $blockCount plan blocks, ${due.size} tasks due, " +
            "${reminders.size} reminders, ${dueHabits.size} habits (${dueHabits.count { it.id in doneOnDay }} done), " +
            "free ${freeMin / 60}h ${freeMin % 60}m" + (if (day == today) " left until 22:30" else "")
        val outCaps = caps.ifEmpty { mutableSetOf(CapSource.USER) }

        // Real-model QA #1/#10 + E2E: the reply is built here from the same rows, not by the model.
        val isToday = day == today
        val overdueEntries = if (isToday) {
            due.filter { (it.due_at ?: 0L) < nowMs }.sortedBy { it.due_at ?: 0L }
                .map { Entry(it.due_at ?: 0L, safeTitle(it.title, capsOf(it.caps))) }
        } else {
            emptyList()
        }
        val next = upcoming(day, if (isToday) nowMs else Long.MIN_VALUE).filter { e -> overdueEntries.none { it.title == e.title } }
        val free = "${freeMin / 60}h ${freeMin % 60}m"
        val head = (if (isToday) "Today" else dayLabel(day)) + ": ${plural(due.size, "task")}, ${plural(blockCount, "plan block")}."
        val answer = buildString {
            if (isToday && overdueEntries.isEmpty() && next.isEmpty()) {
                val tomorrow = upcoming(today.plus(DatePeriod(days = 1)), Long.MIN_VALUE)
                append(
                    if (tomorrow.isEmpty()) {
                        "Nothing left today, and nothing planned for tomorrow yet."
                    } else {
                        "Nothing left today; tomorrow: " + tomorrow.take(3).joinToString(", ") { it.text() } + "."
                    },
                )
                if (freeMin > 0) append(" Free time left today: $free.")
            } else {
                append(head)
                if (overdueEntries.isNotEmpty()) append(" Overdue: " + overdueEntries.take(3).joinToString(", ") { "${it.title} (was due ${hhmm(it.atMs)})" } + ".")
                if (next.isNotEmpty()) append(" Next: " + next.take(3).joinToString(", ") { it.text() } + ".")
                append(if (isToday) " Free time left today: $free." else " Free time: $free.")
            }
        }
        // QA round 4 (#10): open tasks and reminders win over plan blocks, and habits come last
        // (overdue first, then the soonest due, then priority).
        val urgent = overdueEntries.firstOrNull()?.let { "Most urgent: ${it.title} (overdue, was due ${hhmm(it.atMs)})." }
            ?: mostUrgent(next)?.let { "Most urgent: ${it.title} (${hhmm(it.atMs)})." }
            ?: if (isToday) mostUrgent(upcoming(today.plus(DatePeriod(days = 1)), Long.MIN_VALUE))?.let { "Nothing urgent today. First thing tomorrow: ${it.title} (${hhmm(it.atMs)})." } else null
        val urgentAnswer = (urgent ?: "Nothing urgent.") + " " + answer

        val value = mapOf(
            "day" to dayStr,
            "blocks" to blockCount.toString(),
            "tasks" to due.size.toString(),
            "reminders" to reminders.size.toString(),
            "habits" to dueHabits.size.toString(),
            "summary" to summary,
            "free_minutes" to freeMin.toString(),
        )
        return ReadToolOutput(TaggedValue(value, outCaps), ToolResult(stepId, "list_day", summary, lines, answer = answer, urgentAnswer = urgentAnswer))
    }

    /** [rank]: 0 = open task / reminder, 1 = plan block of an item, 2 = habit block. */
    private class Entry(val atMs: Long, val title: String, val rank: Int = 0, val priority: Long = 0) {
        fun text(): String = "${hhmmOf(atMs)} $title"
    }

    private fun mostUrgent(entries: List<Entry>): Entry? =
        entries.minWithOrNull(compareBy<Entry> { it.rank }.thenBy { it.atMs }.thenByDescending { it.priority })

    /** Blocks (not yet ended), open tasks due and active reminders of [day] after [afterMs], earliest first, one per title. */
    private fun upcoming(day: LocalDate, afterMs: Long): List<Entry> {
        val fromMs = atMinute(day, 0)
        val toMs = atMinute(day.plus(DatePeriod(days = 1)), 0)
        val start = maxOf(fromMs, afterMs)
        val habits = goalsQueries.selectVisibleHabits().executeAsList().associateBy { it.id }
        val out = mutableListOf<Entry>()
        for (b in queries.selectActivePlanBlocksForDay(day.toString()).executeAsList()) {
            if (b.end_at <= afterMs) continue
            val src = b.item_id ?: continue
            val habit = b.kind == DayPlanService.KIND_HABIT
            val title = if (habit) {
                habits[src]?.let { safeTitle(it.title, EventCodec.decodeCaps(it.caps)) }
            } else {
                queries.selectItemById(src).executeAsOneOrNull()?.takeIf { it.deleted == 0L }?.let { safeTitle(it.title, EventCodec.decodeCaps(it.caps)) }
            } ?: continue
            out += Entry(b.start_at, title, rank = if (habit) 2 else 1)
        }
        if (start < toMs) {
            for (t in toolQueries.selectOpenTasksDueBetween(start, toMs).executeAsList()) {
                out += Entry(t.due_at, safeTitle(t.title, EventCodec.decodeCaps(t.caps)), rank = 0, priority = t.priority)
            }
            for (r in toolQueries.selectActiveRemindersBetween(start, toMs).executeAsList()) {
                val item = r.item_id?.let { queries.selectItemById(it).executeAsOneOrNull() } ?: continue
                out += Entry(r.fire_at, safeTitle(item.title, EventCodec.decodeCaps(item.caps)), rank = 0, priority = item.priority)
            }
        }
        // One entry per title; when a block and a task share it, the task/reminder rank wins.
        return out.sortedWith(compareBy<Entry> { it.atMs }.thenBy { it.rank })
            .groupBy { it.title.lowercase() }.values.map { g -> Entry(g.first().atMs, g.first().title, g.minOf { it.rank }, g.maxOf { it.priority }) }
            .sortedBy { it.atMs }
    }

    private fun safeTitle(title: String, caps: List<CapSource>): String = when {
        caps.isNotEmpty() && caps.all { it.isUser } -> title
        caps.any { it.tag.startsWith("NOTIF:") } -> "[from notification]"
        caps.any { it.tag.startsWith("NOTE:") } -> "[from note]"
        else -> "[from external content]"
    }

    private fun plural(n: Int, word: String): String = "$n $word" + if (n == 1) "" else "s"

    private fun dayLabel(day: LocalDate): String = FriendlyTime.date(day)

    fun getStats(stepId: String, range: String?, metric: String?, nowMs: Long = clockNowMs()): ReadToolOutput {
        val r = range?.lowercase()?.takeIf { it in ToolSignatures.STAT_RANGES } ?: "day"
        val m = metric?.lowercase()?.takeIf { it in ToolSignatures.STAT_METRICS } ?: "all"
        val today = IstTime.toLocalDateTime(nowMs).date
        val days = when (r) {
            "week" -> 7
            "month" -> 30
            else -> 1
        }
        val firstDay = today.minus(DatePeriod(days = days - 1))
        val fromMs = atMinute(firstDay, 0)
        val toMs = atMinute(today.plus(DatePeriod(days = 1)), 0)

        val tasksDone = toolQueries.countTasksDoneBetween(fromMs, toMs).executeAsOne()
        val blocks = toolQueries.selectActivePlanBlocksBetweenDays(firstDay.toString(), today.toString()).executeAsList()
        val progress = goalsQueries.selectAllBlockProgress().executeAsList().associateBy { it.block_id }
        val past = blocks.filter { it.end_at <= nowMs || progress[it.id]?.status == GoalsProjector.STATUS_DONE }
        val done = past.count { progress[it.id]?.status == GoalsProjector.STATUS_DONE }
        val skipped = blocks.count { progress[it.id]?.status == GoalsProjector.STATUS_SKIPPED }
        val overrun = blocks.count { b ->
            val p = progress[b.id]
            p?.status == GoalsProjector.STATUS_DONE && (p.finished_at ?: 0L) > b.end_at
        }
        val adherence = if (past.isEmpty()) 0 else (done * 100) / past.size
        val bestStreak = goalsQueries.selectVisibleHabits().executeAsList().filter { it.status == STATUS_ACTIVE }.maxOfOrNull { h ->
            val doneDays = goalsQueries.selectDoneHabitDays(h.id).executeAsList().mapNotNull { runCatching { LocalDate.parse(it) }.getOrNull() }.toSet()
            HabitSchedule.streak(h.schedule, doneDays, today)
        } ?: 0
        val workSeconds = workQueries.selectSignalsBetween(SignalRecordedPayload.KIND_WORK_ACTIVITY, fromMs, minOf(toMs, nowMs + 1), nowMs)
            .executeAsList()
            .sumOf { row ->
                runCatching { EventCodec.json.decodeFromString(WorkActivityData.serializer(), row.data_).seconds }.getOrDefault(0).toLong()
            }
        val workMinutes = workSeconds / 60

        val label = when (r) {
            "week" -> "last 7 days"
            "month" -> "last 30 days"
            else -> "today"
        }
        val captured = toolQueries.countItemsCreatedBetween(fromMs, toMs).executeAsOne()
        val baseParts = buildList {
            if (m == "all" || m == "tasks") add("$tasksDone tasks done")
            if (m == "all" || m == "tasks") add("$captured items captured")
            if (m == "all" || m == "adherence") add("plan adherence $adherence% ($done done, $skipped skipped, $overrun overran)")
            if (m == "all" || m == "habits") add("best habit streak $bestStreak")
            if (m == "all" || m == "work") add("$workMinutes work minutes")
        }
        // Connectors: Health Connect trend + phone screen time (numbers only). Present only when data exists;
        // then the value also carries the SENSOR caps, so it can never satisfy a USER-only gate.
        val connectorCaps = mutableSetOf<CapSource>()
        val trend = if (m == "all") healthReader.trend(nowMs, maxOf(days, 7)) else null
        val healthPart = trend?.let { t ->
            listOfNotNull(
                t.avgSleepMin?.let { "sleep ${com.vaultflow.shared.connectors.HealthDailyReader.hm(it)}" },
                t.avgSteps?.let { "$it steps" },
                t.avgRestingHr?.let { "resting HR $it" },
            ).takeIf { it.isNotEmpty() }?.joinToString(" · ", prefix = "health avg ${t.days}d: ")
        }
        val usageAvg = if (m == "all") usageReader.averageByCategory(nowMs, maxOf(days, 7)) else emptyMap()
        val screenMin = usageAvg.values.sum()
        val usagePart = if (screenMin > 0) {
            "screen time avg ${screenMin / 60}h ${screenMin % 60}m/day (social ${usageAvg["social"] ?: 0}m, video ${usageAvg["video"] ?: 0}m)"
        } else null
        val parts = baseParts + listOfNotNull(healthPart, usagePart)
        if (healthPart != null) connectorCaps += com.vaultflow.shared.connectors.HealthDailyReader.CAPS
        if (usagePart != null) connectorCaps += com.vaultflow.shared.connectors.ConnectorIds.caps(com.vaultflow.shared.connectors.ConnectorIds.USAGE)
        val summary = "$label: " + parts.joinToString(", ")
        val value = mapOf(
            "range" to r,
            "tasks_done" to tasksDone.toString(),
            "blocks_done" to done.toString(),
            "blocks_skipped" to skipped.toString(),
            "blocks_overrun" to overrun.toString(),
            "adherence_pct" to adherence.toString(),
            "best_streak" to bestStreak.toString(),
            "work_minutes" to workMinutes.toString(),
            "items_captured" to captured.toString(),
            "summary" to summary,
        ) + listOfNotNull(
            trend?.avgSleepMin?.let { "avg_sleep_min" to it.toString() },
            trend?.avgSteps?.let { "avg_steps" to it.toString() },
            usagePart?.let { "avg_screen_min" to screenMin.toString() },
        )
        val answer = label.replaceFirstChar { it.uppercase() } + ": " + parts.joinToString(", ") + "."
        // Numbers only: no title or text from any row, so the value is USER provenance.
        return ReadToolOutput(
            TaggedValue(value, setOf(CapSource.USER) + connectorCaps),
            ToolResult(stepId, "get_stats", summary, parts.map { ToolResultLine(it, trusted = true) }, answer = answer),
        )
    }

    private class DueRow(val id: String, val title: String, val due_at: Long?, val caps: String)

    private fun atMinute(day: LocalDate, minuteOfDay: Int): Long =
        IstTime.toEpochMs(LocalDateTime(day, LocalTime(minuteOfDay / 60, minuteOfDay % 60)))

    private fun hhmm(ms: Long): String = hhmmOf(ms)
}

private fun hhmmOf(ms: Long): String {
    val dt = IstTime.toLocalDateTime(ms)
    return "${dt.hour.toString().padStart(2, '0')}:${dt.minute.toString().padStart(2, '0')}"
}
