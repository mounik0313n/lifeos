package com.vaultflow.shared

import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.GoalsIntent
import com.vaultflow.shared.ui.VaultFlowIntent
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import com.vaultflow.shared.ui.VaultFlowTab
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Slice 5a end to end through the REAL path:
 * UI intent → VaultFlowIntentHandler → VaultFlowRuntime → GoalsService / DayPlanService → EventStore.append →
 * Projector (+ GoalsProjector) → goals / projects / habits / items / plan_blocks → DayPlanner → uiState.
 * Only the clock is faked (2026-12-25 is a Friday).
 */
class GoalsFlowE2ETest {
    private fun ist(h: Int, m: Int = 0, day: Int = 25) = IstTime.toEpochMs(LocalDateTime(2026, 12, day, h, m))

    private class Harness(val runtime: VaultFlowRuntime, val handler: VaultFlowIntentHandler) {
        val state get() = runtime.uiState.value
        suspend fun send(intent: VaultFlowIntent) {
            handler.handle(intent)?.join()
        }
        suspend fun capture(text: String): String {
            send(VaultFlowIntent.CaptureInputChanged(text))
            send(VaultFlowIntent.SubmitCapture(source = "app"))
            return state.inboxItems.first { it.title == text }.id
        }
    }

    private suspend fun harness(nodeId: String, clock: () -> Long): Harness {
        val runtime = VaultFlowRuntime(
            nodeId = nodeId,
            ioDispatcher = Dispatchers.Unconfined,
            clockNowMs = clock,
            openDatabase = { createTestDatabase() },
        )
        runtime.start()
        runtime.awaitReady()
        val handler = VaultFlowIntentHandler(runtime, CoroutineScope(Dispatchers.Unconfined), nanoTime = { 0L })
        return Harness(runtime, handler)
    }

    @Test
    fun goalProjectTaskHabitFlowThroughIntents() = runBlockingTest {
        val h = harness("n_goals01") { ist(8, 0) }
        val db = h.runtime.awaitReady().database

        // 1. Goal → project under it (with deadline).
        h.send(GoalsIntent.AddGoal("Ship VaultFlow", "work", "slices", "10", "Q1"))
        val goal = h.state.goals.goals.single()
        assertEquals(listOf("Ship VaultFlow", "work", "10"), listOf(goal.title, goal.area, goal.target))
        assertNotNull(h.state.plan.undo, "Every goals edit offers undo")
        h.send(GoalsIntent.AddProject("Planner", goal.id, "work", "2026-12-31"))
        val project = h.state.goals.projects.single()
        assertEquals(goal.id, project.goalId)
        assertEquals(ist(23, 59, 31), project.deadline)

        // 2. Two identical tasks; only one is linked to the project via the task editor (undoable item.updated).
        val linked = h.capture("write planner docs")
        val plain = h.capture("write other docs")
        h.send(GoalsIntent.EditTask(linked, priority = 3, energy = 2, estimateMin = "45", due = "", projectId = project.id))
        h.send(GoalsIntent.EditTask(plain, priority = 3, energy = 2, estimateMin = "45", due = "", projectId = null))
        val linkedItem = h.state.inboxItems.single { it.id == linked }
        assertEquals(listOf<Any?>(3, 2, 45, project.id), listOf(linkedItem.priority, linkedItem.energy, linkedItem.estimateMin, linkedItem.projectId))
        assertEquals(1, h.state.goals.projects.single().openTasks)

        // 3. Habit (daily, 20 min). Opening the Plan tab plans tasks AND the habit block.
        h.send(GoalsIntent.AddHabit("Stretch", "daily", "10 reps", "20"))
        val habit = h.state.goals.habits.single()
        assertTrue(habit.scheduledToday)
        h.send(VaultFlowIntent.SelectTab(VaultFlowTab.PLAN))
        val habitBlock = h.state.plan.blocks.single { it.kind == "habit" }
        assertEquals(habit.id, habitBlock.itemId)
        assertEquals(20L * 60_000L, habitBlock.endAt - habitBlock.startAt)
        assertEquals(45L * 60_000L, h.state.plan.blocks.single { it.itemId == linked }.let { it.endAt - it.startAt })

        // Goal-linked = importance boost in the planner score (stored as the block reason).
        val q = db.vaultFlowQueries
        fun score(itemId: String) = q.selectAllPlanBlocks().executeAsList().single { it.item_id == itemId && it.deleted == 0L }
            .reason!!.removePrefix("score=").toDouble()
        assertTrue(score(linked) > score(plain), "linked=${score(linked)} plain=${score(plain)}")
        // Archiving the goal removes the boost on the next re-plan.
        h.send(GoalsIntent.SetGoalArchived(goal.id, true))
        assertTrue(h.state.goals.goals.single().archived)
        h.send(VaultFlowIntent.RequestReplan)
        assertEquals(score(plain), score(linked))
        h.send(GoalsIntent.SetGoalArchived(goal.id, false))

        // 4. Habit "done today" → streak 1; the habit's future block leaves the plan on re-plan.
        h.send(GoalsIntent.SetHabitDoneToday(habit.id, true))
        assertEquals(1, h.state.goals.habits.single().streak)
        assertTrue(h.state.goals.habits.single().doneToday)
        assertTrue(h.state.plan.blocks.none { it.kind == "habit" }, "Checked-in habit's future block leaves the plan: ${h.state.plan.blocks}")

        // 5. Mark the linked task done → its future block is removed (task_done re-plan), Now hides it, Inbox shows DONE.
        assertTrue(h.state.plan.blocks.any { it.itemId == linked })
        h.send(GoalsIntent.SetTaskDone(linked, true))
        assertTrue(h.state.plan.blocks.none { it.itemId == linked }, "Done task leaves the plan")
        assertEquals("task_done", q.selectPlanDay("2026-12-25").executeAsOne().plan_trigger)
        assertTrue(h.state.nowItems.none { it.id == linked })
        assertEquals("done", h.state.inboxItems.single { it.id == linked }.status)
        assertEquals(0, h.state.goals.projects.single().openTasks)

        // 6. Undo (snackbar) reopens it; a re-plan puts it back.
        val undo = assertNotNull(h.state.plan.undo)
        h.send(VaultFlowIntent.UndoPlanChange(undo))
        assertEquals("open", h.state.inboxItems.single { it.id == linked }.status)
        h.send(VaultFlowIntent.RequestReplan)
        assertTrue(h.state.plan.blocks.any { it.itemId == linked })

        // 7. All read models rebuild identically from the event log.
        val g = db.goalsQueries
        fun snap() = listOf(
            g.selectAllGoals().executeAsList(), g.selectAllProjects().executeAsList(), g.selectAllHabits().executeAsList(),
            g.selectAllHabitCheckins().executeAsList(), q.selectAllNonPlaceholderItems().executeAsList(), q.selectAllPlanBlocks().executeAsList(),
        )
        val before = snap()
        h.runtime.awaitReady().eventStore.rebuildProjections()
        assertEquals(before, snap())
    }

    @Test
    fun overdueTaskIsScheduledFirstAndFlaggedOverdue() = runBlockingTest {
        val h = harness("n_goals02") { ist(8, 0) }
        val overdue = h.capture("file the overdue claim")
        val normal = h.capture("tidy desk")
        h.send(GoalsIntent.EditTask(overdue, priority = 1, energy = 3, estimateMin = "30", due = "2026-12-24 18:00", projectId = null))
        h.send(GoalsIntent.EditTask(normal, priority = 3, energy = 3, estimateMin = "30", due = "", projectId = null))
        assertEquals(ist(18, 0, 24), h.state.inboxItems.single { it.id == overdue }.dueAt)
        h.send(VaultFlowIntent.SelectTab(VaultFlowTab.PLAN))

        val plan = h.state.plan
        val od = plan.blocks.single { it.itemId == overdue }
        assertTrue(od.overdue, "UI must flag the overdue block")
        assertEquals(ist(8, 0), od.startAt, "Overdue task takes the earliest slot")
        assertFalse(plan.blocks.single { it.itemId == normal }.overdue)
        assertTrue(plan.notToday.none { it.itemId == overdue }, "Overdue is scheduled, not Not today: ${plan.notToday}")
    }

    @Test
    fun editorValidationNaturalDueAndUndo() = runBlockingTest {
        val h = harness("n_goals03") { ist(8, 0) }
        val id = h.capture("call the bank")

        // Invalid inputs → plain message, no event.
        val events = h.runtime.awaitReady().eventStore.readAllRawEvents().size
        h.send(GoalsIntent.EditTask(id, priority = 4, energy = null, estimateMin = "", due = "", projectId = null))
        assertEquals("Priority must be 1 to 3.", h.state.goals.message)
        h.send(GoalsIntent.EditTask(id, priority = 2, energy = null, estimateMin = "abc", due = "", projectId = null))
        assertEquals("Estimate must be 5 to 720 minutes.", h.state.goals.message)
        h.send(GoalsIntent.EditTask(id, priority = 2, energy = null, estimateMin = "", due = "qqq zzz", projectId = null))
        assertEquals("Use a due date like 2026-12-31 18:00 (or leave it empty).", h.state.goals.message)
        h.send(GoalsIntent.AddHabit("Read", "funday", "", "15"))
        assertEquals("Schedule must be daily, weekdays, or days like mon,wed,fri.", h.state.goals.message)
        h.send(GoalsIntent.AddGoal("  ", "", "", "", ""))
        assertEquals("Give it a title.", h.state.goals.message)
        assertEquals(events, h.runtime.awaitReady().eventStore.readAllRawEvents().size, "Rejected edits append nothing")
        h.send(GoalsIntent.DismissGoalsMessage)
        assertNull(h.state.goals.message)

        // Natural-language due via the deterministic DateParser ("kal 5 baje" = tomorrow 17:00 IST).
        h.send(GoalsIntent.EditTask(id, priority = 2, energy = 4, estimateMin = "20", due = "kal 5 baje", projectId = null))
        val edited = h.state.inboxItems.single { it.id == id }
        assertEquals(ist(17, 0, 26), edited.dueAt)
        assertEquals(listOf<Any?>(2, 4, 20), listOf(edited.priority, edited.energy, edited.estimateMin))

        // Undo restores every edited field at once (one item.updated event).
        h.send(VaultFlowIntent.UndoPlanChange(assertNotNull(h.state.plan.undo)))
        val restored = h.state.inboxItems.single { it.id == id }
        assertEquals(listOf<Any?>(0, null, null, null), listOf(restored.priority, restored.energy, restored.estimateMin, restored.dueAt))

        // Habit edit + archive keep working and the schedule is normalised.
        h.send(GoalsIntent.AddHabit("Read", "FRI,mon", "20 pages", "25"))
        val habit = h.state.goals.habits.single()
        assertEquals("mon,fri", habit.schedule)
        h.send(GoalsIntent.EditHabit(habit.id, "Read more", "weekdays", "30 pages", "30"))
        assertEquals(listOf("Read more", "weekdays", "30 pages"), h.state.goals.habits.single().let { listOf(it.title, it.schedule, it.target) })
        h.send(GoalsIntent.SetHabitArchived(habit.id, true))
        assertTrue(h.state.goals.habits.single().archived)
        h.send(VaultFlowIntent.SelectTab(VaultFlowTab.PLAN))
        assertTrue(h.state.plan.blocks.none { it.kind == "habit" }, "Archived habits are not planned")
    }
}
