package com.vaultflow.shared.ui

import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Slice 5a part of [VaultFlowIntentHandler]: every [GoalsIntent] → one runtime call. */
internal fun handleGoalsIntent(runtime: VaultFlowRuntime, scope: CoroutineScope, intent: GoalsIntent): Job? = when (intent) {
    is GoalsIntent.AddGoal -> scope.launch { runtime.addGoal(intent.title, intent.area, intent.metric, intent.target, intent.period) }
    is GoalsIntent.EditGoal -> scope.launch {
        runtime.editGoal(intent.goalId, intent.title, intent.area, intent.metric, intent.target, intent.period)
    }
    is GoalsIntent.SetGoalArchived -> scope.launch { runtime.setGoalArchived(intent.goalId, intent.archived) }
    is GoalsIntent.AddProject -> scope.launch { runtime.addProject(intent.title, intent.goalId, intent.area, intent.deadline) }
    is GoalsIntent.EditProject -> scope.launch {
        runtime.editProject(intent.projectId, intent.title, intent.goalId, intent.area, intent.deadline)
    }
    is GoalsIntent.SetProjectArchived -> scope.launch { runtime.setProjectArchived(intent.projectId, intent.archived) }
    is GoalsIntent.AddHabit -> scope.launch { runtime.addHabit(intent.title, intent.schedule, intent.target, intent.durationMin) }
    is GoalsIntent.EditHabit -> scope.launch {
        runtime.editHabit(intent.habitId, intent.title, intent.schedule, intent.target, intent.durationMin)
    }
    is GoalsIntent.SetHabitArchived -> scope.launch { runtime.setHabitArchived(intent.habitId, intent.archived) }
    is GoalsIntent.SetHabitDoneToday -> scope.launch { runtime.setHabitDoneToday(intent.habitId, intent.done) }
    is GoalsIntent.SetTaskDone -> scope.launch { runtime.setTaskDone(intent.itemId, intent.done) }
    is GoalsIntent.EditTask -> scope.launch {
        runtime.editTask(intent.itemId, intent.priority, intent.energy, intent.estimateMin, intent.due, intent.projectId)
    }
    is GoalsIntent.SaveTask -> scope.launch {
        runtime.saveTask(intent.itemId, intent.title, intent.body, intent.priority, intent.energy, intent.estimateMin, intent.dueAt, intent.projectId)
    }
    is GoalsIntent.EditTaskText -> scope.launch { runtime.editTaskText(intent.itemId, intent.title, intent.body) }
    is GoalsIntent.SetTaskArchived -> scope.launch { runtime.setTaskArchived(intent.itemId, intent.archived) }
    is GoalsIntent.DeleteTask -> scope.launch { runtime.deleteTask(intent.itemId) }
    is GoalsIntent.StartBlock -> scope.launch { runtime.startBlock(intent.blockId) }
    is GoalsIntent.DoneBlock -> scope.launch { runtime.doneBlock(intent.blockId) }
    is GoalsIntent.SkipBlock -> scope.launch { runtime.skipBlock(intent.blockId) }
    GoalsIntent.DismissGoalsMessage -> {
        runtime.showGoalsMessage(null)
        null
    }
}
