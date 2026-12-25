package com.vaultflow.shared

import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.PlanEditResult
import com.vaultflow.shared.store.VaultFlowRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Flow E end to end through the REAL path:
 * capture / UI intent → VaultFlowRuntime → DayPlanService → DayPlanner → EventStore.append →
 * Projector → plan_blocks / plan_days / fixed_events / checkins → PlanUiState.
 * Only the clock is faked.
 */
class PlanFlowE2ETest {
    private fun ist(h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, h, m))

    private fun newRuntime(clock: () -> Long) = VaultFlowRuntime(
        nodeId = "n_plan01",
        ioDispatcher = Dispatchers.Unconfined,
        clockNowMs = clock,
        openDatabase = { createTestDatabase() },
    )

    @Test
    fun captureToPlanLockFixedEventAndLowEnergyReplan() = runBlockingTest {
        val runtime = newRuntime { ist(10, 0) }
        runtime.start()
        val ready = runtime.awaitReady()
        val q = ready.database.vaultFlowQueries

        // 1. Capture (no estimate) → re-plan → block in read model AND in UI state (30-min default).
        runtime.submitCapture("write report", source = "app")
        runtime.replanToday()
        val a = runtime.uiState.value.plan.blocks.single { it.title == "write report" }
        assertEquals(30L * 60_000L, a.endAt - a.startAt)
        assertTrue(runtime.uiState.value.plan.hasPlan)
        assertNotNull(q.selectPlanBlockById(a.id).executeAsOneOrNull(), "plan_blocks row must exist")

        // 2. Second task created through EventStore, re-plan places it too.
        ready.eventStore.append(
            listOf(Command.CreateItem(Id("task-b"), ItemSnapshot(kind = "task", title = "review PR", estimateMin = 60, energy = 2))),
            Actor.USER,
        )
        runtime.replanToday()
        val b = runtime.uiState.value.plan.blocks.single { it.itemId == "task-b" }

        // 3. Lock A, then a fixed event on top of B: B moves, A does not.
        assertTrue(runtime.setPlanBlockLocked(a.id, true) is PlanEditResult.Applied)
        val bStartMin = ((b.startAt - ist(0, 0)) / 60_000L).toInt()
        val bEndMin = ((b.endAt - ist(0, 0)) / 60_000L).toInt()
        assertTrue(runtime.addFixedEvent("Standup", bStartMin, bEndMin) is PlanEditResult.Applied)

        val plan = runtime.uiState.value.plan
        val aAfter = plan.blocks.single { it.id == a.id }
        val bAfter = plan.blocks.single { it.itemId == "task-b" }
        val fixed = plan.fixedEvents.single { it.title == "Standup" }
        assertEquals(a.startAt, aAfter.startAt, "Locked block must not move on re-plan")
        assertTrue(aAfter.locked)
        val buffer = 10 * 60_000L
        assertTrue(bAfter.endAt <= fixed.startAt - buffer || bAfter.startAt >= fixed.endAt + buffer, "B must clear the fixed event + buffer")
        assertTrue(plan.blocks.zipWithNext().all { (x, y) -> x.endAt <= y.startAt }, "No overlaps: ${plan.blocks}")

        // 4. Deep task + energy 1 at 10:00 → no slot with enough energy → Not today (energy_mismatch).
        ready.eventStore.append(
            listOf(Command.CreateItem(Id("task-deep"), ItemSnapshot(kind = "task", title = "deep spec", priority = 3, estimateMin = 60, energy = 5))),
            Actor.USER,
        )
        runtime.replanToday()
        assertTrue(runtime.uiState.value.plan.blocks.any { it.itemId == "task-deep" }, "Deep task fits at normal energy")
        assertTrue(runtime.logEnergy(1) is PlanEditResult.Applied)
        val low = runtime.uiState.value.plan
        assertEquals(1, low.latestEnergy)
        assertEquals("energy_mismatch", low.notToday.single { it.itemId == "task-deep" }.reason)
        assertTrue(low.blocks.none { it.itemId == "task-deep" })
        assertEquals(a.startAt, low.blocks.single { it.id == a.id }.startAt, "Locked block survives low-energy re-plan")

        // 5. Read models are rebuildable from the log.
        val before = q.selectAllPlanBlocks().executeAsList() to q.selectAllFixedEvents().executeAsList()
        ready.eventStore.rebuildProjections()
        assertEquals(before, q.selectAllPlanBlocks().executeAsList() to q.selectAllFixedEvents().executeAsList())

        // 6. Unchanged re-plan appends nothing.
        val eventCount = ready.eventStore.readAllRawEvents().size
        runtime.replanToday()
        assertEquals(eventCount, ready.eventStore.readAllRawEvents().size, "Unchanged plan must not append an event")
    }

    @Test
    fun moveBlockSnapsLocksAndRejectsOverlaps() = runBlockingTest {
        val runtime = newRuntime { ist(9, 0) }
        runtime.start()
        val ready = runtime.awaitReady()
        ready.eventStore.append(
            listOf(
                Command.CreateItem(Id("m1"), ItemSnapshot(kind = "task", title = "one", estimateMin = 60, energy = 2)),
                Command.CreateItem(Id("m2"), ItemSnapshot(kind = "task", title = "two", estimateMin = 60, energy = 2)),
            ),
            Actor.USER,
        )
        runtime.replanToday()
        val blocks = runtime.uiState.value.plan.blocks
        val one = blocks.single { it.itemId == "m1" }
        val two = blocks.single { it.itemId == "m2" }

        // Overlap → rejected with a plain-language message, no event.
        val events = ready.eventStore.readAllRawEvents().size
        val overlap = runtime.movePlanBlock(one.id, two.startAt)
        assertEquals(PlanEditResult.Rejected("overlaps_block"), overlap)
        assertEquals(events, ready.eventStore.readAllRawEvents().size)
        assertNotNull(runtime.uiState.value.plan.message)

        // A move 7 minutes off-grid snaps to 15 min and locks the block.
        val target = ist(18, 7)
        assertTrue(runtime.movePlanBlock(one.id, target) is PlanEditResult.Applied)
        val moved = runtime.uiState.value.plan.blocks.single { it.id == one.id }
        assertEquals(ist(18, 0), moved.startAt)
        assertEquals(ist(19, 0), moved.endAt)
        assertTrue(moved.locked, "A dragged block is locked so re-plan keeps it")
        assertNotNull(runtime.uiState.value.plan.undo)

        runtime.replanToday()
        assertEquals(ist(18, 0), runtime.uiState.value.plan.blocks.single { it.id == one.id }.startAt)

        // Past and outside-day moves are refused.
        assertEquals(PlanEditResult.Rejected("in_past"), runtime.movePlanBlock(one.id, ist(7, 0)))
        assertEquals(PlanEditResult.Rejected("outside_day"), runtime.movePlanBlock(one.id, ist(22, 0)))
    }
}
