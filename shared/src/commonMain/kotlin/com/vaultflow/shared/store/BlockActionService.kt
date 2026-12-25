package com.vaultflow.shared.store

import com.vaultflow.shared.events.FieldChange
import com.vaultflow.shared.model.Actor
import com.vaultflow.shared.model.CapSource
import com.vaultflow.shared.model.Id
import kotlinx.serialization.json.JsonPrimitive

/** Result of a block action: the main event, extra events of the same action (undone together), any re-plan. */
data class BlockActionOutcome(
    val result: PlanEditResult,
    val extraEventIds: List<Id> = emptyList(),
    val replanTrigger: String? = null,
)

/**
 * Start / Done / Skip on a plan block, and the two deferred §8 re-plan triggers (Slice 5a):
 * - **Done** more than 50 % over the block's planned duration (actual = finish − (startedAt ?: block start))
 *   → re-plan `overrun`.
 * - **Skip** of a block whose skip count reaches 2 → re-plan `skipped_twice` (the task / habit then goes to
 *   "Not today" with reason `skipped_twice`). A first skip only marks the block; the next re-plan re-places it.
 * Done on a task block also marks the task done (`item.updated status`); on a habit block it checks the
 * habit in for the block's day. Every write is an Undoable event via [EventStore.append]; re-plans go
 * through [DayPlanService.planToday] (moves only unlocked, future blocks).
 * Each action runs under [DayPlanService.underPlanLock], so a concurrent re-plan / lock / move can't
 * interleave between the action's read and its append.
 */
class BlockActionService(
    database: VaultFlowDatabase,
    private val eventStore: EventStore,
    private val clockNowMs: () -> Long,
    private val dayPlan: DayPlanService,
) {
    private val queries = database.vaultFlowQueries
    private val goalsQueries = database.goalsQueries

    suspend fun start(blockId: String): BlockActionOutcome = dayPlan.underPlanLock { startLocked(blockId) }

    suspend fun done(blockId: String): BlockActionOutcome = dayPlan.underPlanLock { replan -> doneLocked(blockId, replan) }

    suspend fun skip(blockId: String): BlockActionOutcome = dayPlan.underPlanLock { replan -> skipLocked(blockId, replan) }

    private suspend fun startLocked(blockId: String): BlockActionOutcome {
        if (activeBlock(blockId) == null) return rejected("block_not_found")
        val prog = goalsQueries.selectBlockProgress(blockId).executeAsOneOrNull()
        val status = prog?.status ?: GoalsProjector.STATUS_PLANNED
        if (status != GoalsProjector.STATUS_PLANNED) return rejected("block_already_$status")
        val now = clockNowMs()
        val changes = mapOf(
            "status" to change(status, GoalsProjector.STATUS_STARTED),
            "startedAt" to FieldChange(prog?.started_at.json(), JsonPrimitive(now)),
        )
        return single(GoalsCommand.UpdateBlockProgress(blockId, changes, USER_CAPS))
    }

    private suspend fun doneLocked(blockId: String, replan: suspend (String) -> PlanOutcome): BlockActionOutcome {
        val block = activeBlock(blockId) ?: return rejected("block_not_found")
        val prog = goalsQueries.selectBlockProgress(blockId).executeAsOneOrNull()
        val status = prog?.status ?: GoalsProjector.STATUS_PLANNED
        if (status != GoalsProjector.STATUS_PLANNED && status != GoalsProjector.STATUS_STARTED) {
            return rejected("block_already_$status")
        }
        val now = clockNowMs()
        val cmds = mutableListOf<Command>(
            GoalsCommand.UpdateBlockProgress(
                blockId,
                mapOf(
                    "status" to change(status, GoalsProjector.STATUS_DONE),
                    "finishedAt" to FieldChange(prog?.finished_at.json(), JsonPrimitive(now)),
                ),
                USER_CAPS,
            ),
        )
        val itemId = block.item_id
        if (itemId != null && block.kind == DayPlanService.KIND_TASK) {
            val item = queries.selectItemById(itemId).executeAsOneOrNull()
            if (item != null && item.deleted == 0L && item.status != DayPlanService.STATUS_DONE) {
                cmds += Command.UpdateItem(Id(itemId), mapOf("status" to change(item.status, DayPlanService.STATUS_DONE)), USER_CAPS)
            }
        } else if (itemId != null && block.kind == DayPlanService.KIND_HABIT) {
            val current = goalsQueries.selectHabitCheckinById(GoalsCommand.habitCheckinId(itemId, block.day))
                .executeAsOneOrNull()?.done == 1L
            if (!current) cmds += GoalsCommand.SetHabitCheckin(itemId, block.day, before = false, after = true, caps = USER_CAPS)
        }
        val outs = eventStore.append(cmds, Actor.USER)
        val ids = outs.mapNotNull { (it as? AppendOutcome.Applied)?.event?.id }
        if (ids.size != outs.size) return BlockActionOutcome(PlanEditResult.Rejected("conflict"))

        val actualStart = prog?.started_at ?: block.start_at
        val plannedMs = block.end_at - block.start_at
        val actualMs = now - actualStart
        val overrun = plannedMs > 0 && actualMs * 2 > plannedMs * 3 // > 150 % of the planned duration
        var trigger: String? = null
        if (overrun) {
            replan(DayPlanService.TRIGGER_OVERRUN)
            trigger = DayPlanService.TRIGGER_OVERRUN
        }
        return BlockActionOutcome(PlanEditResult.Applied(ids.first()), ids.drop(1), trigger)
    }

    private suspend fun skipLocked(blockId: String, replan: suspend (String) -> PlanOutcome): BlockActionOutcome {
        val block = activeBlock(blockId) ?: return rejected("block_not_found")
        val prog = goalsQueries.selectBlockProgress(blockId).executeAsOneOrNull()
        val status = prog?.status ?: GoalsProjector.STATUS_PLANNED
        if (status != GoalsProjector.STATUS_PLANNED && status != GoalsProjector.STATUS_STARTED) {
            return rejected("block_already_$status")
        }
        val skips = prog?.skips ?: 0L
        val cmds = mutableListOf<Command>(
            GoalsCommand.UpdateBlockProgress(
                blockId,
                mapOf(
                    "status" to change(status, GoalsProjector.STATUS_SKIPPED),
                    "skips" to FieldChange(JsonPrimitive(skips), JsonPrimitive(skips + 1)),
                ),
                USER_CAPS,
            ),
        )
        // A skipped block must be free to move: drop the user's lock with it.
        if (block.locked == 1L) {
            cmds += Command.UpdatePlanBlock(blockId, mapOf("locked" to FieldChange(JsonPrimitive(true), JsonPrimitive(false))), USER_CAPS)
        }
        val outs = eventStore.append(cmds, Actor.USER)
        val ids = outs.mapNotNull { (it as? AppendOutcome.Applied)?.event?.id }
        if (ids.size != outs.size) return BlockActionOutcome(PlanEditResult.Rejected("conflict"))
        var trigger: String? = null
        if (skips + 1 >= DayPlanService.SKIP_LIMIT) {
            replan(DayPlanService.TRIGGER_SKIPPED_TWICE)
            trigger = DayPlanService.TRIGGER_SKIPPED_TWICE
        }
        return BlockActionOutcome(PlanEditResult.Applied(ids.first()), ids.drop(1), trigger)
    }

    private fun activeBlock(blockId: String) = queries.selectPlanBlockById(blockId).executeAsOneOrNull()
        ?.takeIf { it.deleted == 0L && (it.kind == DayPlanService.KIND_TASK || it.kind == DayPlanService.KIND_HABIT) }

    private suspend fun single(cmd: Command): BlockActionOutcome {
        val out = eventStore.append(listOf(cmd), Actor.USER).single()
        return when (out) {
            is AppendOutcome.Applied -> BlockActionOutcome(PlanEditResult.Applied(out.event.id))
            is AppendOutcome.Conflict -> rejected("conflict")
            is AppendOutcome.Refused -> rejected(out.reason)
        }
    }

    private fun rejected(reason: String) = BlockActionOutcome(PlanEditResult.Rejected(reason))

    private fun change(before: String, after: String) = FieldChange(JsonPrimitive(before), JsonPrimitive(after))

    private fun Long?.json(): JsonPrimitive? = this?.let(::JsonPrimitive)

    private companion object {
        val USER_CAPS = listOf(CapSource.USER)
    }
}
