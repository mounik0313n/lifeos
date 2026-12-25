package com.vaultflow.shared.night

import com.vaultflow.shared.engines.HabitSchedule
import com.vaultflow.shared.engines.WorkSignalReader
import com.vaultflow.shared.events.CheckinRecordedPayload
import com.vaultflow.shared.events.EventCodec
import com.vaultflow.shared.events.FixedEventCreatedPayload
import com.vaultflow.shared.events.GoalCreatedPayload
import com.vaultflow.shared.events.HabitCheckinSetPayload
import com.vaultflow.shared.events.HabitCreatedPayload
import com.vaultflow.shared.events.ItemCreatedPayload
import com.vaultflow.shared.events.ItemDeletedPayload
import com.vaultflow.shared.events.ItemUpdatedPayload
import com.vaultflow.shared.events.PlanBlockProgressPayload
import com.vaultflow.shared.events.ProjectCreatedPayload
import com.vaultflow.shared.events.ReminderFiredPayload
import com.vaultflow.shared.events.STATUS_ACTIVE
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Hlc
import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.GoalsProjector
import com.vaultflow.shared.store.VaultFlowDatabase
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.plus
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Step A1 (ingest + normalize): the night's IST day of events → [ActivityRecord]s with provenance.
 * Titles come from the current read models; notes contribute their body (still tagged with the note's
 * caps, so it stays untrusted). System noise (plan proposals, agent runs, sync acks, memory events) is
 * not an activity. Work-sensor `signals` (Slice 6) are counted here and summarized by A3; window titles
 * never enter episodes.
 */
object ActivityIngest {
    private const val MAX_TEXT = 240

    fun records(db: VaultFlowDatabase, day: LocalDate): List<ActivityRecord> {
        val q = db.vaultFlowQueries
        val g = db.goalsQueries
        val from = NightWindow.istDayStartMs(day)
        val to = NightWindow.istDayStartMs(day.plus(DatePeriod(days = 1)))
        val rows = db.nightQueries.selectEventsBetweenHlc(hlcBound(from), hlcBound(to)).executeAsList()
        val out = mutableListOf<ActivityRecord>()
        for (e in rows) {
            val payload = runCatching { EventCodec.decodePayload(e.payload) }.getOrNull() ?: continue
            val at = Hlc.parse(e.hlc).wallMs
            val eventCaps = EventCodec.decodeCaps(e.caps)
            fun item(id: String?, kind: String) {
                val row = id?.let { q.selectItemByIdRaw(it).executeAsOneOrNull() } ?: return
                if (row.kind.isEmpty()) return
                val text = if (row.kind == "note" && row.body.isNotBlank()) "${row.title}: ${row.body}" else row.title
                out += ActivityRecord(
                    sourceId = e.id, at = at, kind = kind, text = text.take(MAX_TEXT),
                    entities = listOfNotNull(row.id, row.project_id),
                    caps = merge(eventCaps, EventCodec.decodeCaps(row.caps)), sensitivity = row.sensitivity,
                )
            }
            fun habit(id: String, kind: String) {
                val h = g.selectHabitById(id).executeAsOneOrNull() ?: return
                out += ActivityRecord(e.id, at, kind, h.title.take(MAX_TEXT), listOf(h.id), merge(eventCaps, EventCodec.decodeCaps(h.caps)))
            }
            when (payload) {
                is ItemCreatedPayload -> if (e.undo_of == null) item(e.entity_id, "${payload.snapshot.kind}.created")
                is ItemUpdatedPayload -> {
                    val doneNow = payload.changes["status"]?.after?.let { (it as? JsonPrimitive)?.content } == DayPlanService.STATUS_DONE
                    item(e.entity_id, if (doneNow) "task.done" else "item.updated")
                }
                is ItemDeletedPayload -> if (e.undo_of == null) item(e.entity_id, "item.deleted")
                is HabitCheckinSetPayload -> if (payload.after) habit(payload.habitId, "habit.done")
                is HabitCreatedPayload -> if (e.undo_of == null) habit(e.entity_id, "habit.created")
                is PlanBlockProgressPayload -> {
                    val status = payload.changes["status"]?.after?.let { (it as? JsonPrimitive)?.content } ?: continue
                    if (status == GoalsProjector.STATUS_PLANNED) continue
                    val block = q.selectPlanBlockById(e.entity_id).executeAsOneOrNull() ?: continue
                    val src = block.item_id ?: continue
                    if (block.kind == DayPlanService.KIND_HABIT) habit(src, "block.$status") else item(src, "block.$status")
                }
                is ReminderFiredPayload -> item(q.selectReminderById(payload.reminderId).executeAsOneOrNull()?.item_id, "reminder.fired")
                is CheckinRecordedPayload -> if (payload.kind == CheckinRecordedPayload.KIND_ENERGY) {
                    out += ActivityRecord(e.id, at, "energy", "energy ${payload.value}/5", listOf("checkin:energy"), eventCaps.map { it.tag })
                }
                is GoalCreatedPayload -> if (e.undo_of == null) {
                    val r = g.selectGoalById(e.entity_id).executeAsOneOrNull()
                    if (r != null) out += ActivityRecord(e.id, at, "goal.created", r.title.take(MAX_TEXT), listOf(r.id), merge(eventCaps, EventCodec.decodeCaps(r.caps)))
                }
                is ProjectCreatedPayload -> if (e.undo_of == null) {
                    val r = g.selectProjectById(e.entity_id).executeAsOneOrNull()
                    if (r != null) {
                        out += ActivityRecord(
                            e.id, at, "project.created", r.title.take(MAX_TEXT), listOfNotNull(r.id, r.goal_id),
                            merge(eventCaps, EventCodec.decodeCaps(r.caps)),
                        )
                    }
                }
                is FixedEventCreatedPayload -> if (e.undo_of == null) {
                    out += ActivityRecord(e.id, at, "meeting", payload.snapshot.title.take(MAX_TEXT), listOf(e.entity_id), eventCaps.map { it.tag })
                }
                else -> Unit
            }
        }
        return out
    }

    /** Fixed-width HLC lower bound for wall time [ms] (lexical order == HLC order). */
    fun hlcBound(ms: Long): String = ms.toString().padStart(15, '0')

    private fun merge(a: List<CapSource>, b: List<CapSource>): List<String> = CapSource.merge(a, b).map { it.tag }
}

/** Step A3: close the Desk work timeline (Slice 6 `work.activity` signals) into per-app / repo minutes. */
object WorkDaySummary {
    fun summarize(db: VaultFlowDatabase, day: LocalDate, nowMs: Long): StepOutcome {
        val from = NightWindow.istDayStartMs(day)
        val to = NightWindow.istDayStartMs(day.plus(DatePeriod(days = 1)))
        val acts = WorkSignalReader(db).activitiesBetween(from, to, nowMs)
        if (acts.isEmpty()) return StepOutcome.Done("no work signals for $day", buildJsonObject { put("workMinutes", 0) })
        val byRepo = acts.groupBy { it.repo ?: it.app }.mapValues { (_, v) -> v.sumOf { it.seconds } / 60 }
            .entries.sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key }).take(5)
        val total = acts.sumOf { it.seconds } / 60
        return StepOutcome.Done(
            "work $total min in ${acts.size} buckets",
            buildJsonObject {
                put("workMinutes", total)
                put("buckets", acts.size)
                put("top", buildJsonArray { for (e in byRepo) add(buildJsonObject { put("name", e.key); put("minutes", e.value) }) })
            },
        )
    }
}

/** Step B: deterministic day stats (plan adherence, tasks, habits + streaks, work minutes). */
object NightStats {
    fun compute(db: VaultFlowDatabase, day: LocalDate, records: List<ActivityRecord>, workMinutes: Int?): StepOutcome {
        val q = db.vaultFlowQueries
        val g = db.goalsQueries
        val dayStr = day.toString()
        val blocks = q.selectActivePlanBlocksForDay(dayStr).executeAsList()
        val progress = g.selectBlockProgressForDay("plan:$dayStr:%").executeAsList().associateBy { it.block_id }
        var done = 0
        var skipped = 0
        var started = 0
        var overrun = 0
        var untouched = 0
        for (b in blocks) {
            val p = progress[b.id]
            when (p?.status ?: GoalsProjector.STATUS_PLANNED) {
                GoalsProjector.STATUS_DONE -> {
                    done++
                    if ((p?.finished_at ?: 0L) > b.end_at) overrun++
                }
                GoalsProjector.STATUS_SKIPPED -> skipped++
                GoalsProjector.STATUS_STARTED -> started++
                else -> untouched++
            }
        }
        val tasksDone = records.count { it.kind == "task.done" }
        val captured = records.count { it.kind.endsWith(".created") && (it.kind.startsWith("task") || it.kind.startsWith("note")) }
        val habits = g.selectVisibleHabits().executeAsList().filter { it.status == STATUS_ACTIVE && HabitSchedule.matches(it.schedule, day) }
        val doneIds = g.selectHabitIdsDoneOnDay(dayStr).executeAsList().toSet()
        val streaks = habits.map { h ->
            val days = g.selectDoneHabitDays(h.id).executeAsList().mapNotNull { runCatching { LocalDate.parse(it) }.getOrNull() }.toSet()
            h.title to HabitSchedule.streak(h.schedule, days, day)
        }
        val adherence = if (blocks.isEmpty()) null else (done * 100) / blocks.size
        val summary = buildString {
            append("blocks ${blocks.size} (done $done, skipped $skipped, overrun $overrun); tasks done $tasksDone; ")
            append("habits ${habits.count { it.id in doneIds }}/${habits.size}")
            if (workMinutes != null) append("; work $workMinutes min")
        }
        return StepOutcome.Done(
            summary,
            buildJsonObject {
                put("blocks", blocks.size)
                put("blocksDone", done)
                put("blocksSkipped", skipped)
                put("blocksStarted", started)
                put("blocksOverrun", overrun)
                put("blocksUntouched", untouched)
                if (adherence != null) put("adherencePct", adherence)
                put("tasksDone", tasksDone)
                put("captured", captured)
                put("habitsDue", habits.size)
                put("habitsDone", habits.count { it.id in doneIds })
                put("streaks", buildJsonArray { for ((t, s) in streaks.sortedByDescending { it.second }.take(5)) add(buildJsonObject { put("title", t); put("streak", s) }) })
                if (workMinutes != null) put("workMinutes", workMinutes)
            },
        )
    }

    fun workMinutesOf(report: StepReport?): Int? = report?.data?.get("workMinutes")?.jsonPrimitive?.content?.toIntOrNull()
}
