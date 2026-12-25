package com.vaultflow.shared

import com.vaultflow.shared.events.ItemSnapshot
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.Id
import com.vaultflow.shared.model.IstTime
import com.vaultflow.shared.store.Command
import com.vaultflow.shared.store.PlanEditResult
import com.vaultflow.shared.store.VaultFlowRuntime
import com.vaultflow.shared.ui.GoalsIntent
import com.vaultflow.shared.ui.VaultFlowIntent
import com.vaultflow.shared.ui.VaultFlowIntentHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.datetime.LocalDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Block Start / Done / Skip and the two deferred §8 re-plan triggers (overrun > 50 %, skipped twice),
 * driven through intents → handler → runtime → BlockActionService → EventStore → Projector → read models →
 * DayPlanner → uiState. Only the clock is faked.
 */
class BlockActionsE2ETest {
    private fun ist(h: Int, m: Int = 0) = IstTime.toEpochMs(LocalDateTime(2026, 12, 25, h, m))

    private var now = 0L

    private suspend fun setup(nodeId: String, vararg tasks: Pair<String, Int>): Pair<VaultFlowRuntime, VaultFlowIntentHandler> {
        now = ist(8, 0)
        val runtime = VaultFlowRuntime(nodeId = nodeId, ioDispatcher = Dispatchers.Unconfined, clockNowMs = { now }, openDatabase = { createTestDatabase() })
        runtime.start()
        runtime.awaitReady().eventStore.append(
            tasks.map { (id, min) -> Command.CreateItem(Id(id), ItemSnapshot(kind = "task", title = id, estimateMin = min, energy = 2)) },
            Actor.USER,
        )
        runtime.replanToday()
        return runtime to VaultFlowIntentHandler(runtime, CoroutineScope(Dispatchers.Unconfined), nanoTime = { 0L })
    }

    private fun VaultFlowRuntime.block(itemId: String) = uiState.value.plan.blocks.single { it.itemId == itemId }
    private fun VaultFlowRuntime.trigger() = awaitReadyBlocking().database.vaultFlowQueries.selectPlanDay("2026-12-25").executeAsOne().plan_trigger
    private fun VaultFlowRuntime.awaitReadyBlocking() = (dbState.value as com.vaultflow.shared.store.DbState.Ready)

    @Test
    fun overrunMoreThanHalfReplansAndDisplacedBlockMoves() = runBlockingTest {
        val (runtime, handler) = setup("n_blk01", "first" to 30, "second" to 30)
        val first = runtime.block("first")
        val second = runtime.block("second")
        assertEquals(first.endAt, second.startAt, "Precondition: back-to-back blocks: $first $second")

        now = first.startAt
        handler.handle(GoalsIntent.StartBlock(first.id))?.join()
        assertEquals("started", runtime.block("first").status)
        assertEquals(PlanEditResult.Rejected("block_already_started"), runtime.startBlock(first.id))

        // 50 min on a 30-min block = 167 % → overrun → re-plan; "second" (never started, ran into) moves to >= now.
        now = first.startAt + 50 * 60_000L
        handler.handle(GoalsIntent.DoneBlock(first.id))?.join()
        assertEquals("done", runtime.block("first").status)
        assertEquals("done", runtime.uiState.value.inboxItems.single { it.id == "first" }.status, "Done block completes the task")
        assertEquals("overrun", runtime.trigger())
        assertNotNull(runtime.uiState.value.plan.message)
        val moved = runtime.block("second")
        assertTrue(moved.startAt >= now, "Displaced block must move after now: $moved now=$now")
        assertEquals(first.startAt, runtime.block("first").startAt, "Done block stays as history")
        val blocks = runtime.uiState.value.plan.blocks.sortedBy { it.startAt }
        assertTrue(blocks.zipWithNext().all { (a, b) -> a.endAt <= b.startAt }, "No overlaps: $blocks")

        // Undo of Done reverts BOTH events of the action (block progress + task status).
        val undo = assertNotNull(runtime.uiState.value.plan.undo)
        assertEquals(1, undo.alsoUndo.size)
        handler.handle(VaultFlowIntent.UndoPlanChange(undo))?.join()
        assertEquals("started", runtime.block("first").status)
        assertEquals("open", runtime.uiState.value.inboxItems.single { it.id == "first" }.status)
    }

    @Test
    fun finishingWithinFiftyPercentDoesNotReplan() = runBlockingTest {
        val (runtime, handler) = setup("n_blk02", "only" to 30)
        val b = runtime.block("only")
        now = b.startAt
        handler.handle(GoalsIntent.StartBlock(b.id))?.join()
        now = b.startAt + 45 * 60_000L // exactly 150 % → not "more than 50 % over"
        handler.handle(GoalsIntent.DoneBlock(b.id))?.join()
        assertEquals("done", runtime.block("only").status)
        assertEquals("manual", runtime.trigger(), "No overrun re-plan at exactly +50 %")
        assertEquals(PlanEditResult.Rejected("block_already_done"), runtime.skipBlock(b.id))
    }

    @Test
    fun skippedTwiceReplansAndMovesTaskToNotToday() = runBlockingTest {
        val (runtime, handler) = setup("n_blk03", "skippy" to 30, "other" to 30)
        val b = runtime.block("skippy")
        assertTrue(runtime.setPlanBlockLocked(b.id, true) is PlanEditResult.Applied)

        // First skip: marked skipped + unlocked, no re-plan yet.
        handler.handle(GoalsIntent.SkipBlock(b.id))?.join()
        val skipped = runtime.block("skippy")
        assertEquals(listOf<Any>("skipped", 1, false), listOf(skipped.status, skipped.skips, skipped.locked))
        assertEquals("manual", runtime.trigger())
        assertEquals(PlanEditResult.Rejected("block_already_skipped"), runtime.skipBlock(b.id))

        // A re-plan re-places it (status planned again, skip count kept).
        now = ist(9, 0)
        handler.handle(VaultFlowIntent.RequestReplan)?.join()
        val again = runtime.block("skippy")
        assertEquals(listOf<Any>("planned", 1), listOf(again.status, again.skips))
        assertTrue(again.startAt >= now)

        // Second skip → re-plan `skipped_twice`: block leaves the plan, task is "Not today: skipped twice".
        handler.handle(GoalsIntent.SkipBlock(again.id))?.join()
        assertEquals("skipped_twice", runtime.trigger())
        val plan = runtime.uiState.value.plan
        assertTrue(plan.blocks.none { it.itemId == "skippy" }, "Skipped-twice block must leave the plan: ${plan.blocks}")
        assertEquals("skipped_twice", plan.notToday.single { it.itemId == "skippy" }.reason)
        assertTrue(plan.blocks.any { it.itemId == "other" })
        assertEquals("open", runtime.uiState.value.inboxItems.single { it.id == "skippy" }.status, "Skip never completes a task")
    }

    @Test
    fun habitBlockDoneChecksTheHabitIn() = runBlockingTest {
        val (runtime, handler) = setup("n_blk04")
        handler.handle(GoalsIntent.AddHabit("Walk", "daily", "", "20"))?.join()
        runtime.replanToday()
        val hb = runtime.uiState.value.plan.blocks.single { it.kind == "habit" }
        now = hb.startAt + 10 * 60_000L
        handler.handle(GoalsIntent.DoneBlock(hb.id))?.join()
        val habit = runtime.uiState.value.goals.habits.single()
        assertTrue(habit.doneToday)
        assertEquals(1, habit.streak)
        assertEquals("done", runtime.uiState.value.plan.blocks.single { it.id == hb.id }.status, "Done habit block stays as history")
        // Undo reverts the check-in too.
        handler.handle(VaultFlowIntent.UndoPlanChange(assertNotNull(runtime.uiState.value.plan.undo)))?.join()
        assertTrue(!runtime.uiState.value.goals.habits.single().doneToday)
    }
}
