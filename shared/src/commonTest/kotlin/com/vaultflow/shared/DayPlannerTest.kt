package com.vaultflow.shared

import com.vaultflow.shared.engines.CandidateTask
import com.vaultflow.shared.engines.DayPlan
import com.vaultflow.shared.engines.DayPlanner
import com.vaultflow.shared.engines.DayProfile
import com.vaultflow.shared.engines.FixedEvent
import com.vaultflow.shared.engines.PlannedBlock
import com.vaultflow.shared.engines.PlanningHabit
import com.vaultflow.shared.model.IstTime
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DayPlannerTest {
    private val day = LocalDate(2026, 12, 25)
    private val dayStart = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, 6, 30))
    private val planner = DayPlanner(DayProfile())

    private fun at(hour: Int, min: Int = 0): Long =
        IstTime.toEpochMs(LocalDateTime(2026, 12, 25, hour, min))

    private fun assertInvariants(plan: DayPlan, tasks: List<CandidateTask>) {
        val byId = tasks.associateBy { it.id }
        val sorted = plan.blocks.sortedBy { it.startAtMs }
        for (i in 1 until sorted.size) {
            assertTrue(
                sorted[i - 1].endAtMs <= sorted[i].startAtMs,
                "Overlap detected: ${sorted[i - 1]} vs ${sorted[i]}",
            )
        }
        for (b in sorted) {
            if (b.kind == "task") {
                val due = b.itemId?.let { byId[it]?.dueAtMs }
                if (due != null) {
                    assertTrue(b.endAtMs <= due, "Deadline violated for ${b.itemId}: end=${b.endAtMs} > due=$due")
                }
            }
        }
    }

    @Test fun golden01EmptyDayFitsAllTasks() {
        val tasks = listOf(
            CandidateTask("t1", "Write spec", 60, priority = 2, energyNeed = 4),
            CandidateTask("t2", "Inbox triage", 30, priority = 1, energyNeed = 2),
        )
        val p = planner.plan(day, dayStart, tasks)
        assertEquals(2, p.blocks.size)
        assertTrue(p.notToday.isEmpty())
        assertInvariants(p, tasks)
    }

    @Test fun golden02FixedMeetingCreatesBufferAndNoOverlap() {
        val fixed = listOf(FixedEvent("m1", "Standup", at(10, 0), at(10, 30)))
        val tasks = listOf(CandidateTask("t1", "Code", 120, priority = 3, energyNeed = 5))
        val p = planner.plan(day, dayStart, tasks, fixedEvents = fixed)
        assertInvariants(p, tasks)
        val taskBlock = p.blocks.first { it.kind == "task" }
        assertTrue(taskBlock.endAtMs <= at(9, 50) || taskBlock.startAtMs >= at(10, 40))
    }

    @Test fun golden03OverflowGoesToNotToday() {
        val fixed = listOf(FixedEvent("m1", "Workshop", at(7, 0), at(22, 0)))
        val tasks = listOf(CandidateTask("t1", "Long task", 120, priority = 1, energyNeed = 3))
        val p = planner.plan(day, dayStart, tasks, fixedEvents = fixed)
        assertEquals(1, p.notToday.size)
        assertEquals("no_capacity", p.notToday.single().reason)
        assertInvariants(p, tasks)
    }

    @Test fun golden04UrgentTaskPrioritizedOverLowUrgency() {
        val tasks = listOf(
            CandidateTask("low", "Later", 60, priority = 0, energyNeed = 3, dueAtMs = at(22, 0)),
            CandidateTask("urgent", "Soon", 60, priority = 2, energyNeed = 3, dueAtMs = at(9, 0)),
        )
        val p = planner.plan(day, dayStart, tasks)
        assertInvariants(p, tasks)
        val urgentBlock = p.blocks.first { it.itemId == "urgent" }
        assertTrue(urgentBlock.endAtMs <= at(9, 0))
    }

    @Test fun golden05OverdueTaskGetsMaxUrgency() {
        val overdue = CandidateTask("o1", "Overdue", 30, dueAtMs = dayStart - 3_600_000L)
        val future = CandidateTask("f1", "Future", 30, dueAtMs = dayStart + 48 * 3_600_000L)
        assertTrue(planner.scoreTask(overdue, dayStart) > planner.scoreTask(future, dayStart))
    }

    @Test fun golden06DeepWorkCap240MinEnforced() {
        val tasks = (1..4).map { CandidateTask("d$it", "Deep $it", 90, priority = 2, energyNeed = 5) }
        val p = planner.plan(day, dayStart, tasks)
        assertTrue(p.totalDeepWorkMin <= 240, "Deep work exceeded 240m: ${p.totalDeepWorkMin}")
        assertTrue(p.notToday.isNotEmpty())
        assertInvariants(p, tasks)
    }

    @Test fun golden07EnergyDipRejectsDeepTask() {
        // Only 14:00-16:00 (energy 2) is free; deep task (energyNeed=5) requires >= 4
        val fixed = listOf(
            FixedEvent("m1", "Morning", at(6, 30), at(13, 50)),
            FixedEvent("m2", "Evening", at(16, 10), at(22, 30)),
        )
        val tasks = listOf(CandidateTask("d1", "Architecture", 60, energyNeed = 5))
        val p = planner.plan(day, dayStart, tasks, fixedEvents = fixed)
        assertEquals(1, p.notToday.size)
        assertEquals("energy_mismatch", p.notToday.single().reason)
    }

    @Test fun golden08DeepTaskPrefersHighEnergyMorning() {
        val tasks = listOf(
            CandidateTask("d1", "Deep work", 60, priority = 3, energyNeed = 5),
        )
        val p = planner.plan(day, dayStart, tasks)
        val b = p.blocks.first { it.itemId == "d1" }
        val startHour = IstTime.toLocalDateTime(b.startAtMs).hour
        assertTrue(startHour in 9..11, "Expected deep task in 09-12 high-energy window, got $startHour")
        assertInvariants(p, tasks)
    }

    @Test fun golden09LockedBlockStaysImmovable() {
        val locked = PlannedBlock("lb1", day.toString(), at(11, 0), at(12, 0), "t1", "task", locked = true)
        val tasks = listOf(
            CandidateTask("t1", "Locked", 60, energyNeed = 4),
            CandidateTask("t2", "New", 60, priority = 3, energyNeed = 4),
        )
        val p = planner.plan(day, dayStart, tasks, existingLockedBlocks = listOf(locked))
        val afterLocked = p.blocks.first { it.itemId == "t1" }
        assertEquals(at(11, 0), afterLocked.startAtMs)
        assertEquals(at(12, 0), afterLocked.endAtMs)
        assertInvariants(p, tasks)
    }

    @Test fun golden10PastBlockStaysImmovableMidDay() {
        val midDay = at(13, 0)
        val past = PlannedBlock("pb1", day.toString(), at(9, 0), at(10, 0), "done1", "task", locked = false)
        val tasks = listOf(CandidateTask("t2", "Afternoon", 60, energyNeed = 3))
        val p = planner.plan(day, midDay, tasks, existingLockedBlocks = listOf(past))
        assertEquals(1, p.blocks.count { it.itemId == "done1" })
        val newBlock = p.blocks.first { it.itemId == "t2" }
        assertTrue(newBlock.startAtMs >= midDay)
        assertInvariants(p, tasks)
    }

    @Test fun golden11DeterministicForSameDateSeed() {
        val tasks = (1..6).map { CandidateTask("t$it", "Task $it", 45, priority = it % 4, energyNeed = (it % 3) + 3) }
        val p1 = planner.plan(day, dayStart, tasks)
        val p2 = planner.plan(day, dayStart, tasks)
        assertEquals(p1.blocks, p2.blocks)
        assertEquals(p1.notToday, p2.notToday)
        assertInvariants(p1, tasks)
    }

    @Test fun golden13InProgressUnlockedBlockIsNotMoved() {
        val now = at(10, 20)
        val running = PlannedBlock("rb1", day.toString(), at(10, 0), at(11, 0), "t1", "task", locked = false)
        val tasks = listOf(
            CandidateTask("t1", "Running now", 60, priority = 0, energyNeed = 3),
            CandidateTask("t2", "Urgent new", 60, priority = 3, energyNeed = 3, dueAtMs = at(11, 30)),
        )
        val p = planner.plan(day, now, tasks, existingLockedBlocks = listOf(running))
        val kept = p.blocks.single { it.itemId == "t1" }
        assertEquals(at(10, 0), kept.startAtMs, "A started block must not be re-placed")
        assertEquals(at(11, 0), kept.endAtMs)
        assertInvariants(p, tasks)
    }

    @Test fun golden14LockedShallowTaskDoesNotConsumeDeepWorkCap() {
        // 4h of locked SHALLOW work must not use the 240-min deep-work budget.
        val locked = (0 until 4).map { i ->
            PlannedBlock("lb$i", day.toString(), at(15 + i, 0), at(16 + i, 0), "s$i", "task", locked = true)
        }
        val tasks = (0 until 4).map { CandidateTask("s$it", "Shallow $it", 60, energyNeed = 2) } +
            CandidateTask("d1", "Deep spec", 120, priority = 3, energyNeed = 5)
        val p = planner.plan(day, dayStart, tasks, existingLockedBlocks = locked)
        assertTrue(p.blocks.any { it.itemId == "d1" }, "Deep task must fit: notToday=${p.notToday}")
        assertEquals(120, p.totalDeepWorkMin)
        assertInvariants(p, tasks)
    }

    @Test fun golden15TaskWithoutEstimateUsesDefault30Minutes() {
        val tasks = listOf(CandidateTask("t1", "No estimate", estimateMin = 0, energyNeed = 2))
        val p = planner.plan(day, dayStart, tasks)
        val b = p.blocks.single { it.itemId == "t1" }
        assertEquals(30L * 60_000L, b.endAtMs - b.startAtMs)
        assertTrue(p.notToday.isEmpty())
    }

    @Test fun golden12MissedDeadlineReportedAsNotToday() {
        val tasks = listOf(CandidateTask("t1", "Already too late", 90, dueAtMs = at(7, 0)))
        val p = planner.plan(day, dayStart, tasks)
        assertEquals(1, p.notToday.size)
        assertEquals("deadline_missed", p.notToday.single().reason)
    }

    // ---- Slice 5a golden days: overdue tasks are scheduled, habits get blocks ----

    @Test fun golden16OverdueTaskIsScheduledAsapNotDeadlineMissed() {
        val now = at(10, 0)
        val tasks = listOf(CandidateTask("o1", "Overdue report", 60, energyNeed = 3, dueAtMs = at(9, 0)))
        val p = planner.plan(day, now, tasks)
        val b = p.blocks.single { it.itemId == "o1" }
        assertEquals(at(10, 0), b.startAtMs, "Overdue task goes into the earliest free slot")
        assertEquals(DayPlanner.REASON_OVERDUE, b.reason)
        assertTrue(p.notToday.isEmpty(), "Overdue must not land in Not today: ${p.notToday}")
    }

    @Test fun golden17OverdueTaskPlacedBeforeHigherScoredTasks() {
        val now = at(8, 0)
        val tasks = listOf(
            CandidateTask("hi", "Important", 60, priority = 3, energyNeed = 3, goalLinked = true, recentlyTouched = true, userPinned = true),
            CandidateTask("od", "Overdue chore", 60, priority = 0, energyNeed = 3, dueAtMs = at(7, 0) - 86_400_000L),
        )
        val p = planner.plan(day, now, tasks)
        val od = p.blocks.single { it.itemId == "od" }
        val hi = p.blocks.single { it.itemId == "hi" }
        assertEquals(at(8, 0), od.startAtMs)
        assertTrue(od.startAtMs < hi.startAtMs, "Overdue first: od=$od hi=$hi")
        assertInvariants(p, tasks.filter { it.id != "od" })
    }

    @Test fun golden18OverdueDeepTaskStillRespectsEnergy() {
        // Only the 14:00-16:00 dip (energy 2) is free; overdue deep work (need 5) still can't go there.
        val fixed = listOf(FixedEvent("m1", "AM", at(6, 30), at(13, 50)), FixedEvent("m2", "PM", at(16, 10), at(22, 30)))
        val tasks = listOf(CandidateTask("od", "Overdue deep", 60, energyNeed = 5, dueAtMs = dayStart - 3_600_000L))
        val p = planner.plan(day, dayStart, tasks, fixedEvents = fixed)
        assertEquals("energy_mismatch", p.notToday.single().reason)
    }

    @Test fun golden19DailyHabitGetsHabitBlockAndWeekdayScheduleIsHonoured() {
        val habits = listOf(
            PlanningHabit("h-daily", "Stretch", durationMin = 15, schedule = "daily"),
            PlanningHabit("h-weekend", "Long run", durationMin = 60, schedule = "sat,sun"),
        )
        val p = planner.plan(day, dayStart, emptyList(), habits = habits) // 2026-12-25 is a Friday
        val hb = p.blocks.single { it.kind == "habit" }
        assertEquals("h-daily", hb.itemId)
        assertEquals("plan:2026-12-25:habit:h-daily", hb.id)
        assertEquals(15L * 60_000L, hb.endAtMs - hb.startAtMs)
        val sat = planner.plan(LocalDate(2026, 12, 26), IstTime.toEpochMs(LocalDateTime(2026, 12, 26, 6, 30)), emptyList(), habits = habits)
        assertEquals(setOf("h-daily", "h-weekend"), sat.blocks.filter { it.kind == "habit" }.map { it.itemId }.toSet())
    }

    @Test fun golden20LockedHabitBlockStaysAndIsNotDuplicated() {
        val locked = PlannedBlock("plan:2026-12-25:habit:h1", day.toString(), at(18, 0), at(18, 30), "h1", "habit", locked = true)
        val tasks = listOf(CandidateTask("t1", "Task", 30, energyNeed = 2))
        val p = planner.plan(day, dayStart, tasks, existingLockedBlocks = listOf(locked), habits = listOf(PlanningHabit("h1", "Walk", 30, "daily")))
        val habitBlocks = p.blocks.filter { it.kind == "habit" }
        assertEquals(1, habitBlocks.size)
        assertEquals(at(18, 0), habitBlocks.single().startAtMs)
        // A task with the same raw id as a habit is a different candidate (kind-scoped keys).
        assertTrue(p.blocks.any { it.itemId == "t1" && it.kind == "task" })
        assertInvariants(p, tasks)
    }

    @Test fun golden21HabitsAndTasksNeverOverlapOnBusyDay() {
        val fixed = listOf(FixedEvent("m1", "Meeting", at(9, 0), at(12, 0)))
        val tasks = (1..6).map { CandidateTask("t$it", "Task $it", 60, priority = it % 4, energyNeed = 3) }
        val habits = (1..3).map { PlanningHabit("h$it", "Habit $it", 20 * it, "daily") }
        val p = planner.plan(day, dayStart, tasks, fixedEvents = fixed, habits = habits)
        assertEquals(3, p.blocks.count { it.kind == "habit" })
        assertInvariants(p, tasks)
        val again = planner.plan(day, dayStart, tasks, fixedEvents = fixed, habits = habits)
        assertEquals(p.blocks, again.blocks, "Deterministic with habits")
    }
}
