package com.vaultflow.shared.night

import com.vaultflow.shared.connectors.ConnectorIds
import com.vaultflow.shared.connectors.HealthDailyReader
import com.vaultflow.shared.connectors.UsageDailyReader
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
    /** QA §4: today's COMMITTED plan blocks (still ahead or running), joined live from `plan_blocks`. */
    const val PLAN_TODAY = "plan_today"
    const val HABITS_DUE = "habits_due"
    const val REMINDERS_TODAY = "reminders_today"
    const val YESTERDAY_STATS = "yesterday_stats"
    /** Day review: "Yesterday: 62% done" + tasks / carried / capacity (night-day-review). */
    const val YESTERDAY_REVIEW = "yesterday_review"
    const val YESTERDAY_EPISODES = "yesterday_episodes"
    const val WARNINGS = "warnings"
    /** Connectors: today's calendar meetings (titles are SENSOR:android.calendar provenance, display only). */
    const val MEETINGS_TODAY = "meetings_today"
    /** Connectors: last night's sleep + yesterday's steps / resting HR / active minutes (SENSOR:android.health). */
    const val HEALTH = "health"
    /** Connectors: yesterday's phone screen time by category (SENSOR:android.usage). */
    const val SCREEN_TIME = "screen_time"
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

        // QA §4: today's committed plan wins over a draft preview; a preview never shows blocks already over.
        val committed = liveBlockEntries(packDay, nowMs)
        // Day review: an open night draft for the pack day is the plan to show (it has the learned capacity).
        val nightDraft = if (committed == null) nightDraftEntries(packDay, nowMs) else null
        if (committed != null) {
            entries += committed
        } else if (nightDraft != null) {
            entries += nightDraft
        } else {
            val p = preview ?: runCatching { previewBuilder.preview(packDay) }.getOrNull()
            if (p != null) {
                val ahead = p.blocks.filter { it.endAt > nowMs }
                for (b in ahead.take(MAX_BLOCKS)) {
                    entries += PackEntry(PackEntryKind.PLAN_PREVIEW, b.title, "${hhmm(b.startAt)}–${hhmm(b.endAt)} ${b.kind}", b.caps, b.itemId)
                }
                when {
                    p.blocks.isEmpty() -> entries += PackEntry(PackEntryKind.PLAN_PREVIEW, "Nothing to plan yet", "", listOf("USER"))
                    ahead.isEmpty() -> entries += PackEntry(PackEntryKind.PLAN_PREVIEW, "No time left in today's draft", "open Plan to re-plan", listOf("USER"))
                }
                if (p.notTodayCount > 0) entries += PackEntry(PackEntryKind.PLAN_PREVIEW, "${p.notTodayCount} task(s) won't fit", "preview only — open Plan to commit", listOf("USER"))
            }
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

        entries += connectorEntries(packDay, nowMs, dayStart, dayEnd)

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
        // Day review: yesterday's numbers lead the briefing (numbers only, so USER provenance).
        database.dayReviewQueries.selectDayReview(yesterday).executeAsOneOrNull()?.let { row ->
            runCatching { EventCodec.json.decodeFromString(com.vaultflow.shared.events.DayReviewedPayload.serializer(), row.data_) }.getOrNull()
        }?.let { rv ->
            val head = rv.completionPct?.let { "Yesterday: $it% done" } ?: "Yesterday: ${rv.tasksDone + rv.unplannedDone} done"
            val parts = listOfNotNull(
                if (rv.tasksPlanned > 0) "${rv.tasksDone} of ${rv.tasksPlanned} tasks" else null,
                rv.carried.size.takeIf { it > 0 }?.let { "$it carried over" },
                rv.capacityNext?.let { "plan $it today" },
            )
            entries += PackEntry(PackEntryKind.YESTERDAY_REVIEW, head, parts.joinToString(" · "), listOf("USER"), rv.day)
        }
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

        val ordered = entries.sortedBy { if (it.kind == PackEntryKind.YESTERDAY_REVIEW) 0 else 1 } // Day review leads the briefing
        val json = EventCodec.json.encodeToString(ListSerializer(PackEntry.serializer()), ordered)
        n.upsertMorningPack(packDay.toString(), nowMs, kind, json)
        return ordered
    }

    /**
     * Loads the stored pack. With [nowMs], the plan section is made live (QA §4): when the day has committed
     * plan blocks they replace whatever plan lines the pack stored (a stale draft, or "Nothing to plan yet").
     */
    fun load(packDay: LocalDate, nowMs: Long? = null): MorningPackView? {
        val row = n.selectMorningPack(packDay.toString()).executeAsOneOrNull() ?: return null
        val stored = runCatching { EventCodec.json.decodeFromString(ListSerializer(PackEntry.serializer()), row.entries) }.getOrDefault(emptyList())
        val live = nowMs?.let { liveBlockEntries(packDay, it) }
        val entries = if (live == null) stored else {
            val planKinds = setOf(PackEntryKind.PLAN_PREVIEW, PackEntryKind.PLAN_TODAY)
            stored.filter { it.kind == PackEntryKind.YESTERDAY_REVIEW } + stored.filter { it.kind == PackEntryKind.TOP_TASKS } + live +
                stored.filter { it.kind != PackEntryKind.TOP_TASKS && it.kind != PackEntryKind.YESTERDAY_REVIEW && it.kind !in planKinds }
        }
        return MorningPackView(row.day, row.kind, row.built_at, entries, row.dismissed_at != null)
    }

    /** Committed blocks of [packDay] that are still running or ahead; null when the day has no committed plan. */
    private fun liveBlockEntries(packDay: LocalDate, nowMs: Long): List<PackEntry>? {
        val blocks = q.selectActivePlanBlocksForDay(packDay.toString()).executeAsList()
        if (blocks.isEmpty()) return null
        val ahead = blocks.filter { it.end_at > nowMs }
        if (ahead.isEmpty()) return listOf(PackEntry(PackEntryKind.PLAN_TODAY, "Today's plan is done", "", listOf("USER")))
        return ahead.take(MAX_BLOCKS).map { b ->
            val (title, caps) = if (b.kind == DayPlanService.KIND_HABIT) {
                b.item_id?.let { id -> g.selectHabitById(id).executeAsOneOrNull() }?.let { it.title to tags(it.caps) }
            } else {
                b.item_id?.let { id -> q.selectItemByIdRaw(id).executeAsOneOrNull() }?.let { it.title to tags(it.caps) }
            } ?: (b.title.ifEmpty { b.kind } to listOf("USER"))
            PackEntry(PackEntryKind.PLAN_TODAY, title, "${hhmm(b.start_at)}–${hhmm(b.end_at)} ${b.kind}", caps, b.item_id)
        }
    }

    /** Blocks of the OPEN night draft for [packDay] still ahead (null = no open night draft). Titles joined by id. */
    private fun nightDraftEntries(packDay: LocalDate, nowMs: Long): List<PackEntry>? {
        val row = database.brainToolsQueries.selectPlanDraftById(DayPlanService.nightDraftId(packDay.toString())).executeAsOneOrNull() ?: return null
        if (row.status != "draft" || row.day != packDay.toString()) return null
        val blocks = runCatching { EventCodec.json.decodeFromString(ListSerializer(com.vaultflow.shared.events.PlanBlockSnapshot.serializer()), row.blocks) }
            .getOrNull() ?: return null
        val ahead = blocks.filter { it.endAt > nowMs }.sortedBy { it.startAt }
        if (ahead.isEmpty()) return null
        return ahead.take(MAX_BLOCKS).map { b ->
            val (title, caps) = if (b.kind == DayPlanService.KIND_HABIT) {
                b.itemId?.let { id -> g.selectHabitById(id).executeAsOneOrNull() }?.let { it.title to tags(it.caps) }
            } else {
                b.itemId?.let { id -> q.selectItemByIdRaw(id).executeAsOneOrNull() }?.let { it.title to tags(it.caps) }
            } ?: (b.kind to listOf("USER"))
            PackEntry(PackEntryKind.PLAN_PREVIEW, title, "${hhmm(b.startAt)}–${hhmm(b.endAt)} ${b.kind}", caps, b.itemId)
        }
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

    /** Connectors (calendar, Health Connect, usage): numbers + meeting times; every line keeps its SENSOR caps. */
    private fun connectorEntries(packDay: LocalDate, nowMs: Long, dayStart: Long, dayEnd: Long): List<PackEntry> {
        val out = mutableListOf<PackEntry>()
        for (fe in q.selectActiveFixedEventsBetween(dayStart, dayEnd).executeAsList().take(MAX_MEETINGS)) {
            out += PackEntry(PackEntryKind.MEETINGS_TODAY, fe.title, "${hhmm(fe.start_at)}–${hhmm(fe.end_at)}", tags(fe.caps), fe.id)
        }
        val healthCaps = HealthDailyReader.CAPS.map { it.tag }
        val health = HealthDailyReader(database)
        val yesterday = packDay.plus(DatePeriod(days = -1))
        health.day(packDay, nowMs)?.sleepMin?.let {
            out += PackEntry(PackEntryKind.HEALTH, "Sleep last night", HealthDailyReader.hm(it) + if (it < HealthDailyReader.SHORT_SLEEP_MIN) " · plan keeps deep work in your peak" else "", healthCaps)
        }
        health.day(yesterday, nowMs)?.let { h ->
            val parts = listOfNotNull(
                h.steps?.let { "$it steps" },
                h.activeMin?.let { "$it active min" },
                h.restingHr?.let { "resting HR $it" },
            )
            if (parts.isNotEmpty()) out += PackEntry(PackEntryKind.HEALTH, "Yesterday", parts.joinToString(" · "), healthCaps)
        }
        val usage = UsageDailyReader(database).day(yesterday, nowMs)
        if (usage.totalMin > 0) {
            val cats = usage.byCategory.filter { it.value > 0 }.entries.sortedByDescending { it.value }
                .joinToString(" · ") { "${it.key} ${HealthDailyReader.hm(it.value)}" }
            out += PackEntry(PackEntryKind.SCREEN_TIME, "Screen time yesterday " + HealthDailyReader.hm(usage.totalMin), cats, ConnectorIds.caps(ConnectorIds.USAGE).map { it.tag })
        }
        return out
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
        const val MAX_MEETINGS = 6
    }
}
