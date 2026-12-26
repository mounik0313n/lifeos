package com.vaultflow.shared.ui

import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.datetime.LocalTime

data class GoalUiModel(
    val id: String,
    val title: String,
    val area: String,
    val metric: String,
    val target: String,
    val period: String,
    val archived: Boolean,
    /** Real progress (sleep / focus / skill / tasks / habits …) from [com.vaultflow.shared.goals.GoalProgressEngine]; null = none yet. */
    val progress: com.vaultflow.shared.goals.GoalProgress? = null,
    /** Measured progress from tracked data (a "Sleep 7 hours" goal: nights at goal this week), else null. */
    val measure: GoalMeasureUi? = null,
)

/** Progress measured from real data: [done] of [total] (e.g. 5 of 7 nights), shown as "5/7 nights ≥ 7h". */
data class GoalMeasureUi(val done: Int, val total: Int, val label: String)

data class ProjectUiModel(
    val id: String,
    val title: String,
    val goalId: String?,
    val area: String,
    val archived: Boolean,
    val deadline: Long?,
    val openTasks: Int,
    /** Done tasks in this project (0 = none yet); with [openTasks] it places the project on the board. */
    val doneTasks: Int = 0,
) {
    /** Board column: no open work and something done = Done; open and done = In progress; else To do. */
    val stage: ProjectStage get() = when {
        openTasks == 0 && doneTasks > 0 -> ProjectStage.DONE
        openTasks > 0 && doneTasks > 0 -> ProjectStage.IN_PROGRESS
        else -> ProjectStage.TODO
    }
}

enum class ProjectStage { TODO, IN_PROGRESS, DONE }

data class HabitUiModel(
    val id: String,
    val title: String,
    val schedule: String,
    val target: String,
    val durationMin: Int,
    val archived: Boolean,
    val scheduledToday: Boolean,
    val doneToday: Boolean,
    val streak: Int,
    /** This IST week, Monday first (empty = unknown; the row then shows no grid). */
    val week: List<com.vaultflow.shared.store.HabitWeekDay> = emptyList(),
)

/** Goals tab + task-editor state (Slice 5a). */
data class GoalsUiState(
    val goals: List<GoalUiModel> = emptyList(),
    val projects: List<ProjectUiModel> = emptyList(),
    val habits: List<HabitUiModel> = emptyList(),
    val message: String? = null,
)

/**
 * Slice 5a intents (goals / projects / habits / task editing / block Start-Done-Skip).
 * A sealed sub-family of [VaultFlowIntent]; handled in `GoalsIntents.kt`. Text fields are passed raw
 * and validated in the runtime / service so the UI stays dumb.
 */
sealed interface GoalsIntent : VaultFlowIntent {
    data class AddGoal(val title: String, val area: String, val metric: String, val target: String, val period: String) : GoalsIntent
    data class EditGoal(val goalId: String, val title: String, val area: String, val metric: String, val target: String, val period: String) : GoalsIntent
    data class SetGoalArchived(val goalId: String, val archived: Boolean) : GoalsIntent

    /** [deadline] is `YYYY-MM-DD` (IST) or empty. */
    data class AddProject(val title: String, val goalId: String?, val area: String, val deadline: String) : GoalsIntent
    data class EditProject(val projectId: String, val title: String, val goalId: String?, val area: String, val deadline: String) : GoalsIntent
    data class SetProjectArchived(val projectId: String, val archived: Boolean) : GoalsIntent

    /** [schedule]: `daily`, `weekdays`, or e.g. `mon,wed,fri`; [durationMin] minutes as text. */
    data class AddHabit(val title: String, val schedule: String, val target: String, val durationMin: String) : GoalsIntent
    data class EditHabit(val habitId: String, val title: String, val schedule: String, val target: String, val durationMin: String) : GoalsIntent
    data class SetHabitArchived(val habitId: String, val archived: Boolean) : GoalsIntent
    data class SetHabitDoneToday(val habitId: String, val done: Boolean) : GoalsIntent

    data class SetTaskDone(val itemId: String, val done: Boolean) : GoalsIntent

    /** [estimateMin] minutes as text (empty = default); [due] `YYYY-MM-DD HH:mm`, `YYYY-MM-DD`, a phrase like "kal 5 baje", or empty. */
    data class EditTask(
        val itemId: String,
        val priority: Int,
        val energy: Int?,
        val estimateMin: String,
        val due: String,
        val projectId: String?,
    ) : GoalsIntent

    /**
     * P0-1 full editor Save: [title] (blank refused), [body] notes, [priority] 1..3 or null = unchanged, [dueAt] from the
     * date picker (UTC ms; null = no date). One undoable `item.updated`.
     */
    data class SaveTask(
        val itemId: String,
        val title: String,
        val body: String,
        val priority: Int?,
        val energy: Int?,
        val estimateMin: String,
        val dueAt: Long?,
        val projectId: String?,
    ) : GoalsIntent

    /** P0-1: rename / edit notes only. */
    data class EditTaskText(val itemId: String, val title: String, val body: String) : GoalsIntent

    /** P0-1: Archive (status archived) or Restore (status open); undoable. */
    data class SetTaskArchived(val itemId: String, val archived: Boolean) : GoalsIntent

    /** P0-1: soft delete (`item.deleted` tombstone); undoable. */
    data class DeleteTask(val itemId: String) : GoalsIntent

    data class StartBlock(val blockId: String) : GoalsIntent
    data class DoneBlock(val blockId: String) : GoalsIntent
    data class SkipBlock(val blockId: String) : GoalsIntent

    data object DismissGoalsMessage : GoalsIntent
}

/** Plain-language text for Slice 5a rejection codes. */
object GoalsMessages {
    fun describe(code: String): String? = when (code) {
        "unchanged" -> null
        "title_required" -> "Give it a title."
        "goal_not_found" -> "That goal no longer exists."
        "project_not_found" -> "That project no longer exists."
        "habit_not_found" -> "That habit no longer exists."
        "item_not_found" -> "That task no longer exists."
        "bad_schedule" -> "Schedule must be daily, weekdays, or days like mon,wed,fri."
        "bad_duration" -> "Habit minutes must be 5 to 240."
        "bad_priority" -> "Priority must be 1 to 3."
        "bad_energy" -> "Energy must be 1 to 5."
        "bad_estimate" -> "Estimate must be 5 to 720 minutes."
        "bad_due" -> "Use a due date like 2026-12-31 18:00 (or leave it empty)."
        "bad_deadline" -> "Use a deadline like 2026-12-31 (or leave it empty)."
        "undo_conflict" -> "Can't undo: that was changed again since."
        "undo_refused" -> "That change can't be undone."
        else -> PlanMessages.describe(code)
    }
}

/** Strict IST date / date-time parsing for the editors (UTC ms out). */
object DateInput {
    /** `YYYY-MM-DD` → that IST day at 23:59, or null if invalid. */
    fun parseDayEnd(text: String): Long? {
        val d = runCatching { LocalDate.parse(text.trim()) }.getOrNull() ?: return null
        return IstTime.toEpochMs(LocalDateTime(d, LocalTime(23, 59)))
    }

    /** `YYYY-MM-DD HH:mm` (24 h, IST) → UTC ms, or `YYYY-MM-DD` → 23:59 IST; null if neither. */
    fun parseDateTime(text: String): Long? {
        val t = text.trim()
        val parts = t.split(' ').filter { it.isNotEmpty() }
        return when (parts.size) {
            1 -> parseDayEnd(parts[0])
            2 -> {
                val d = runCatching { LocalDate.parse(parts[0]) }.getOrNull() ?: return null
                val minute = IstFormatter.parseHhMm(parts[1]) ?: return null
                IstTime.toEpochMs(LocalDateTime(d, LocalTime(minute / 60, minute % 60)))
            }
            else -> null
        }
    }

    /** Inverse of [parseDateTime] for pre-filling editors: `YYYY-MM-DD HH:mm` in IST. */
    fun formatDateTime(epochMs: Long): String {
        val dt = IstTime.toLocalDateTime(epochMs)
        return "${dt.date} ${IstFormatter.formatTime(epochMs)}"
    }

    fun formatDate(epochMs: Long): String = IstTime.toLocalDateTime(epochMs).date.toString()
}
