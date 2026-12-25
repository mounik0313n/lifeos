package com.vaultflow.shared.night

import com.vaultflow.shared.engines.CandidateTask
import com.vaultflow.shared.engines.DayPlanner
import com.vaultflow.shared.engines.HabitSchedule
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.STATUS_ACTIVE
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.Items
import com.vaultflow.shared.store.MemoryProjector
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer

object MorningPackKind {
    const val FULL = "full"
    const val LITE = "lite"
}

object PackEntryKind {
    const val TOP_TASKS = "top_tasks"
    const val PLAN_PREVIEW = "plan_preview"
    const val HABITS_DUE = "habits_due"
    const val REMINDERS_TODAY = "reminders_today"
    const val YESTERDAY_STATS = "yesterday_stats"
    const val YESTERDAY_EPISODES = "yesterday_episodes"
    const val WARNINGS = "warnings"
}

/** One line of the Morning Pack. [caps] = provenance of the rows it was built from (badges in UI). */
@Serializable
data class PackEntry(
    val kind: String,
    val title: String,
    val detail: String = "",
    val caps: List<String> = emptyList(),
    val refId: String? = null,
)

data class MorningPackView(
    val day: String,
    val kind: String,
    val builtAt: Long,
    val entries: List<PackEntry>,
    val dismissed: Boolean,
)

/**
 * Morning Pack (ARCHITECTURE §11 job J, deadline 06:15). Stored device-local in `local_morning_pack`,
 * NOT event-sourced: it is a derived cache of read models + night results (rebuildable at any time),
 * copying titles into the immutable event log every day would only add redaction surface, sync of it is
 * not wired, and "dismissed for today" is per device. Every entry carries the caps of its sources.
 */
class MorningPackBuilder(
    private val database: VaultFlowDatabase,
    private val previewBuilder: PlanPreviewBuilder = PlanPreviewBuilder(database),
    private val planner: DayPlanner = DayPlanner(),
) {
    private val q = database.vaultFlowQueries
    private val g = database.goalsQueries
    private val n = database.nightQueries
    private val m = database.memoryQueries

    /** Builds and stores the pack for [packDay]. A rebuild keeps an earlier dismissal. */
    fun build(
        packDay: LocalDate,
        kind: String,
        nowMs: Long,
        stats: StepReport? = null,
        preview: PlanPreview? = null,
    ): List<PackEntry> {
        val entries = mutableListOf<PackEntry>()
        val dayStart = NightWindow.istDayStartMs(packDay)
        val dayEnd = NightWindow.istDayStartMs(packDay.plus(DatePeriod(days = 1)))

        // Top tasks: same score as the day planner (as of the pack day's start).
        val tasks = q.selectPlannableTasks().executeAsList()
        val linked = g.selectGoalLinkedProjectIds().executeAsList().toSet()
        val scored = tasks.map { row ->
            row to planner.scoreTask(
                CandidateTask(
                    id = row.id, title = row.title, estimateMin = row.estimate_min?.toInt() ?: 0,
                    priority = row.priority.toInt(), energyNeed = row.energy?.toInt() ?: DayPlanService.DEFAULT_ENERGY_NEED,
                    dueAtMs = row.due_at, createdAtMs = row.created_at,
                    goalLinked = row.project_id != null && row.project_id in linked, recentlyTouched = false,
                ),
                maxOf(nowMs, dayStart),
            )
        }.sortedWith(compareByDescending<Pair<Items, Double>> { it.second }.thenBy { it.first.id })
        for ((row, _) in scored.take(MAX_TASKS)) {
            entries += PackEntry(
                PackEntryKind.TOP_TASKS, row.title,
                detail = row.due_at?.let { "due " + fmt(it) } ?: "",
                caps = tags(row.caps), refId = row.id,
            )
        }

        val p = preview ?: runCatching { previewBuilder.preview(packDay) }.getOrNull()
        if (p != null) {
            for (b in p.blocks.take(MAX_BLOCKS)) {
                entries += PackEntry(PackEntryKind.PLAN_PREVIEW, b.title, "${hhmm(b.startAt)}–${hhmm(b.endAt)} ${b.kind}", b.caps, b.itemId)
            }
            if (p.blocks.isEmpty()) entries += PackEntry(PackEntryKind.PLAN_PREVIEW, "Nothing to plan yet", "", listOf("USER"))
            if (p.notTodayCount > 0) entries += PackEntry(PackEntryKind.PLAN_PREVIEW, "${p.notTodayCount} task(s) won't fit", "preview only — open Plan to commit", listOf("USER"))
        }

        val doneToday = g.selectHabitIdsDoneOnDay(packDay.toString()).executeAsList().toSet()
        for (h in g.selectVisibleHabits().executeAsList()) {
            if (h.status != STATUS_ACTIVE || !HabitSchedule.matches(h.schedule, packDay)) continue
            entries += PackEntry(PackEntryKind.HABITS_DUE, h.title, if (h.id in doneToday) "done" else "${h.duration_min} min", tags(h.caps), h.id)
        }

        for (r in q.selectActiveReminders().executeAsList()) {
            if (r.fire_at < dayStart || r.fire_at >= dayEnd) continue
            val item = r.item_id?.let { q.selectItemByIdRaw(it).executeAsOneOrNull() }
            entries += PackEntry(PackEntryKind.REMINDERS_TODAY, item?.title ?: "Reminder", hhmm(r.fire_at), tags(item?.caps), r.id)
        }

        if (stats != null) {
            entries += PackEntry(PackEntryKind.YESTERDAY_STATS, "Yesterday", stats.summary, listOf("USER"))
            val streaks = stats.data["streaks"]
            if (streaks != null) {
                runCatching {
                    EventCodec.json.decodeFromJsonElement(ListSerializer(StreakLine.serializer()), streaks)
                }.getOrNull()?.filter { it.streak > 1 }?.take(3)?.forEach {
                    entries += PackEntry(PackEntryKind.YESTERDAY_STATS, it.title, "streak ${it.streak}", listOf("USER"))
                }
            }
        }
        val yesterday = packDay.plus(DatePeriod(days = -1)).toString()
        for (ep in m.selectEpisodesForDay(yesterday).executeAsList().filter { it.archived == 0L }.sortedByDescending { it.importance }.take(MAX_EPISODES)) {
            entries += PackEntry(
                PackEntryKind.YESTERDAY_EPISODES, ep.summary.take(160),
                if (ep.summarizer == "reader") "summary by local LLM" else "deterministic summary",
                MemoryProjector.decodeList(ep.caps), ep.id,
            )
        }

        for (w in q.selectActiveWarnings().executeAsList().take(MAX_WARNINGS)) {
            entries += PackEntry(PackEntryKind.WARNINGS, w.message_code, w.kind, listOf("SYSTEM"), w.scope)
        }

        val json = EventCodec.json.encodeToString(ListSerializer(PackEntry.serializer()), entries)
        n.upsertMorningPack(packDay.toString(), nowMs, kind, json)
        return entries
    }

    fun load(packDay: LocalDate): MorningPackView? {
        val row = n.selectMorningPack(packDay.toString()).executeAsOneOrNull() ?: return null
        val entries = runCatching { EventCodec.json.decodeFromString(ListSerializer(PackEntry.serializer()), row.entries) }.getOrDefault(emptyList())
        return MorningPackView(row.day, row.kind, row.built_at, entries, row.dismissed_at != null)
    }

    fun dismiss(packDay: LocalDate, nowMs: Long) {
        n.dismissMorningPack(nowMs, packDay.toString())
    }

    /**
     * Dead-man (§14): at or after 06:15 IST with no pack for today, build a lite pack locally
     * (no night results). Returns true when it built one.
     */
    fun ensureDeadMan(nowMs: Long): Boolean {
        if (!NightWindow.isPastPackDeadline(nowMs)) return false
        val today = IstTime.toLocalDateTime(nowMs).date
        if (n.selectMorningPack(today.toString()).executeAsOneOrNull() != null) return false
        build(today, MorningPackKind.LITE, nowMs)
        return true
    }

    @Serializable
    private data class StreakLine(val title: String, val streak: Int)

    private fun tags(raw: String?): List<String> = EventCodec.decodeCaps(raw).map { it.tag }

    private fun hhmm(ms: Long): String = IstTime.toLocalDateTime(ms).let {
        it.hour.toString().padStart(2, '0') + ":" + it.minute.toString().padStart(2, '0')
    }

    private fun fmt(ms: Long): String = IstTime.toLocalDateTime(ms).let { "${it.date} ${hhmm(ms)}" }

    companion object {
        const val MAX_TASKS = 5
        const val MAX_BLOCKS = 8
        const val MAX_EPISODES = 4
        const val MAX_WARNINGS = 5
    }
}
