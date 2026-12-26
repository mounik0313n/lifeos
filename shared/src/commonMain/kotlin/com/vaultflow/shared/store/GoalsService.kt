package com.vaultflow.shared.store

import com.vaultflow.shared.engines.HabitSchedule
import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.events.GoalSnapshot
import com.vaultflow.shared.events.HabitSnapshot
import com.vaultflow.shared.events.ProjectSnapshot
import com.vaultflow.shared.events.STATUS_ACTIVE
import com.vaultflow.shared.events.STATUS_ARCHIVED
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/** Read-only view of goals, projects and habits (Goals tab). */
data class GoalsView(
    val goals: List<GoalView>,
    val projects: List<ProjectView>,
    val habits: List<HabitView>,
)

data class GoalView(
    val id: String,
    val title: String,
    val area: String,
    val metric: String,
    val target: String,
    val period: String,
    val status: String,
    /** Real progress from the owner's data (sleep, focus, skill practice, tasks, habits…); null = not computed. */
    val progress: com.vaultflow.shared.goals.GoalProgress? = null,
)

data class ProjectView(
    val id: String,
    val title: String,
    val goalId: String?,
    val area: String,
    val status: String,
    val deadline: Long?,
    val openTasks: Int,
    /** Tasks in this project marked done (To do / In progress / Done board). */
    val doneTasks: Int = 0,
)

/** One day of a habit's current week (Mon..Sun, IST): scheduled that day, done that day, and whether it is today. */
data class HabitWeekDay(val scheduled: Boolean, val done: Boolean, val today: Boolean)

data class HabitView(
    val id: String,
    val title: String,
    val schedule: String,
    val target: String,
    val durationMin: Int,
    val status: String,
    val scheduledToday: Boolean,
    val doneToday: Boolean,
    val streak: Int,
    /** This IST week, Monday first (7 entries). */
    val week: List<HabitWeekDay> = emptyList(),
)

/** Desired task fields from the item editor (full state; only changed fields become an event). */
data class TaskEdit(
    /** 1..3, or null = leave the stored priority as it is (captures start at 0 = "Normal"). */
    val priority: Int?,
    val energy: Int?,
    val estimateMin: Int?,
    val dueAt: Long?,
    val projectId: String?,
    /** P0-1: new title (trimmed; blank is refused) or null = unchanged. */
    val title: String? = null,
    /** P0-1: new notes (trailing blanks trimmed) or null = unchanged. */
    val body: String? = null,
)

/**
 * Slice 5a planning inputs as event-sourced, editable data (ARCHITECTURE §2.2, §8):
 * goals, projects (optionally under a goal), habits + daily check-ins, and the task essentials
 * (done / reopen, priority 1–3, energy 1–5, estimate, due, project). Every change is ONE Undoable event
 * through [EventStore.append] with per-field before/after; an unchanged edit appends nothing.
 */
class GoalsService(
    database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
) {
    private val queries = database.vaultFlowQueries
    private val q = database.goalsQueries

    /** Goal progress (visual-revamp-rest): read-only, computed from life read models + habit check-ins. */
    private val progressReader = com.vaultflow.shared.goals.GoalProgressReader(database, com.vaultflow.shared.life.CoachEngine(database, eventStore, clockNowMs))

    // ---- goals ----
    suspend fun createGoal(s: GoalSnapshot): PlanEditResult {
        val clean = s.copy(title = s.title.trim(), area = s.area.trim(), metric = s.metric.trim(), target = s.target.trim(), period = s.period.trim())
        if (clean.title.isEmpty()) return PlanEditResult.Rejected("title_required")
        return append(GoalsCommand.CreateGoal(Id.uuidv7(clockNowMs()), clean.copy(status = STATUS_ACTIVE)))
    }

    suspend fun editGoal(goalId: String, s: GoalSnapshot): PlanEditResult {
        val r = q.selectGoalById(goalId).executeAsOneOrNull()?.takeIf { it.deleted == 0L } ?: return PlanEditResult.Rejected("goal_not_found")
        if (s.title.isBlank()) return PlanEditResult.Rejected("title_required")
        val changes = diff(
            "title" to (r.title to s.title.trim()),
            "area" to (r.area to s.area.trim()),
            "metric" to (r.metric to s.metric.trim()),
            "target" to (r.target to s.target.trim()),
            "period" to (r.period to s.period.trim()),
        )
        return if (changes.isEmpty()) PlanEditResult.Rejected("unchanged") else append(GoalsCommand.UpdateGoal(Id(goalId), changes))
    }

    suspend fun setGoalArchived(goalId: String, archived: Boolean): PlanEditResult {
        val r = q.selectGoalById(goalId).executeAsOneOrNull()?.takeIf { it.deleted == 0L } ?: return PlanEditResult.Rejected("goal_not_found")
        val changes = diff("status" to (r.status to if (archived) STATUS_ARCHIVED else STATUS_ACTIVE))
        return if (changes.isEmpty()) PlanEditResult.Rejected("unchanged") else append(GoalsCommand.UpdateGoal(Id(goalId), changes))
    }

    // ---- projects ----
    suspend fun createProject(s: ProjectSnapshot): PlanEditResult {
        if (s.title.isBlank()) return PlanEditResult.Rejected("title_required")
        if (s.goalId != null && !goalExists(s.goalId)) return PlanEditResult.Rejected("goal_not_found")
        return append(GoalsCommand.CreateProject(Id.uuidv7(clockNowMs()), s.copy(title = s.title.trim(), area = s.area.trim(), status = STATUS_ACTIVE)))
    }

    suspend fun editProject(projectId: String, s: ProjectSnapshot): PlanEditResult {
        val r = q.selectProjectById(projectId).executeAsOneOrNull()?.takeIf { it.deleted == 0L } ?: return PlanEditResult.Rejected("project_not_found")
        if (s.title.isBlank()) return PlanEditResult.Rejected("title_required")
        if (s.goalId != null && !goalExists(s.goalId)) return PlanEditResult.Rejected("goal_not_found")
        val changes = buildMap {
            putAll(diff("title" to (r.title to s.title.trim()), "area" to (r.area to s.area.trim())))
            if (r.goal_id != s.goalId) put("goalId", FieldChange(r.goal_id.json(), s.goalId.json()))
            if (r.deadline != s.deadline) put("deadline", FieldChange(r.deadline.json(), s.deadline.json()))
        }
        return if (changes.isEmpty()) PlanEditResult.Rejected("unchanged") else append(GoalsCommand.UpdateProject(Id(projectId), changes))
    }

    suspend fun setProjectArchived(projectId: String, archived: Boolean): PlanEditResult {
        val r = q.selectProjectById(projectId).executeAsOneOrNull()?.takeIf { it.deleted == 0L } ?: return PlanEditResult.Rejected("project_not_found")
        val changes = diff("status" to (r.status to if (archived) STATUS_ARCHIVED else STATUS_ACTIVE))
        return if (changes.isEmpty()) PlanEditResult.Rejected("unchanged") else append(GoalsCommand.UpdateProject(Id(projectId), changes))
    }

    // ---- habits ----
    suspend fun createHabit(s: HabitSnapshot): PlanEditResult {
        if (s.title.isBlank()) return PlanEditResult.Rejected("title_required")
        val schedule = HabitSchedule.normalize(s.schedule) ?: return PlanEditResult.Rejected("bad_schedule")
        if (s.durationMin !in HABIT_MIN_RANGE) return PlanEditResult.Rejected("bad_duration")
        return append(
            GoalsCommand.CreateHabit(
                Id.uuidv7(clockNowMs()),
                s.copy(title = s.title.trim(), schedule = schedule, target = s.target.trim(), status = STATUS_ACTIVE),
            ),
        )
    }

    suspend fun editHabit(habitId: String, s: HabitSnapshot): PlanEditResult {
        val r = q.selectHabitById(habitId).executeAsOneOrNull()?.takeIf { it.deleted == 0L } ?: return PlanEditResult.Rejected("habit_not_found")
        if (s.title.isBlank()) return PlanEditResult.Rejected("title_required")
        val schedule = HabitSchedule.normalize(s.schedule) ?: return PlanEditResult.Rejected("bad_schedule")
        if (s.durationMin !in HABIT_MIN_RANGE) return PlanEditResult.Rejected("bad_duration")
        val changes = buildMap {
            putAll(diff("title" to (r.title to s.title.trim()), "schedule" to (r.schedule to schedule), "target" to (r.target to s.target.trim())))
            if (r.duration_min != s.durationMin.toLong()) put("durationMin", FieldChange(JsonPrimitive(r.duration_min), JsonPrimitive(s.durationMin.toLong())))
        }
        return if (changes.isEmpty()) PlanEditResult.Rejected("unchanged") else append(GoalsCommand.UpdateHabit(Id(habitId), changes))
    }

    suspend fun setHabitArchived(habitId: String, archived: Boolean): PlanEditResult {
        val r = q.selectHabitById(habitId).executeAsOneOrNull()?.takeIf { it.deleted == 0L } ?: return PlanEditResult.Rejected("habit_not_found")
        val changes = diff("status" to (r.status to if (archived) STATUS_ARCHIVED else STATUS_ACTIVE))
        return if (changes.isEmpty()) PlanEditResult.Rejected("unchanged") else append(GoalsCommand.UpdateHabit(Id(habitId), changes))
    }

    /** "Done today" toggle for the IST calendar day of now. */
    suspend fun setHabitDoneToday(habitId: String, done: Boolean): PlanEditResult {
        q.selectHabitById(habitId).executeAsOneOrNull()?.takeIf { it.deleted == 0L } ?: return PlanEditResult.Rejected("habit_not_found")
        val day = today().toString()
        val current = q.selectHabitCheckinById(GoalsCommand.habitCheckinId(habitId, day)).executeAsOneOrNull()?.done == 1L
        if (current == done) return PlanEditResult.Rejected("unchanged")
        return append(GoalsCommand.SetHabitCheckin(habitId, day, before = current, after = done))
    }

    // ---- task essentials (items.status / priority / energy / estimate_min / due_at / project_id) ----
    suspend fun setTaskDone(itemId: String, done: Boolean): PlanEditResult {
        val r = queries.selectItemById(itemId).executeAsOneOrNull()?.takeIf { it.deleted == 0L } ?: return PlanEditResult.Rejected("item_not_found")
        val target = if (done) DayPlanService.STATUS_DONE else STATUS_OPEN
        if (r.status == target) return PlanEditResult.Rejected("unchanged")
        return append(Command.UpdateItem(Id(itemId), mapOf("status" to FieldChange(JsonPrimitive(r.status), JsonPrimitive(target)))))
    }

    suspend fun editTask(itemId: String, e: TaskEdit): PlanEditResult {
        val r = queries.selectItemById(itemId).executeAsOneOrNull()?.takeIf { it.deleted == 0L } ?: return PlanEditResult.Rejected("item_not_found")
        if (e.priority != null && e.priority !in 1..3) return PlanEditResult.Rejected("bad_priority")
        val title = e.title?.trim()
        if (title != null && title.isEmpty()) return PlanEditResult.Rejected("title_required")
        val body = e.body?.trimEnd()
        if (e.energy != null && e.energy !in 1..5) return PlanEditResult.Rejected("bad_energy")
        if (e.estimateMin != null && e.estimateMin !in ESTIMATE_RANGE) return PlanEditResult.Rejected("bad_estimate")
        if (e.projectId != null && q.selectProjectById(e.projectId).executeAsOneOrNull()?.takeIf { it.deleted == 0L } == null) {
            return PlanEditResult.Rejected("project_not_found")
        }
        val changes = buildMap {
            if (title != null && r.title != title) put("title", FieldChange(JsonPrimitive(r.title), JsonPrimitive(title)))
            if (body != null && r.body != body) put("body", FieldChange(JsonPrimitive(r.body), JsonPrimitive(body)))
            if (e.priority != null && r.priority != e.priority.toLong()) put("priority", FieldChange(JsonPrimitive(r.priority), JsonPrimitive(e.priority.toLong())))
            if (r.energy != e.energy?.toLong()) put("energy", FieldChange(r.energy.json(), e.energy?.toLong().json()))
            if (r.estimate_min != e.estimateMin?.toLong()) put("estimateMin", FieldChange(r.estimate_min.json(), e.estimateMin?.toLong().json()))
            if (r.due_at != e.dueAt) put("dueAt", FieldChange(r.due_at.json(), e.dueAt.json()))
            if (r.project_id != e.projectId) put("projectId", FieldChange(r.project_id.json(), e.projectId.json()))
        }
        if (changes.isEmpty()) return PlanEditResult.Rejected("unchanged")
        // Audit 2026-12-26 #4: the one-shot reminder at the old due moves with it, in the same undoable batch.
        val follow = if ("dueAt" in changes) ReminderFollow.commands(queries, itemId, r.due_at, e.dueAt, clockNowMs()) else null
        if (follow == null || follow.commands.isEmpty()) return append(Command.UpdateItem(Id(itemId), changes))
        return appendBatch(listOf(Command.UpdateItem(Id(itemId), changes)) + follow.commands)
    }

    /** P0-1: rename / re-write the notes only (one undoable `item.updated`; blank title refused). */
    suspend fun editTaskText(itemId: String, title: String, body: String): PlanEditResult {
        val r = queries.selectItemById(itemId).executeAsOneOrNull()?.takeIf { it.deleted == 0L } ?: return PlanEditResult.Rejected("item_not_found")
        val t = title.trim()
        if (t.isEmpty()) return PlanEditResult.Rejected("title_required")
        val changes = diff("title" to (r.title to t), "body" to (r.body to body.trimEnd()))
        return if (changes.isEmpty()) PlanEditResult.Rejected("unchanged") else append(Command.UpdateItem(Id(itemId), changes))
    }

    /**
     * P0-1: Archive = `items.status` → `archived` (an undoable `item.updated`; the old status comes back on undo).
     * Archived tasks leave Now / Inbox / the planner and their one-shot reminders stop arming; Vault search still finds them.
     * Restore sets the status back to open.
     */
    suspend fun setTaskArchived(itemId: String, archived: Boolean): PlanEditResult {
        val r = queries.selectItemById(itemId).executeAsOneOrNull()?.takeIf { it.deleted == 0L } ?: return PlanEditResult.Rejected("item_not_found")
        val target = if (archived) STATUS_ARCHIVED else STATUS_OPEN
        if (r.status == target || (!archived && r.status != STATUS_ARCHIVED)) return PlanEditResult.Rejected("unchanged")
        return append(Command.UpdateItem(Id(itemId), mapOf("status" to FieldChange(JsonPrimitive(r.status), JsonPrimitive(target)))))
    }

    /** P0-1: Delete = the existing soft delete (`item.deleted` tombstone, the same path as the `archive_item` tool); undo restores it. */
    suspend fun deleteTask(itemId: String): PlanEditResult {
        val r = queries.selectItemById(itemId).executeAsOneOrNull()?.takeIf { it.deleted == 0L } ?: return PlanEditResult.Rejected("item_not_found")
        val snapshot = com.vaultflow.shared.events.ItemSnapshot(
            kind = r.kind,
            title = r.title,
            body = r.body,
            area = r.area,
            projectId = r.project_id,
            status = r.status,
            priority = r.priority.toInt(),
            energy = r.energy?.toInt(),
            estimateMin = r.estimate_min?.toInt(),
            dueAt = r.due_at,
            scheduledAt = r.scheduled_at,
            sensitivity = r.sensitivity,
        )
        return append(Command.DeleteItem(Id(itemId), snapshot))
    }

    /** True if [itemId] (a task, or a habit for [kind] = habit) has a not-yet-started block today (`task_done` re-plan). */
    fun hasFutureBlockToday(itemId: String, kind: String = DayPlanService.KIND_TASK, nowMs: Long = clockNowMs()): Boolean =
        queries.selectActivePlanBlocksForDay(today(nowMs).toString()).executeAsList()
            .any { it.item_id == itemId && it.kind == kind && it.start_at >= nowMs }

    fun view(nowMs: Long = clockNowMs()): GoalsView {
        val today = today(nowMs)
        val openTasksByProject = queries.selectPlannableTasks().executeAsList().mapNotNull { it.project_id }.groupingBy { it }.eachCount()
        val doneTasksByProject = q.countDoneTasksByProject().executeAsList().associate { r -> r.project_id to r.n.toInt() }
        val monday = today.minus(DatePeriod(days = today.dayOfWeek.ordinal))
        val projects = q.selectVisibleProjects().executeAsList().map {
            ProjectView(it.id, it.title, it.goal_id, it.area, it.status, it.deadline, openTasksByProject[it.id] ?: 0, doneTasksByProject[it.id] ?: 0)
        }
        val goalRows = q.selectVisibleGoals().executeAsList()
        val progress = runCatching {
            progressReader.progress(
                goalRows.filter { it.status == STATUS_ACTIVE }.map { g ->
                    val mine = projects.filter { it.goalId == g.id && it.status == STATUS_ACTIVE }
                    g.id to com.vaultflow.shared.goals.GoalInput(g.title, g.area, g.metric, g.target, g.period, mine.sumOf { it.doneTasks }, mine.sumOf { it.doneTasks + it.openTasks })
                },
                nowMs,
            )
        }.getOrElse { emptyMap() } // progress is display-only: a read failure never hides the goals themselves
        return GoalsView(
            goals = goalRows.map { GoalView(it.id, it.title, it.area, it.metric, it.target, it.period, it.status, progress[it.id]) },
            projects = projects,
            habits = q.selectVisibleHabits().executeAsList().map { h ->
                val doneDays = q.selectDoneHabitDays(h.id).executeAsList().mapNotNull { runCatching { LocalDate.parse(it) }.getOrNull() }.toSet()
                HabitView(
                    id = h.id,
                    title = h.title,
                    schedule = h.schedule,
                    target = h.target,
                    durationMin = h.duration_min.toInt(),
                    status = h.status,
                    scheduledToday = HabitSchedule.matches(h.schedule, today),
                    doneToday = today in doneDays,
                    streak = HabitSchedule.streak(h.schedule, doneDays, today),
                    week = (0 until 7).map { i ->
                        val d = monday.plus(DatePeriod(days = i))
                        HabitWeekDay(scheduled = HabitSchedule.matches(h.schedule, d), done = d in doneDays, today = d == today)
                    },
                )
            },
        )
    }

    private fun today(nowMs: Long = clockNowMs()): LocalDate = IstTime.toLocalDateTime(nowMs).date

    private fun goalExists(goalId: String): Boolean =
        q.selectGoalById(goalId).executeAsOneOrNull()?.let { it.deleted == 0L && it.title.isNotEmpty() } == true

    private suspend fun append(cmd: Command): PlanEditResult =
        when (val out = eventStore.append(listOf(cmd), Actor.USER).single()) {
            is AppendOutcome.Applied -> PlanEditResult.Applied(out.event.id)
            is AppendOutcome.Conflict -> PlanEditResult.Rejected("conflict")
            is AppendOutcome.Refused -> PlanEditResult.Rejected(out.reason)
        }

    /** One transaction + one saga; the first event is the undo anchor, the rest are undone with it. */
    private suspend fun appendBatch(cmds: List<Command>): PlanEditResult {
        val outs = eventStore.append(cmds, Actor.USER, sagaId = Id.uuidv7(clockNowMs()))
        val applied = outs.filterIsInstance<AppendOutcome.Applied>().map { it.event.id }
        return when (val first = outs.first()) {
            is AppendOutcome.Applied -> PlanEditResult.Applied(first.event.id, alsoUndo = applied.drop(1))
            is AppendOutcome.Conflict -> PlanEditResult.Rejected("conflict")
            is AppendOutcome.Refused -> PlanEditResult.Rejected(first.reason)
        }
    }

    private fun diff(vararg fields: Pair<String, Pair<String, String>>): Map<String, FieldChange> =
        fields.filter { (_, v) -> v.first != v.second }
            .associate { (k, v) -> k to FieldChange(JsonPrimitive(v.first), JsonPrimitive(v.second)) }

    private fun Long?.json(): JsonElement? = this?.let(::JsonPrimitive)
    private fun String?.json(): JsonElement? = this?.let(::JsonPrimitive)

    companion object {
        const val STATUS_OPEN = "open"
        val HABIT_MIN_RANGE = 5..240
        val ESTIMATE_RANGE = 5..720
    }
}
