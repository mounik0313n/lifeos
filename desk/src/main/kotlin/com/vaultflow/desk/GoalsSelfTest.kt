package com.vaultflow.desk

import com.vaultflow.shared.store.DayPlanService
import com.vaultflow.shared.store.PlanEditResult
import com.vaultflow.shared.store.VaultFlowDatabase
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.VaultFlowTab
import kotlinx.coroutines.Dispatchers

/**
 * Desk selftest phases for Slice 5a (run against a TEMP `--profile`, never the real one):
 * - phase 5: goal → project → captured task linked to the project (task editor) + a daily habit →
 *   re-plan through the real [VaultFlowRuntime] → the task block and a `habit` block exist.
 * - phase 6 (fresh process): the goal / project / habit / task link and both blocks survived reopen.
 */
private const val GOALS_SELFTEST_GOAL = "vf desk selftest goal"
private const val GOALS_SELFTEST_PROJECT = "vf desk selftest project"
private const val GOALS_SELFTEST_TASK = "vf desk selftest linked task"
private const val GOALS_SELFTEST_HABIT = "vf desk selftest habit"

/** Fixed clock: today 09:00 IST, so a 30-min task and a 15-min habit always fit. */
private fun goalsSelfTestClockMs(): Long = DayPlanService.istMinuteOfDayMs(System.currentTimeMillis(), 9 * 60)

internal suspend fun goalsSelfTestPhase5(db: VaultFlowDatabase, nodeId: String): Int {
    val runtime = VaultFlowRuntime(
        nodeId = nodeId,
        ioDispatcher = Dispatchers.IO,
        clockNowMs = { goalsSelfTestClockMs() },
        openDatabase = { db },
        appLabel = "DESK-SELFTEST",
    )
    runtime.start()
    runtime.awaitReady()
    val steps = mutableListOf<String>()
    fun ok(name: String, r: PlanEditResult) { if (r is PlanEditResult.Applied) steps += name }

    ok("goal", runtime.addGoal(GOALS_SELFTEST_GOAL, "work", "", "", ""))
    val goalId = runtime.uiState.value.goals.goals.firstOrNull { it.title == GOALS_SELFTEST_GOAL }?.id
    ok("project", runtime.addProject(GOALS_SELFTEST_PROJECT, goalId, "work", ""))
    val projectId = runtime.uiState.value.goals.projects.firstOrNull { it.title == GOALS_SELFTEST_PROJECT }?.id
    val handle = runtime.submitCapture(GOALS_SELFTEST_TASK, source = "desk_selftest")
    ok("link", runtime.editTask(handle.itemId.value, priority = 3, energy = 2, estimateText = "30", dueText = "", projectId = projectId))
    ok("habit", runtime.addHabit(GOALS_SELFTEST_HABIT, "daily", "", "15"))
    runtime.updateUi { it.copy(selectedTab = VaultFlowTab.PLAN) }
    runtime.replanToday("selftest")

    val plan = runtime.uiState.value.plan
    val taskBlock = plan.blocks.firstOrNull { it.title == GOALS_SELFTEST_TASK }
    val habitBlock = plan.blocks.firstOrNull { it.kind == "habit" && it.title == GOALS_SELFTEST_HABIT }
    val linked = runtime.uiState.value.inboxItems.firstOrNull { it.id == handle.itemId.value }?.projectId == projectId
    val pass = steps.size == 4 && goalId != null && projectId != null && linked && taskBlock != null && habitBlock != null
    println("DESK_SELFTEST_GOALS_PHASE5=${if (pass) "PASS" else "FAIL"} steps=$steps taskBlock=${taskBlock?.id} habitBlock=${habitBlock?.id}")
    return if (pass) 0 else 1
}

internal fun goalsSelfTestPhase6(db: VaultFlowDatabase): Int {
    val g = db.goalsQueries
    val q = db.vaultFlowQueries
    val goal = g.selectVisibleGoals().executeAsList().firstOrNull { it.title == GOALS_SELFTEST_GOAL }
    val project = g.selectVisibleProjects().executeAsList().firstOrNull { it.title == GOALS_SELFTEST_PROJECT }
    val habit = g.selectVisibleHabits().executeAsList().firstOrNull { it.title == GOALS_SELFTEST_HABIT }
    val task = q.selectActiveItems().executeAsList().firstOrNull { it.title == GOALS_SELFTEST_TASK }
    val day = DayPlanService.istDay(goalsSelfTestClockMs())
    val blocks = q.selectActivePlanBlocksForDay(day).executeAsList()
    val pass = goal != null && project?.goal_id == goal.id && habit != null && task?.project_id == project.id &&
        blocks.any { it.item_id == task.id } && blocks.any { it.kind == "habit" && it.item_id == habit.id } &&
        project.id in g.selectGoalLinkedProjectIds().executeAsList()
    println("DESK_SELFTEST_GOALS_PHASE6=${if (pass) "PASS" else "FAIL"} goal=${goal?.id} project=${project?.id} habit=${habit?.id} blocks=${blocks.size}")
    return if (pass) 0 else 1
}
